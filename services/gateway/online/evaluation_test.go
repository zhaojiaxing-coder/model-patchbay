package main

import (
	"encoding/json"
	"net/http/httptest"
	"strings"
	"testing"
)

// Eval controls must be absent in production, and matrix requests must
// fail closed even if a previously fake deployment changes mid-run.
func TestEvaluationIsolation(t *testing.T) {
	g, s := fixture(t)
	check := func(path, body, token string, code int) {
		w := httptest.NewRecorder()
		r := httptest.NewRequest("POST", path, strings.NewReader(body))
		r.Header.Set("X-Eval-Token", token)
		g.routes().ServeHTTP(w, r)
		if w.Code != code {
			t.Fatalf("%s: %d %s", path, w.Code, w.Body.String())
		}
	}
	check("/internal/eval/budget", "{}", "", 404)
	g.eval = true
	g.token = "fixture"
	check("/internal/eval/budget", "{}", "", 401)
	check("/internal/eval/budget", "{}", "fixture", 400)
	check("/v1/chat/completions", "{}", "", 401)
	check("/v1/chat/completions", `{"messages":[]}`, "fixture", 400)
	g.eval = false
	w := post(g, s, "hi", false, "")
	var v struct{ Metadata struct{ Provider string } }
	if json.Unmarshal(w.Body.Bytes(), &v) != nil || v.Metadata.Provider != "cheap" {
		t.Fatal(w.Body.String())
	}
}
