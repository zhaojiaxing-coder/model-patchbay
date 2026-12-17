package main

import (
	"context"
	"crypto/rand"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"

	"modelpatchbay/gateway/internal/provider"
)

func TestRedisAdmission(t *testing.T) {
	url := os.Getenv("OUTBOUND_TEST_REDIS_URL")
	if url == "" {
		t.Skip("requires isolated Redis")
	}
	g, s := fixture(t)
	t.Setenv("OUTBOUND_BUCKET_CAPACITY", "1")
	t.Setenv("OUTBOUND_BUCKET_PER_MINUTE", "1")
	c, e := newControl(url)
	if e != nil {
		t.Fatal(e)
	}
	defer c.db.Close()
	g.control = c
	name := rand.Text()
	g.models["cheap"] = provider.Model{Name: name}
	pair := "cheap:" + name
	prefix := "patchbay:outbound:" + hash(pair)
	bucket := "patchbay:outbound:" + hash("interactive:faq_answer:"+pair) + ":bucket"
	defer c.db.Del(context.Background(), bucket, prefix+":calls", prefix+":failures", prefix+":breaker")
	for i, key := range []string{"a", "a", "b"} {
		w := post(g, s, "hi", false, key)
		if i < 2 && w.Code != 200 || i == 2 && (w.Code != 429 || w.Header().Get("Retry-After") == "") {
			t.Fatal(w.Code, w.Body.String())
		}
	}
	if e = c.db.Del(t.Context(), bucket).Err(); e != nil {
		t.Fatal(e)
	}
	if w := post(g, s, "hi", false, "b"); w.Code != 200 {
		t.Fatal(w.Body.String())
	}
	b, e := g.store.Balance(t.Context(), s)
	if e != nil || b.Reserved != 0 || b.Spent != 2 {
		t.Fatal(b, e)
	}
}
func TestStreamUsage(t *testing.T) {
	for _, end := range []bool{true, false} {
		g, s := fixture(t)
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			fmt.Fprintln(w, `data: {"choices":[{"delta":{"content":"x"},"finish_reason":"stop"}]}`)
			if end {
				fmt.Fprintln(w, `data: {"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5}}`)
				fmt.Fprintln(w, "data: [DONE]")
			}
		}))
		g.models["cheap"] = provider.Model{Name: "test", URL: srv.URL}
		w := post(g, s, "hi", true, "")
		srv.Close()
		if strings.Count(w.Body.String(), "event: done") != 1 || !strings.Contains(w.Body.String(), fmt.Sprintf(`"incomplete":%v`, !end)) {
			t.Fatal(w.Body.String())
		}
		b, e := g.store.Balance(t.Context(), s)
		if e != nil || end && (b.Reserved != 0 || b.Spent != 2) || !end && (b.Reserved == 0 || b.Spent != 0) {
			t.Fatal(b, e)
		}
	}
}
func TestProfilesAndTrace(t *testing.T) {
	g, s := fixture(t)
	w := post(g, s, "还是", false, "")
	var data struct {
		ID       string
		Metadata struct{ Provider string }
	}
	if json.Unmarshal(w.Body.Bytes(), &data) != nil || data.Metadata.Provider != "cheap" {
		t.Fatal(w.Body.String())
	}
	req := httptest.NewRequest("GET", "/v1/traces/"+data.ID, nil)
	trace := httptest.NewRecorder()
	g.routes().ServeHTTP(trace, req)
	if trace.Code != 200 || !strings.Contains(trace.Body.String(), "SETTLED") || strings.Contains(trace.Body.String(), "还是") {
		t.Fatal(trace.Body.String())
	}
}
