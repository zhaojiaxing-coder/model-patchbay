package routing

import (
	"strings"
	"testing"
)

var benchDecision Decision

func BenchmarkSelect(b *testing.B) {
	longCtx := strings.Repeat("退款问题", 30)

	cases := []struct {
		name string
		in   Input
	}{
		{
			name: "RuleFAQ",
			in: Input{
				Task:           "faq_answer",
				UserMessages:   []string{"电子发票在哪里下载？"},
				DefaultProfile: "rule",
			},
		},
		{
			name: "MultiSignalCheap",
			in: Input{
				Task:           "faq_answer",
				UserMessages:   []string{"你好", "请问如何开发票", "谢谢"},
				DefaultProfile: "multi_signal",
			},
		},
		{
			name: "MultiSignalKeywordHit",
			in: Input{
				Task:           "faq_answer",
				UserMessages:   []string{"订单有问题", "一直没解决，麻烦处理"},
				DefaultProfile: "multi_signal",
			},
		},
		{
			name: "MultiSignalLongContext",
			in: Input{
				Task:           "faq_answer",
				UserMessages:   []string{longCtx},
				DefaultProfile: "multi_signal",
			},
		},
		{
			name: "EvalForceTier",
			in: Input{
				Task:           "faq_answer",
				UserMessages:   []string{"一直没解决"},
				DefaultProfile: "multi_signal",
				ForceTier:      TierStrong,
				EvalMode:       true,
			},
		},
	}

	for _, tc := range cases {
		b.Run(tc.name, func(b *testing.B) {
			b.ReportAllocs()
			for b.Loop() {
				d, err := Select(tc.in)
				if err != nil {
					b.Fatal(err)
				}
				benchDecision = d
			}
		})
	}
}
