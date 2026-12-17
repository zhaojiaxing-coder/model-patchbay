package routing

import (
	"errors"
	"strings"
	"testing"
)

func TestSelectProfilesAndOverrides(t *testing.T) {
	longCtx := strings.Repeat("字", 100)
	nearCtx := strings.Repeat("字", 99)

	cases := []struct {
		name       string
		in         Input
		wantTier   string
		wantReason string
		wantErr    error
	}{
		{
			name:       "rule faq defaults to cheap",
			in:         Input{Task: "faq_answer", UserMessages: []string{"还是没解决"}, DefaultProfile: "rule"},
			wantTier:   TierCheap,
			wantReason: "task=faq_answer -> tier=cheap",
		},
		{
			name:       "rule ticket_extract defaults to strong",
			in:         Input{Task: "ticket_extract", UserMessages: []string{"hi"}, DefaultProfile: "rule"},
			wantTier:   TierStrong,
			wantReason: "task=ticket_extract -> tier=strong",
		},
		{
			name:       "all_cheap overrides ticket_extract and all signals",
			in:         Input{Task: "ticket_extract", UserMessages: []string{"投诉", longCtx + "还是"}, DefaultProfile: "all_cheap"},
			wantTier:   TierCheap,
			wantReason: "v1/all_cheap task=ticket_extract keyword=1,context=1,history=1 -> tier=cheap",
		},
		{
			name:       "all_strong forces strong without signals",
			in:         Input{Task: "faq_answer", UserMessages: []string{"你好"}, DefaultProfile: "all_strong"},
			wantTier:   TierStrong,
			wantReason: "v1/all_strong task=faq_answer keyword=0,context=0,history=0 -> tier=strong",
		},
		{
			name:       "keyword triggers on latest user message",
			in:         Input{Task: "faq_answer", UserMessages: []string{"你好", "一直没解决"}, DefaultProfile: "keyword"},
			wantTier:   TierStrong,
			wantReason: "v1/keyword task=faq_answer keyword=1,context=0,history=0 -> tier=strong",
		},
		{
			name:       "keyword ignores history and context",
			in:         Input{Task: "faq_answer", UserMessages: []string{"投诉", nearCtx}, DefaultProfile: "keyword"},
			wantTier:   TierCheap,
			wantReason: "v1/keyword task=faq_answer keyword=0,context=1,history=1 -> tier=cheap",
		},
		{
			name:       "context triggers at 100 runes",
			in:         Input{Task: "faq_answer", UserMessages: []string{longCtx}, DefaultProfile: "context"},
			wantTier:   TierStrong,
			wantReason: "v1/context task=faq_answer keyword=0,context=1,history=0 -> tier=strong",
		},
		{
			name:       "context stays cheap at 99 runes",
			in:         Input{Task: "faq_answer", UserMessages: []string{nearCtx}, DefaultProfile: "context"},
			wantTier:   TierCheap,
			wantReason: "v1/context task=faq_answer keyword=0,context=0,history=0 -> tier=cheap",
		},
		{
			name:       "history triggers only on previous user message",
			in:         Input{Task: "faq_answer", UserMessages: []string{"我要投诉", "谢谢"}, DefaultProfile: "history"},
			wantTier:   TierStrong,
			wantReason: "v1/history task=faq_answer keyword=0,context=0,history=1 -> tier=strong",
		},
		{
			name:       "history ignores messages older than previous",
			in:         Input{Task: "faq_answer", UserMessages: []string{"我要投诉", "好的", "再问一下"}, DefaultProfile: "history"},
			wantTier:   TierCheap,
			wantReason: "v1/history task=faq_answer keyword=0,context=0,history=0 -> tier=cheap",
		},
		{
			name:       "multi_signal triggers on any signal",
			in:         Input{Task: "faq_answer", UserMessages: []string{"还是", "ok"}, DefaultProfile: "multi_signal"},
			wantTier:   TierStrong,
			wantReason: "v1/multi_signal task=faq_answer keyword=0,context=0,history=1 -> tier=strong",
		},
		{
			name:       "no_keyword ignores keyword but keeps context and history",
			in:         Input{Task: "faq_answer", UserMessages: []string{"ok", "投诉"}, DefaultProfile: "no_keyword"},
			wantTier:   TierCheap,
			wantReason: "v1/no_keyword task=faq_answer keyword=1,context=0,history=0 -> tier=cheap",
		},
		{
			name:       "no_keyword escalates on history",
			in:         Input{Task: "faq_answer", UserMessages: []string{"投诉", "ok"}, DefaultProfile: "no_keyword"},
			wantTier:   TierStrong,
			wantReason: "v1/no_keyword task=faq_answer keyword=0,context=0,history=1 -> tier=strong",
		},
		{
			name:       "no_history ignores history",
			in:         Input{Task: "faq_answer", UserMessages: []string{"投诉", "ok"}, DefaultProfile: "no_history"},
			wantTier:   TierCheap,
			wantReason: "v1/no_history task=faq_answer keyword=0,context=0,history=1 -> tier=cheap",
		},
		{
			name:       "no_history escalates on context",
			in:         Input{Task: "faq_answer", UserMessages: []string{longCtx}, DefaultProfile: "no_history"},
			wantTier:   TierStrong,
			wantReason: "v1/no_history task=faq_answer keyword=0,context=1,history=0 -> tier=strong",
		},
		{
			name:       "no_context ignores context",
			in:         Input{Task: "faq_answer", UserMessages: []string{longCtx}, DefaultProfile: "no_context"},
			wantTier:   TierCheap,
			wantReason: "v1/no_context task=faq_answer keyword=0,context=1,history=0 -> tier=cheap",
		},
		{
			name:       "no_context escalates on keyword",
			in:         Input{Task: "faq_answer", UserMessages: []string{"还是不行"}, DefaultProfile: "no_context"},
			wantTier:   TierStrong,
			wantReason: "v1/no_context task=faq_answer keyword=1,context=0,history=0 -> tier=strong",
		},
		{
			name: "online mode ignores force_tier and route_profile",
			in: Input{
				Task:           "faq_answer",
				UserMessages:   []string{"hello"},
				DefaultProfile: "rule",
				ForceTier:      TierStrong,
				RouteProfile:   "all_strong",
				EvalMode:       false,
			},
			wantTier:   TierCheap,
			wantReason: "task=faq_answer -> tier=cheap",
		},
		{
			name: "online mode ignores even invalid route_profile",
			in: Input{
				Task:           "faq_answer",
				UserMessages:   []string{"hello"},
				DefaultProfile: "rule",
				ForceTier:      TierStrong,
				RouteProfile:   "unknown_profile",
				EvalMode:       false,
			},
			wantTier:   TierCheap,
			wantReason: "task=faq_answer -> tier=cheap",
		},
		{
			name: "eval mode force_tier overrides profile and route_profile",
			in: Input{
				Task:           "ticket_extract",
				UserMessages:   []string{"投诉"},
				DefaultProfile: "all_strong",
				ForceTier:      TierCheap,
				RouteProfile:   "all_strong",
				EvalMode:       true,
			},
			wantTier:   TierCheap,
			wantReason: "eval_force_tier=cheap task=ticket_extract",
		},
		{
			name: "eval mode route_profile overrides default profile",
			in: Input{
				Task:           "faq_answer",
				UserMessages:   []string{"hello"},
				DefaultProfile: "rule",
				RouteProfile:   "all_strong",
				EvalMode:       true,
			},
			wantTier:   TierStrong,
			wantReason: "v1/all_strong task=faq_answer keyword=0,context=0,history=0 -> tier=strong",
		},
		{
			name: "eval mode unknown force_tier falls back to route_profile",
			in: Input{
				Task:           "faq_answer",
				UserMessages:   []string{"hello"},
				DefaultProfile: "rule",
				ForceTier:      "ultra",
				RouteProfile:   "all_strong",
				EvalMode:       true,
			},
			wantTier:   TierStrong,
			wantReason: "v1/all_strong task=faq_answer keyword=0,context=0,history=0 -> tier=strong",
		},
		{
			name:    "eval mode rejects invalid route_profile",
			in:      Input{Task: "faq_answer", DefaultProfile: "rule", RouteProfile: "bad", EvalMode: true},
			wantErr: ErrInvalidProfile,
		},
		{
			name:    "rejects invalid default profile",
			in:      Input{Task: "faq_answer", DefaultProfile: "bad"},
			wantErr: ErrInvalidProfile,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			got, err := Select(tc.in)
			if !errors.Is(err, tc.wantErr) {
				t.Fatalf("Select() error = %v, wantErr %v", err, tc.wantErr)
			}
			if tc.wantErr != nil {
				return
			}
			if got.Tier != tc.wantTier || got.Reason != tc.wantReason {
				t.Fatalf("Select() = %+v, want {Tier:%q Reason:%q}", got, tc.wantTier, tc.wantReason)
			}
		})
	}
}

