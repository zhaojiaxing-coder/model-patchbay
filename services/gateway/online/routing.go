package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"slices"
	"strings"
	"unicode"
	"unicode/utf8"

	"modelpatchbay/gateway/internal/ledger"
)

type object = map[string]any
type model struct{ Name, URL, Key string }
type message struct {
	Role    string `json:"role"`
	Content string `json:"content"`
}

// An empty string is valid, while a missing or null content is not.
func (m *message) UnmarshalJSON(data []byte) error {
	var v struct {
		Role    string  `json:"role"`
		Content *string `json:"content"`
	}
	if err := json.Unmarshal(data, &v); err != nil {
		return err
	}
	if v.Content == nil {
		return errors.New("message content required")
	}
	*m = message{Role: v.Role, Content: *v.Content}
	return nil
}

type request struct {
	Messages []message
	Stream   bool
	Meta     metadata
}

type metadata struct {
	Task    string  `json:"task"`
	Scope   string  `json:"-"`
	Prompt  string  `json:"prompt_version"`
	Key     *string `json:"idempotency_key"`
	Session string  `json:"session_id"`
	Force   string  `json:"force_tier"`
	Profile string  `json:"route_profile"`
	Max     int     `json:"-"`
}

// Only omitted fields inherit defaults. Decoding null into a plain Go
// scalar would silently keep the previous value, including the budget scope.
func (g *gateway) decodeChat(dec *json.Decoder) (request, bool) {
	type inputMeta struct {
		metadata
		Scope *string `json:"scope"`
		Max   *int    `json:"max_output_tokens"`
	}
	var v struct {
		Messages []message  `json:"messages"`
		Stream   *bool      `json:"stream"`
		Meta     *inputMeta `json:"metadata"`
	}
	v.Stream = new(bool)
	v.Meta = &inputMeta{Scope: new(g.scope), Max: new(512)}
	v.Meta.Task = "faq_answer"
	v.Meta.Prompt = g.prompt
	if dec.Decode(&v) != nil || v.Stream == nil || v.Meta == nil || v.Meta.Scope == nil || v.Meta.Max == nil {
		return request{}, false
	}
	q := request{Messages: v.Messages, Stream: *v.Stream, Meta: v.Meta.metadata}
	q.Meta.Scope = *v.Meta.Scope
	q.Meta.Max = *v.Meta.Max
	return q, q.valid(g.eval)
}

var profiles = []string{"rule", "all_cheap", "all_strong", "keyword", "context", "history", "multi_signal", "no_keyword", "no_history", "no_context"}

func (q request) route(profile string, eval bool) (string, string) {
	task := q.Meta.Task
	tier := "cheap"
	if task == "ticket_extract" {
		tier = "strong"
	}
	if eval {
		if q.Meta.Force == "strong" || q.Meta.Force == "cheap" {
			return q.Meta.Force, "eval_force_tier=" + q.Meta.Force + " task=" + task
		}
		if q.Meta.Profile != "" {
			profile = q.Meta.Profile
		}
	}
	if profile == "rule" {
		return tier, "task=" + task + " -> tier=" + tier
	}
	latest, previous := "", ""
	length := 0
	for _, m := range q.Messages {
		if m.Role == "user" {
			previous, latest = latest, m.Content
			length += utf8.RuneCountInString(latest)
		}
	}
	keyword := func(text string) bool {
		for _, word := range []string{"还是", "投诉", "一直", "没解决"} {
			if strings.Contains(text, word) {
				return true
			}
		}
		return false
	}
	signals := []bool{keyword(latest), length >= 100, keyword(previous)}
	flags := []string{}
	for i, name := range []string{"keyword", "context", "history"} {
		flag := "0"
		if signals[i] {
			flag = "1"
			if profile == name || profile == "multi_signal" || strings.HasPrefix(profile, "no_") && profile != "no_"+name {
				tier = "strong"
			}
		}
		flags = append(flags, name+"="+flag)
	}
	if strings.HasPrefix(profile, "all_") {
		tier = profile[4:]
	}
	return tier, fmt.Sprintf("v1/%s task=%s %s -> tier=%s", profile, task, strings.Join(flags, ","), tier)
}

func prices(tier, name string) (int64, int64) {
	switch name {
	case "deepseek-chat":
		return 100, 200
	case "gpt-4o-mini":
		return 150, 600
	}
	if tier == "strong" {
		return 1000, 2000
	}
	return 100, 200
}
func cost(p ledger.Attempt, in, out int64) int64 {
	a, b := prices(p.Provider, p.Model)
	return (a*in + b*out + 999) / 1000
}
func (q request) length() int64 {
	var n int64
	for _, m := range q.Messages {
		n += int64(utf8.RuneCountInString(m.Content))
	}
	return n
}
func (q request) valid(eval bool) bool {
	if strings.TrimSpace(q.Meta.Scope) == "" || strings.ContainsRune(q.Meta.Scope, 0) || eval && !evalID.MatchString(q.Meta.Scope) {
		return false
	}
	if q.Messages == nil || q.Meta.Max < 1 || q.Meta.Max > 4096 {
		return false
	}
	for _, m := range q.Messages {
		if !slices.Contains([]string{"user", "assistant", "system", "tool"}, m.Role) {
			return false
		}
	}
	if eval && q.Meta.Profile != "" && !slices.Contains(profiles, q.Meta.Profile) {
		return false
	}
	return q.Meta.Key == nil || !q.Stream && strings.TrimSpace(*q.Meta.Key) != "" && len(*q.Meta.Key) <= 255 && !strings.ContainsRune(*q.Meta.Key, 0)
}

// Preserve whole Unicode decimal runs, including those split across messages.
func hasCard(messages []message) bool {
	var groups [][]int
	flush := func() bool {
		allFour := len(groups) >= 5
		for _, g := range groups {
			if len(g) != 4 {
				allFour = false
				break
			}
		}
		if !allFour {
			for i := range groups {
				var digits [19]int
				n := 0
				for _, g := range groups[i:] {
					if n+len(g) > 19 {
						break
					}
					n += copy(digits[n:], g)
					if n >= 13 {
						sum := 0
						for j, v := range digits[:n] {
							if (n-j)%2 == 0 {
								v *= 2
								if v > 9 {
									v -= 9
								}
							}
							sum += v
						}
						if sum%10 == 0 {
							return true
						}
					}
				}
			}
		}
		groups = groups[:0]
		return false
	}
	for _, m := range messages {
		var run []int
		for _, r := range m.Content + " " {
			if unicode.IsDigit(r) {
				if len(run) <= 19 {
					v := 0
					for unicode.IsDigit(r - 1) {
						r--
						v++
					}
					run = append(run, v%10)
				}
				continue
			}
			if len(run) > 19 {
				if flush() {
					return true
				}
			} else if len(run) > 0 {
				groups = append(groups, run)
			}
			run = nil
			if !unicode.IsSpace(r) && !strings.ContainsRune("-‐‑‒–—―−﹣－", r) && flush() {
				return true
			}
		}
	}
	return flush()
}
func traceText(v string) string {
	v = strings.ReplaceAll(v, "\x00", "�")
	if hasCard([]message{{"user", v}}) {
		return ""
	}
	r := []rune(v)
	return string(r[:min(len(r), 256)])
}
