package main

import (
	"bufio"
	"context"
	"crypto/rand"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"modelpatchbay/gateway/internal/ledger"
	"modelpatchbay/gateway/internal/provider"
)

func fixture(t *testing.T) (*gateway, string) {
	return fixtureWithLimit(t, 10000)
}

func fixtureWithLimit(t *testing.T, limit int64) (*gateway, string) {
	t.Helper()
	dsn := os.Getenv("GATEWAY_TEST_DATABASE_URL")
	if dsn == "" {
		t.Skip("dedicated database required")
	}
	ctx := context.Background()
	s, e := ledger.Open(ctx, dsn)
	if e != nil {
		t.Fatal(e)
	}
	scope := "test_" + rand.Text()
	if e = s.Budget(ctx, scope, "CNY", limit, ""); e != nil {
		t.Fatal(e)
	}
	t.Cleanup(func() {
		s.Close()
		c, e := pgx.Connect(ctx, dsn)
		if e != nil {
			t.Error(e)
			return
		}
		defer c.Close(ctx)
		for _, q := range []string{"delete from request_traces where session_id=$1", "delete from idempotency_keys where scope=$1", "delete from attempts where scope=$1", "delete from budgets where scope=$1"} {
			if _, e = c.Exec(ctx, q, scope); e != nil {
				t.Error(e)
			}
		}
	})
	g := &gateway{store: s, scope: scope, currency: "CNY", profile: "rule", prompt: "v1", models: map[string]provider.Model{"cheap": {Name: "fake-cheap"}, "strong": {Name: "fake-strong"}}}
	s.Observe = g.metrics.observe
	return g, scope
}
func post(g *gateway, scope, text string, stream bool, key string) *httptest.ResponseRecorder {
	w := httptest.NewRecorder()
	meta := object{"scope": scope, "session_id": scope, "force_tier": "strong"}
	if key != "" {
		meta["idempotency_key"] = key
	}
	b, _ := json.Marshal(object{"messages": []provider.Message{{Role: "user", Content: text}}, "stream": stream, "metadata": meta})
	g.routes().ServeHTTP(w, httptest.NewRequest("POST", "/v1/chat/completions", strings.NewReader(string(b))))
	return w
}

// Keep the original trace representation. Dropping NUL would merge distinct
// identifiers such as "v\x001" and "v1" in responses and ledger snapshots.
func TestTraceTextPreservesIdentifierBoundaries(t *testing.T) {
	if got := traceText("v\x001"); got != "v\uFFFD1" {
		t.Fatalf("traceText returned %q", got)
	}
}

// Only user messages contribute to routing. The provider still receives and
// bills for the entire conversation, including system and assistant messages.
func TestRoutingAndBillingMessageRoles(t *testing.T) {
	g, scope := fixture(t)
	g.profile = "multi_signal"
	body, err := json.Marshal(object{
		"messages": []provider.Message{
			{Role: "system", Content: strings.Repeat("字", 100)},
			{Role: "assistant", Content: "投诉"},
			{Role: "tool", Content: "一直"},
			{Role: "user", Content: "你好"},
		},
		"metadata": object{"scope": scope, "session_id": scope},
	})
	if err != nil {
		t.Fatal(err)
	}
	w := httptest.NewRecorder()
	g.routes().ServeHTTP(w, httptest.NewRequest("POST", "/v1/chat/completions", strings.NewReader(string(body))))
	var got struct {
		Metadata struct {
			Provider string
			Reason   string `json:"route_reason"`
		}
		Usage struct {
			Input int `json:"prompt_tokens"`
		}
	}
	if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &got) != nil ||
		got.Metadata.Provider != "cheap" || got.Usage.Input != 106/4 ||
		got.Metadata.Reason != "v1/multi_signal task=faq_answer keyword=0,context=0,history=0 -> tier=cheap" {
		t.Fatal(w.Body.String())
	}
}

