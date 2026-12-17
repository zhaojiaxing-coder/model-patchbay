// Package routing implements gateway routing profiles, model pricing, and micro-unit cost calculation.
package routing

import (
	"errors"
	"fmt"
	"slices"
	"strings"
	"unicode/utf8"
)

const (
	TierCheap  = "cheap"
	TierStrong = "strong"
)

// ErrInvalidProfile indicates an unrecognized routing profile name.
var ErrInvalidProfile = errors.New("invalid routing profile")

var profiles = []string{
	"rule",
	"all_cheap",
	"all_strong",
	"keyword",
	"context",
	"history",
	"multi_signal",
	"no_keyword",
	"no_history",
	"no_context",
}

var escalationKeywords = []string{"还是", "投诉", "一直", "没解决"}

// Profiles returns a copy of all supported routing profile names.
func Profiles() []string {
	return slices.Clone(profiles)
}

// ValidProfile reports whether name is one of the supported routing profiles.
func ValidProfile(name string) bool {
	return slices.Contains(profiles, name)
}

// Input provides the request signals needed to select a tier without HTTP or ledger dependencies.
type Input struct {
	Task           string
	UserMessages   []string
	DefaultProfile string
	ForceTier      string
	RouteProfile   string
	EvalMode       bool
}

// Decision describes the chosen model tier and the reason recorded in request traces.
type Decision struct {
	Tier   string
	Reason string
}

// Select chooses a tier according to the active routing profile and evaluation overrides.
func Select(in Input) (Decision, error) {
	profile := in.DefaultProfile
	tier := TierCheap
	if in.Task == "ticket_extract" {
		tier = TierStrong
	}
	if in.EvalMode {
		if in.RouteProfile != "" && !ValidProfile(in.RouteProfile) {
			return Decision{}, ErrInvalidProfile
		}
		if in.ForceTier == TierStrong || in.ForceTier == TierCheap {
			return Decision{
				Tier:   in.ForceTier,
				Reason: "eval_force_tier=" + in.ForceTier + " task=" + in.Task,
			}, nil
		}
		if in.RouteProfile != "" {
			profile = in.RouteProfile
		}
	}
	if !ValidProfile(profile) {
		return Decision{}, ErrInvalidProfile
	}
	if profile == "rule" {
		return Decision{
			Tier:   tier,
			Reason: "task=" + in.Task + " -> tier=" + tier,
		}, nil
	}

	latest, previous := "", ""
	length := 0
	for _, msg := range in.UserMessages {
		previous, latest = latest, msg
		length += utf8.RuneCountInString(latest)
	}
	signals := [3]bool{
		hasEscalationKeyword(latest),
		length >= 100,
		hasEscalationKeyword(previous),
	}
	names := [3]string{"keyword", "context", "history"}
	flags := make([]string, 0, len(names))
	for i, name := range names {
		flag := "0"
		if signals[i] {
			flag = "1"
			if profile == name || profile == "multi_signal" || (strings.HasPrefix(profile, "no_") && profile != "no_"+name) {
				tier = TierStrong
			}
		}
		flags = append(flags, name+"="+flag)
	}
	if fixed, ok := strings.CutPrefix(profile, "all_"); ok {
		tier = fixed
	}
	return Decision{
		Tier:   tier,
		Reason: fmt.Sprintf("v1/%s task=%s %s -> tier=%s", profile, in.Task, strings.Join(flags, ","), tier),
	}, nil
}

func hasEscalationKeyword(text string) bool {
	for _, word := range escalationKeywords {
		if strings.Contains(text, word) {
			return true
		}
	}
	return false
}

// Price holds per-1K-token rates in integer micros.
type Price struct {
	InputPer1K  int64
	OutputPer1K int64
}

// Prices returns the input and output micro-unit prices per 1,000 tokens.
func Prices(tier, model string) Price {
	switch model {
	case "deepseek-chat":
		return Price{InputPer1K: 100, OutputPer1K: 200}
	case "gpt-4o-mini":
		return Price{InputPer1K: 150, OutputPer1K: 600}
	}
	if tier == TierStrong {
		return Price{InputPer1K: 1000, OutputPer1K: 2000}
	}
	return Price{InputPer1K: 100, OutputPer1K: 200}
}

// Cost calculates total micro-unit cost using ceiling division by 1,000 tokens.
func Cost(tier, model string, inputTokens, outputTokens int64) int64 {
	p := Prices(tier, model)
	return (p.InputPer1K*inputTokens + p.OutputPer1K*outputTokens + 999) / 1000
}
