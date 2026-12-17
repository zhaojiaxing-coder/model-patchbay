package main

import (
	"encoding/json"
	"io/fs"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"

	"modelpatchbay/gateway/internal/provider"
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

func TestRuntimeSourcesAndDigest(t *testing.T) {
	var paths []string
	err := fs.WalkDir(sources, ".", func(path string, d fs.DirEntry, err error) error {
		if err != nil || d.IsDir() {
			return err
		}
		paths = append(paths, path)
		return nil
	})
	if err != nil {
		t.Fatalf("WalkDir(sources): %v", err)
	}
	for _, required := range []string{
		"inbound.go",
		"chat.go",
		"stream.go",
		"control.go",
		"breaker_permit.lua",
		"breaker_result.lua",
		"token_bucket.lua",
		"internal/ledger/attempt.go",
		"internal/ledger/store.go",
		"internal/ledger/totals.go",
		"internal/ledger/schema.sql",
		"internal/provider/provider.go",
		"internal/routing/routing.go",
	} {
		if !slices.Contains(paths, required) {
			t.Fatalf("embedded sources missing %q; got %v", required, paths)
		}
	}

	g := &gateway{
		scope:    "default",
		currency: "CNY",
		profile:  "rule",
		prompt:   "v1",
		models: map[string]provider.Model{
			"cheap":  {Name: "fake-cheap"},
			"strong": {Name: "gpt-4o-mini", URL: "https://example.invalid/v1", Key: "k"},
		},
	}
	rt1 := g.runtime()
	rt2 := g.runtime()
	d1, _ := json.Marshal(rt1)
	d2, _ := json.Marshal(rt2)
	if string(d1) != string(d2) {
		t.Fatalf("runtime() not deterministic:\n%s\nvs\n%s", d1, d2)
	}
	routerDigest, _ := rt1["router"].(string)
	if !digestID.MatchString(routerDigest) {
		t.Fatalf("router digest = %q, want 64-char sha256 hex", routerDigest)
	}
	if rt1["implementation"] != "go" {
		t.Fatalf("implementation = %v, want go", rt1["implementation"])
	}
	profiles, _ := rt1["profiles"].([]string)
	if len(profiles) != 10 {
		t.Fatalf("profiles = %v, want 10 profiles", profiles)
	}
}

func TestInboundDecodeAndGuardrail(t *testing.T) {
	cases := []struct {
		name     string
		eval     bool
		body     string
		wantOK   bool
		wantCard bool
	}{
		{
			name:   "valid default request",
			body:   `{"messages":[{"role":"user","content":"hello"}]}`,
			wantOK: true,
		},
		{
			name:   "null message content rejected",
			body:   `{"messages":[{"role":"user","content":null}]}`,
			wantOK: false,
		},
		{
			name:   "online ignores invalid route_profile",
			eval:   false,
			body:   `{"messages":[{"role":"user","content":"hello"}],"metadata":{"route_profile":"nope","force_tier":"strong"}}`,
			wantOK: true,
		},
		{
			name:   "eval rejects invalid route_profile",
			eval:   true,
			body:   `{"messages":[{"role":"user","content":"hello"}],"metadata":{"scope":"eval_` + strings.Repeat("a", 64) + `","route_profile":"nope"}}`,
			wantOK: false,
		},
		{
			name:     "luhn payment card detected across unicode digits",
			body:     `{"messages":[{"role":"user","content":"卡号 ４１１１-1111 1111 1111"}]}`,
			wantOK:   true,
			wantCard: true,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			g := &gateway{scope: "default", prompt: "v1", eval: tc.eval}
			q, ok := g.decodeChat(json.NewDecoder(strings.NewReader(tc.body)))
			if ok != tc.wantOK {
				t.Fatalf("decodeChat() ok = %v, want %v", ok, tc.wantOK)
			}
			if !ok {
				return
			}
			if got := hasCard(q.Messages); got != tc.wantCard {
				t.Fatalf("hasCard() = %v, want %v", got, tc.wantCard)
			}
		})
	}
}
