package provider

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestDeltaVisibleCommitPoints(t *testing.T) {
	cases := []struct {
		name string
		raw  string
		want bool
	}{
		{
			name: "empty delta is not visible",
			raw:  `{}`,
			want: false,
		},
		{
			name: "empty content and empty tool list is not visible",
			raw:  `{"content":"","tool_calls":[]}`,
			want: false,
		},
		{
			name: "non-empty text content is visible",
			raw:  `{"content":"你"}`,
			want: true,
		},
		{
			name: "whitespace text content is visible",
			raw:  `{"content":" "}`,
			want: true,
		},
		{
			name: "tool name alone is not visible",
			raw:  `{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"lookup_order"}}]}`,
			want: false,
		},
		{
			name: "tool empty arguments is not visible",
			raw:  `{"tool_calls":[{"function":{"name":"lookup_order","arguments":""}}]}`,
			want: false,
		},
		{
			name: "tool non-empty arguments commits visible point",
			raw:  `{"tool_calls":[{"function":{"arguments":"{\"order_id\":"}}]}`,
			want: true,
		},
		{
			name: "later tool call with arguments commits visible point",
			raw:  `{"tool_calls":[{"function":{"name":"a","arguments":""}},{"function":{"arguments":"1"}}]}`,
			want: true,
		},
		{
			name: "malformed tool function does not panic or commit",
			raw:  `{"tool_calls":[{"function":"bad"},{"function":{"arguments":123}}]}`,
			want: false,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			var d Delta
			if err := json.Unmarshal([]byte(tc.raw), &d); err != nil {
				t.Fatalf("json.Unmarshal(%s): %v", tc.raw, err)
			}
			if got := d.Visible(); got != tc.want {
				t.Fatalf("Delta(%s).Visible() = %v, want %v", tc.raw, got, tc.want)
			}
		})
	}
}

func TestFakeProvider(t *testing.T) {
	cases := []struct {
		name         string
		req          Request
		wantContent  string
		wantChunks   []string
		emitErr      error
		wantInputTok int64
		wantOutTok   int64
	}{
		{
			name:         "non-stream formats tier and estimates tokens",
			req:          Request{Tier: "cheap", Messages: []Message{{Role: "user", Content: "hello world"}}, MaxTokens: 64},
			wantContent:  "[cheap] hello world",
			wantInputTok: 2,
			wantOutTok:   4,
		},
		{
			name:         "stream splits output into 4-rune chunks",
			req:          Request{Tier: "strong", Messages: []Message{{Role: "user", Content: "测试一二"}}, Stream: true},
			wantContent:  "[strong] 测试一二",
			wantChunks:   []string{"[str", "ong]", " 测试一", "二"},
			wantInputTok: 1,
			wantOutTok:   3,
		},
		{
			name:         "stream propagates emit error",
			req:          Request{Tier: "cheap", Messages: []Message{{Role: "user", Content: "abcdef"}}, Stream: true},
			wantContent:  "[cheap] abcdef",
			wantChunks:   []string{"[che"},
			emitErr:      errors.New("downstream closed"),
			wantInputTok: 1,
			wantOutTok:   3,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			var chunks []string
			m := Model{Name: "fake-model"}
			if m.Kind() != "FakeProvider" {
				t.Fatalf("Kind() = %q", m.Kind())
			}
			res, err := m.Call(t.Context(), tc.req, func(d Delta) error {
				chunks = append(chunks, d.Content)
				if tc.emitErr != nil {
					return tc.emitErr
				}
				return nil
			})
			if tc.emitErr != nil {
				if !errors.Is(err, tc.emitErr) {
					t.Fatalf("Call() err = %v, want %v", err, tc.emitErr)
				}
			} else if err != nil {
				t.Fatalf("Call() unexpected err = %v", err)
			}
			if res.Content != tc.wantContent || !res.UsageKnown || res.InputTokens != tc.wantInputTok || res.OutputTokens != tc.wantOutTok || res.Incomplete {
				t.Fatalf("Call() res = %+v", res)
			}
			if len(chunks) != len(tc.wantChunks) {
				t.Fatalf("chunks = %#v, want %#v", chunks, tc.wantChunks)
			}
			for i := range chunks {
				if chunks[i] != tc.wantChunks[i] {
					t.Fatalf("chunks[%d] = %q, want %q", i, chunks[i], tc.wantChunks[i])
				}
			}
		})
	}
}

