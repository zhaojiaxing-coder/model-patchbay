package main

import (
	"encoding/json"
	"slices"
	"strings"
	"unicode"

	"modelpatchbay/gateway/internal/provider"
	"modelpatchbay/gateway/internal/routing"
)

type object = map[string]any

type request struct {
	Messages []provider.Message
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
	type inputMessage struct {
		Role    string  `json:"role"`
		Content *string `json:"content"`
	}
	type inputMeta struct {
		metadata
		Scope *string `json:"scope"`
		Max   *int    `json:"max_output_tokens"`
	}
	var v struct {
		Messages []inputMessage `json:"messages"`
		Stream   *bool          `json:"stream"`
		Meta     *inputMeta     `json:"metadata"`
	}
	v.Stream = new(bool)
	v.Meta = &inputMeta{Scope: new(g.scope), Max: new(512)}
	v.Meta.Task = "faq_answer"
	v.Meta.Prompt = g.prompt
	if dec.Decode(&v) != nil || v.Stream == nil || v.Meta == nil || v.Meta.Scope == nil || v.Meta.Max == nil {
		return request{}, false
	}
	var messages []provider.Message
	if v.Messages != nil {
		messages = make([]provider.Message, len(v.Messages))
		for i, m := range v.Messages {
			if m.Content == nil {
				return request{}, false
			}
			messages[i] = provider.Message{Role: m.Role, Content: *m.Content}
		}
	}
	q := request{Messages: messages, Stream: *v.Stream, Meta: v.Meta.metadata}
	q.Meta.Scope = *v.Meta.Scope
	q.Meta.Max = *v.Meta.Max
	return q, q.valid(g.eval)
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
	if eval && q.Meta.Profile != "" && !routing.ValidProfile(q.Meta.Profile) {
		return false
	}
	return q.Meta.Key == nil || !q.Stream && strings.TrimSpace(*q.Meta.Key) != "" && len(*q.Meta.Key) <= 255 && !strings.ContainsRune(*q.Meta.Key, 0)
}

// Preserve whole Unicode decimal runs, including those split across messages.
func hasCard(messages []provider.Message) bool {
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
	v = strings.ReplaceAll(v, "\x00", "\uFFFD")
	if hasCard([]provider.Message{{Role: "user", Content: v}}) {
		return ""
	}
	r := []rune(v)
	return string(r[:min(len(r), 256)])
}
