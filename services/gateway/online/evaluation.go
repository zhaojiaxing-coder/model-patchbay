package main

import (
	"crypto/subtle"
	"embed"
	"encoding/json"
	"io/fs"
	"net/http"
	"regexp"
	"strings"

	"modelpatchbay/gateway/internal/routing"
)

// Include the actual compiled routing sources, not a hash of the Python reference.
//
//go:embed inbound.go chat.go stream.go control.go *.lua internal/ledger/*.go internal/ledger/schema.sql internal/provider/*.go internal/routing/*.go
var sources embed.FS

var evalID = regexp.MustCompile(`^eval_[0-9a-f]{64}$`)
var digestID = regexp.MustCompile(`^[0-9a-f]{64}$`)

func sourceDigest() string {
	var b strings.Builder
	err := fs.WalkDir(sources, ".", func(path string, d fs.DirEntry, err error) error {
		if err != nil || d.IsDir() || strings.HasSuffix(path, "_test.go") {
			return err
		}
		body, err := sources.ReadFile(path)
		if err != nil {
			return err
		}
		b.WriteString(path)
		b.WriteByte(0)
		b.Write(body)
		b.WriteByte(0)
		return nil
	})
	if err != nil {
		// A partial digest would let incompatible evaluation runs share a revision.
		panic("cannot fingerprint embedded gateway sources: " + err.Error())
	}
	return hash(b.String())
}

func (g *gateway) runtime() object {
	models := object{}
	for tier, m := range g.models {
		p := routing.Prices(tier, m.Name)
		models[tier] = object{
			"model":    m.Name,
			"provider": m.Kind(),
			"endpoint": hash(m.URL),
			"price":    object{"input_per_1k_micros": p.InputPer1K, "output_per_1k_micros": p.OutputPer1K, "currency": g.currency, "version": "v1"},
		}
	}
	return object{
		"implementation":  "go",
		"router":          sourceDigest(),
		"prompt":          g.prompt,
		"currency":        g.currency,
		"models":          models,
		"profiles":        routing.Profiles(),
		"default_profile": g.profile,
	}
}

func (g *gateway) evaluation(mux *http.ServeMux) http.Handler {
	runtime := g.runtime()
	data, _ := json.Marshal(runtime)
	version := hash(string(data))
	runtime["revision"] = version
	mux.HandleFunc("GET /internal/eval/runtime", func(w http.ResponseWriter, r *http.Request) { reply(w, 200, runtime) })
	mux.HandleFunc("POST /internal/eval/budget", func(w http.ResponseWriter, r *http.Request) {
		var v struct {
			Scope, Hash string
			Limit       int64
		}
		if json.NewDecoder(http.MaxBytesReader(w, r.Body, 2048)).Decode(&v) != nil || !evalID.MatchString(v.Scope) || !digestID.MatchString(v.Hash) || v.Limit <= 0 || v.Limit > 100000000 {
			reply(w, 400, object{"detail": "invalid evaluation budget"})
			return
		}
		if e := g.store.Budget(r.Context(), v.Scope, g.currency, v.Limit, v.Hash); e != nil {
			reply(w, 409, object{"detail": "evaluation budget unavailable or changed"})
			return
		}
		reply(w, 200, object{"ok": true})
	})
	mux.HandleFunc("POST /internal/eval/totals", func(w http.ResponseWriter, r *http.Request) {
		var scopes []string
		if json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&scopes) != nil || len(scopes) == 0 {
			reply(w, 400, nil)
			return
		}
		for _, s := range scopes {
			if !evalID.MatchString(s) {
				reply(w, 400, nil)
				return
			}
		}
		totals, e := g.store.Totals(r.Context(), scopes)
		if e != nil {
			fail(w, e)
			return
		}
		reply(w, 200, totals)
	})
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/health" && r.URL.Path != "/metrics" {
			if g.token == "" || subtle.ConstantTimeCompare([]byte(r.Header.Get("X-Eval-Token")), []byte(g.token)) != 1 {
				reply(w, 401, nil)
				return
			}
			if rev := r.Header.Get("X-Eval-Revision"); rev != "" && rev != version {
				reply(w, 409, object{"detail": "runtime changed"})
				return
			}
		}
		mux.ServeHTTP(w, r)
	})
}