func TestOpenAICompatibleNonStream(t *testing.T) {
	cases := []struct {
		name        string
		status      int
		location    string
		body        string
		wantErr     error
		wantContent string
		wantModel   string
		wantKnown   bool
		wantInTok   int64
		wantOutTok  int64
	}{
		{
			name:        "valid response with usage and model override",
			status:      http.StatusOK,
			body:        `{"model":"gpt-4o-mini-2024","choices":[{"message":{"content":"ok"}}],"usage":{"prompt_tokens":12,"completion_tokens":8}}`,
			wantContent: "ok",
			wantModel:   "gpt-4o-mini-2024",
			wantKnown:   true,
			wantInTok:   12,
			wantOutTok:  8,
		},
		{
			name:        "missing usage marks usage unknown",
			status:      http.StatusOK,
			body:        `{"choices":[{"message":{"content":"ok"}}]}`,
			wantContent: "ok",
			wantModel:   "configured-model",
			wantKnown:   false,
		},
		{
			name:        "null usage marks usage unknown",
			status:      http.StatusOK,
			body:        `{"choices":[{"message":{"content":"ok"}}],"usage":null}`,
			wantContent: "ok",
			wantModel:   "configured-model",
			wantKnown:   false,
		},
		{
			name:        "negative or overflow usage marks usage unknown",
			status:      http.StatusOK,
			body:        `{"choices":[{"message":{"content":"ok"}}],"usage":{"prompt_tokens":-1,"completion_tokens":5}}`,
			wantContent: "ok",
			wantModel:   "configured-model",
			wantKnown:   false,
		},
		{
			name:        "excessive token count marks usage unknown",
			status:      http.StatusOK,
			body:        fmt.Sprintf(`{"choices":[{"message":{"content":"ok"}}],"usage":{"prompt_tokens":%d,"completion_tokens":1}}`, int64(maxTokenCount)+1),
			wantContent: "ok",
			wantModel:   "configured-model",
			wantKnown:   false,
		},
		{
			name:    "5xx maps to ErrProvider",
			status:  http.StatusBadGateway,
			body:    `{"error":"bad"}`,
			wantErr: ErrProvider,
		},
		{
			name:    "4xx maps to ErrRejected",
			status:  http.StatusTooManyRequests,
			body:    `{"error":"rate limit"}`,
			wantErr: ErrRejected,
		},
		{
			name:     "3xx redirect is rejected without following",
			status:   http.StatusFound,
			location: "https://example.invalid/elsewhere",
			wantErr:  ErrRejected,
		},
		{
			name:    "invalid json maps to ErrProvider",
			status:  http.StatusOK,
			body:    `{bad`,
			wantErr: ErrProvider,
		},
		{
			name:    "missing message content maps to ErrProvider",
			status:  http.StatusOK,
			body:    `{"choices":[{"message":{"content":null}}]}`,
			wantErr: ErrProvider,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.Header.Get("Authorization") != "Bearer secret-key" {
					t.Error("missing or incorrect bearer token")
				}
				if tc.location != "" {
					w.Header().Set("Location", tc.location)
				}
				w.WriteHeader(tc.status)
				fmt.Fprint(w, tc.body)
			}))
			defer srv.Close()

			m := Model{Name: "configured-model", URL: srv.URL, Key: "secret-key"}
			if m.Kind() != "OpenAICompatibleProvider" {
				t.Fatalf("Kind() = %q", m.Kind())
			}
			res, err := m.Call(t.Context(), Request{
				Tier:      "cheap",
				Messages:  []Message{{Role: "user", Content: "hi"}},
				MaxTokens: 32,
			}, nil)
			if !errors.Is(err, tc.wantErr) {
				t.Fatalf("Call() error = %v, want %v", err, tc.wantErr)
			}
			if tc.wantErr != nil {
				return
			}
			if res.Content != tc.wantContent || res.Model != tc.wantModel || res.UsageKnown != tc.wantKnown || res.InputTokens != tc.wantInTok || res.OutputTokens != tc.wantOutTok || res.FinishReason != "stop" {
				t.Fatalf("Call() res = %+v", res)
			}
		})
	}
}