func TestProfileListCompleteness(t *testing.T) {
	list := Profiles()
	if len(list) != 10 {
		t.Fatalf("len(Profiles()) = %d, want 10", len(list))
	}
	for _, p := range list {
		if !ValidProfile(p) {
			t.Fatalf("ValidProfile(%q) = false", p)
		}
	}
	list[0] = "mutated"
	if !ValidProfile("rule") || ValidProfile("mutated") {
		t.Fatal("Profiles() returned non-defensive slice")
	}
}

func TestPricesAndCostRounding(t *testing.T) {
	cases := []struct {
		name      string
		tier      string
		model     string
		inTokens  int64
		outTokens int64
		wantPrice Price
		wantCost  int64
	}{
		{
			name:      "zero tokens rounds to zero",
			tier:      TierCheap,
			model:     "fake-cheap",
			inTokens:  0,
			outTokens: 0,
			wantPrice: Price{100, 200},
			wantCost:  0,
		},
		{
			name:      "single input token ceiling rounds up to 1 micro",
			tier:      TierCheap,
			model:     "fake-cheap",
			inTokens:  1,
			outTokens: 0,
			wantPrice: Price{100, 200},
			wantCost:  1,
		},
		{
			name:      "exactly one micro does not round up",
			tier:      TierCheap,
			model:     "fake-cheap",
			inTokens:  10,
			outTokens: 0,
			wantPrice: Price{100, 200},
			wantCost:  1,
		},
		{
			name:      "1.2 micros rounds up to 2",
			tier:      TierCheap,
			model:     "fake-cheap",
			inTokens:  10,
			outTokens: 1,
			wantPrice: Price{100, 200},
			wantCost:  2,
		},
		{
			name:      "exactly two micros",
			tier:      TierCheap,
			model:     "fake-cheap",
			inTokens:  10,
			outTokens: 5,
			wantPrice: Price{100, 200},
			wantCost:  2,
		},
		{
			name:      "strong tier default rates",
			tier:      TierStrong,
			model:     "fake-strong",
			inTokens:  1,
			outTokens: 1,
			wantPrice: Price{1000, 2000},
			wantCost:  3,
		},
		{
			name:      "deepseek-chat overrides strong tier",
			tier:      TierStrong,
			model:     "deepseek-chat",
			inTokens:  5,
			outTokens: 3,
			wantPrice: Price{100, 200},
			wantCost:  2,
		},
		{
			name:      "gpt-4o-mini overrides tier with 150/600 rounding",
			tier:      TierCheap,
			model:     "gpt-4o-mini",
			inTokens:  2,
			outTokens: 1,
			wantPrice: Price{150, 600},
			wantCost:  1,
		},
		{
			name:      "gpt-4o-mini crosses 1000 boundary",
			tier:      TierCheap,
			model:     "gpt-4o-mini",
			inTokens:  3,
			outTokens: 1,
			wantPrice: Price{150, 600},
			wantCost:  2,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if got := Prices(tc.tier, tc.model); got != tc.wantPrice {
				t.Fatalf("Prices(%q, %q) = %+v, want %+v", tc.tier, tc.model, got, tc.wantPrice)
			}
			if got := Cost(tc.tier, tc.model, tc.inTokens, tc.outTokens); got != tc.wantCost {
				t.Fatalf("Cost(%q, %q, %d, %d) = %d, want %d", tc.tier, tc.model, tc.inTokens, tc.outTokens, got, tc.wantCost)
			}
		})
	}
}