// GW-4: no provider splice after content or tool arguments. A partial
// reply cannot silently spend zero. A pre-content retry reserves again.
func TestStreamBoundaries(t *testing.T) {
	for _, tc := range []struct {
		name, data string
		fallback   bool
	}{
		{"before", "", true}, {"name", `{"tool_calls":[{"function":{"name":"f"}}]}`, true},
		{"args", `{"tool_calls":[{"function":{"arguments":"x"}}]}`, false}, {"text", `{"content":"visible"}`, false}} {
		t.Run(tc.name, func(t *testing.T) {
			g, s := fixture(t)
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if tc.data != "" {
					fmt.Fprintf(w, "data: {\"choices\":[{\"delta\":%s}]}\n\n", tc.data)
				}
				fmt.Fprint(w, "data: invalid\n\n")
			}))
			defer server.Close()
			g.models["cheap"] = provider.Model{Name: "cheap", URL: server.URL}
			w := post(g, s, "hi", true, "")
			text := w.Body.String()
			if w.Code != 200 || strings.Count(text, "event: done") != 1 || strings.Contains(text, "[str") != tc.fallback || strings.Contains(text, `"incomplete":true`) == tc.fallback {
				t.Fatal(text)
			}
			b, e := g.store.Balance(t.Context(), s)
			if e != nil || b.Reserved+b.Spent > b.Limit || tc.fallback != (b.Reserved == 0 && b.Spent > 0) {
				t.Fatal(b, e)
			}
		})
	}
}
func TestReplayAndGuard(t *testing.T) {
	g, s := fixture(t)
	var count atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		count.Add(1)
		fmt.Fprint(w, `{"model":"test","choices":[{"message":{"content":"hi"}}]}`)
	}))
	defer server.Close()
	g.models["cheap"] = provider.Model{Name: "cheap", URL: server.URL}
	if w := post(g, s, "４１１１-1111 1111 1111", false, "k"); w.Code != 422 || w.Header().Get("X-Request-ID") == "" {
		t.Fatal(w)
	}
	if w := post(g, s, "hi", true, "k"); w.Code != 400 {
		t.Fatal(w)
	}
	var id string
	for range 2 {
		w := post(g, s, "hi", false, "k")
		var v struct{ ID string }
		if json.Unmarshal(w.Body.Bytes(), &v) != nil || v.ID == "" || id != "" && v.ID != id || count.Load() != 1 {
			t.Fatal(w.Body.String())
		}
		id = v.ID
	}
	b, e := g.store.Balance(t.Context(), s)
	if e != nil || b.Reserved == 0 || b.Spent != 0 {
		t.Fatal(b, e)
	}
}
func TestCancel(t *testing.T) {
	g, s := fixture(t)
	stopped := make(chan struct{})
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		io.Copy(io.Discard, r.Body)
		fmt.Fprint(w, "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n")
		w.(http.Flusher).Flush()
		<-r.Context().Done()
		close(stopped)
	}))
	defer up.Close()
	g.models["cheap"] = provider.Model{Name: "cheap", URL: up.URL}
	srv := httptest.NewServer(g.routes())
	defer srv.Close()
	resp, e := http.Post(srv.URL+"/v1/chat/completions", "application/json", strings.NewReader(fmt.Sprintf(`{"messages":[{"role":"user","content":"ok"}],"stream":true,"metadata":{"scope":%q,"session_id":%q}}`, s, s)))
	if e != nil {
		t.Fatal(e)
	}
	_, e = bufio.NewReader(resp.Body).ReadString('\n')
	resp.Body.Close()
	if e != nil {
		t.Fatal(e)
	}
	select {
	case <-stopped:
	case <-time.After(3 * time.Second):
		t.Fatal("upstream still running")
	}
	srv.Close()
	b, e := g.store.Balance(t.Context(), s)
	if e != nil || b.Reserved == 0 || b.Spent != 0 {
		t.Fatal(b, e)
	}
}

// ChatMessage.content is required. Explicit null must not select a default
// budget or output limit. None of these requests may reach a provider.
func TestInvalidChatNeverReserves(t *testing.T) {
	g, scope := fixture(t)
	var calls atomic.Int32
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		fmt.Fprint(w, `{"choices":[{"message":{"content":"unexpected"}}]}`)
	}))
	defer up.Close()
	g.models["cheap"] = provider.Model{Name: "cheap", URL: up.URL}
	for _, body := range []string{
		`{"messages":[{"role":"user"}]}`,
		`{"messages":[{"role":"user","content":null}]}`,
		`{"messages":[{"role":"user","content":"ok"}],"metadata":null}`,
		`{"messages":[{"role":"user","content":"ok"}],"stream":null}`,
		`{"messages":[{"role":"user","content":"ok"}],"metadata":{"scope":null}}`,
		`{"messages":[{"role":"user","content":"ok"}],"metadata":{"scope":"bad\u0000scope"}}`,
		`{"messages":[{"role":"user","content":"ok"}],"metadata":{"max_output_tokens":null}}`,
	} {
		w := httptest.NewRecorder()
		g.routes().ServeHTTP(w, httptest.NewRequest("POST", "/v1/chat/completions", strings.NewReader(body)))
		if w.Code != 400 {
			t.Errorf("%s: status %d", body, w.Code)
		}
	}
	totals, err := g.store.Totals(t.Context(), []string{scope})
	if err != nil || calls.Load() != 0 || totals.Attempts != 0 || totals.Actual != 0 || totals.Reserved != 0 {
		t.Fatal(calls.Load(), totals, err)
	}
}