func TestOpenAICompatibleStream(t *testing.T) {
	sentinelEmitErr := errors.New("client aborted")

	cases := []struct {
		name           string
		lines          []string
		failEmitOnText string
		wantErr        error
		wantIncomplete bool
		wantKnown      bool
		wantInTok      int64
		wantOutTok     int64
		wantFinish     string
		wantVisible    []bool
	}{
		{
			name: "complete stream with tool name before arguments and final usage",
			lines: []string{
				": keepalive comment",
				`data: {"choices":[{"delta":{"tool_calls":[{"function":{"name":"lookup"}}]}}]}`,
				`data: {"choices":[{"delta":{"tool_calls":[{"function":{"arguments":"{\"id\":1}"}}]}}]}`,
				`data: {"choices":[{"delta":{"content":"done"},"finish_reason":"stop"}]}`,
				`data: {"choices":[],"usage":{"prompt_tokens":14,"completion_tokens":6}}`,
				`data: [DONE]`,
			},
			wantIncomplete: false,
			wantKnown:      true,
			wantInTok:      14,
			wantOutTok:     6,
			wantFinish:     "stop",
			wantVisible:    []bool{false, true, true},
		},
		{
			name: "missing DONE marks stream incomplete and preserves known usage",
			lines: []string{
				`data: {"choices":[{"delta":{"content":"half"}}]}`,
				`data: {"choices":[],"usage":{"prompt_tokens":7,"completion_tokens":3}}`,
			},
			wantIncomplete: true,
			wantKnown:      true,
			wantInTok:      7,
			wantOutTok:     3,
			wantVisible:    []bool{true},
		},
		{
			name: "missing DONE and missing usage marks incomplete and unknown",
			lines: []string{
				`data: {"choices":[{"delta":{"content":"half"}}]}`,
			},
			wantIncomplete: true,
			wantKnown:      false,
			wantVisible:    []bool{true},
		},
		{
			name: "null usage chunk after valid usage preserves known usage",
			lines: []string{
				`data: {"choices":[{"delta":{"content":"hi"}}],"usage":{"prompt_tokens":9,"completion_tokens":4}}`,
				`data: {"choices":[],"usage":null}`,
				`data: [DONE]`,
			},
			wantIncomplete: false,
			wantKnown:      true,
			wantInTok:      9,
			wantOutTok:     4,
			wantVisible:    []bool{true},
		},
		{
			name: "invalid non-null usage chunk resets usage to unknown",
			lines: []string{
				`data: {"choices":[{"delta":{"content":"hi"}}],"usage":{"prompt_tokens":9,"completion_tokens":4}}`,
				`data: {"choices":[],"usage":{}}`,
				`data: [DONE]`,
			},
			wantIncomplete: false,
			wantKnown:      false,
			wantVisible:    []bool{true},
		},
		{
			name: "malformed JSON chunk fails with ErrProvider",
			lines: []string{
				`data: {"choices":[{"delta":{"content":"hi"}}]}`,
				`data: {corrupted`,
			},
			wantErr:     ErrProvider,
			wantVisible: []bool{true},
		},
		{
			name: "emit error aborts stream and propagates",
			lines: []string{
				`data: {"choices":[{"delta":{"content":"stop-here"}}]}`,
				`data: [DONE]`,
			},
			failEmitOnText: "stop-here",
			wantErr:        sentinelEmitErr,
			wantVisible:    []bool{true},
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				var reqBody map[string]any
				if err := json.NewDecoder(r.Body).Decode(&reqBody); err != nil {
					t.Errorf("decode upstream request: %v", err)
				}
				if streamOpt, _ := reqBody["stream_options"].(map[string]any); streamOpt["include_usage"] != true {
					t.Errorf("stream_options = %#v, want include_usage=true", reqBody["stream_options"])
				}
				w.Header().Set("Content-Type", "text/event-stream")
				for _, line := range tc.lines {
					fmt.Fprintln(w, line)
				}
			}))
			defer srv.Close()

			var gotVisible []bool
			m := Model{Name: "stream-model", URL: srv.URL, Key: "k"}
			res, err := m.Call(t.Context(), Request{
				Tier:      "cheap",
				Messages:  []Message{{Role: "user", Content: "hi"}},
				MaxTokens: 16,
				Stream:    true,
			}, func(d Delta) error {
				gotVisible = append(gotVisible, d.Visible())
				if tc.failEmitOnText != "" && strings.Contains(d.Content, tc.failEmitOnText) {
					return sentinelEmitErr
				}
				return nil
			})
			if !errors.Is(err, tc.wantErr) {
				t.Fatalf("Call() error = %v, want %v", err, tc.wantErr)
			}
			if len(gotVisible) != len(tc.wantVisible) {
				t.Fatalf("visible = %v, want %v", gotVisible, tc.wantVisible)
			}
			for i := range gotVisible {
				if gotVisible[i] != tc.wantVisible[i] {
					t.Fatalf("visible[%d] = %v, want %v", i, gotVisible[i], tc.wantVisible[i])
				}
			}
			if tc.wantErr != nil {
				return
			}
			if res.Incomplete != tc.wantIncomplete || res.UsageKnown != tc.wantKnown || res.InputTokens != tc.wantInTok || res.OutputTokens != tc.wantOutTok || res.FinishReason != tc.wantFinish {
				t.Fatalf("Call() res = %+v", res)
			}
		})
	}
}

func TestOpenAICompatibleIdleTimeout(t *testing.T) {
	release := make(chan struct{})

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		fmt.Fprintln(w, `data: {"choices":[{"delta":{"content":"first"}}]}`)
		w.(http.Flusher).Flush()
		select {
		case <-release:
		case <-r.Context().Done():
		}
	}))
	defer srv.Close()
	defer close(release)

	m := Model{Name: "slow-model", URL: srv.URL, Key: "k", IdleTimeout: 200 * time.Millisecond}
	var deltas int
	_, err := m.Call(t.Context(), Request{
		Tier:      "cheap",
		Messages:  []Message{{Role: "user", Content: "hi"}},
		MaxTokens: 16,
		Stream:    true,
	}, func(Delta) error {
		deltas++
		return nil
	})
	if !errors.Is(err, context.Canceled) {
		t.Fatalf("Call() err = %v, want context.Canceled from idle timeout", err)
	}
	if deltas != 1 {
		t.Fatalf("deltas = %d, want 1", deltas)
	}
}
