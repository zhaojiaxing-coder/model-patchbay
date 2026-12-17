package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"math/big"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/jackc/pgx/v5"
	"modelpatchbay/gateway/internal/ledger"
	"modelpatchbay/gateway/internal/provider"
	"modelpatchbay/gateway/internal/routing"
)

type gateway struct {
	token                            string
	metrics                          metrics
	spans                            chan object
	store                            *ledger.Store
	scope, currency, profile, prompt string
	models                           map[string]provider.Model
	control                          *control
	eval                             bool
	writeTimeout                     time.Duration
}

func env(k, d string) string {
	if s := os.Getenv(k); s != "" {
		return s
	}
	return d
}
func micros(s string) (int64, error) {
	x, ok := new(big.Rat).SetString(s)
	if ok && x.Sign() >= 0 {
		x.Mul(x, big.NewRat(1000000, 1))
		if x.IsInt() && x.Num().IsInt64() {
			return x.Num().Int64(), nil
		}
	}
	return 0, errors.New("invalid budget")
}
func main() {
	if e := run(); e != nil {
		log.Fatalf("gateway stopped (%T)", e)
	}
}
func run() error {
	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()
	store, e := ledger.Open(ctx, env("GATEWAY_DATABASE_URL", "postgresql://zhao@127.0.0.1:55432/model_patchbay"))
	if e != nil {
		return e
	}
	defer store.Close()
	g := &gateway{store: store, scope: env("GATEWAY_DEFAULT_SCOPE", "default"), currency: env("GATEWAY_CURRENCY", "CNY"), prompt: env("GATEWAY_PROMPT_VERSION", "v1"), profile: env("ROUTING_PROFILE", "rule"), models: map[string]provider.Model{}, eval: os.Getenv("GATEWAY_EVAL_MODE") == "true"}
	if g.eval {
		g.token = os.Getenv("GATEWAY_EVAL_TOKEN")
		if strings.TrimSpace(g.token) == "" {
			return errors.New("evaluation token required")
		}
	}
	if !routing.ValidProfile(g.profile) {
		return errors.New("invalid profile")
	}
	for tier, key := range map[string]string{routing.TierCheap: "GATEWAY_CHEAP_", routing.TierStrong: "GATEWAY_STRONG_"} {
		m := provider.Model{Name: env(key+"MODEL", "fake-"+tier), URL: os.Getenv(key + "BASE_URL"), Key: os.Getenv(key + "API_KEY")}
		if (m.URL == "") != (m.Key == "") {
			return errors.New("incomplete provider configuration")
		}
		g.models[tier] = m
	}
	if url := os.Getenv("OUTBOUND_REDIS_URL"); url != "" {
		g.control, e = newControl(url)
		if e != nil {
			return e
		}
		defer g.control.db.Close()
	}
	for scope, value := range map[string]string{g.scope: env("GATEWAY_DEFAULT_BUDGET", "1.00"), env("GATEWAY_BUSINESS_SCOPE", "business"): env("GATEWAY_BUSINESS_BUDGET", "5.00")} {
		limit, e := micros(value)
		if e != nil {
			return e
		}
		if e = store.Budget(ctx, scope, g.currency, limit, ""); e != nil {
			return e
		}
	}
	store.Observe = g.metrics.observe
	endpoint := os.Getenv("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT")
	if endpoint == "" {
		if root := strings.TrimRight(os.Getenv("OTEL_EXPORTER_OTLP_ENDPOINT"), "/"); root != "" {
			endpoint = strings.TrimSuffix(root, "/v1/traces") + "/v1/traces"
		}
	}
	if endpoint != "" {
		g.spans = make(chan object, 256)
		go g.export(ctx, endpoint)
	}
	srv := &http.Server{Addr: env("GATEWAY_ADDR", "127.0.0.1:8000"), Handler: g.routes(), ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 15 * time.Second, IdleTimeout: 60 * time.Second}
	done := make(chan error, 1)
	go func() { done <- srv.ListenAndServe() }()
	tick := time.NewTicker(15 * time.Second)
	defer tick.Stop()
	for {
		select {
		case <-ctx.Done():
			shutdown, stop := context.WithTimeout(context.Background(), 30*time.Second)
			defer stop()
			if e := srv.Shutdown(shutdown); e != nil {
				return srv.Close()
			}
			return nil
		case e := <-done:
			return e
		case <-tick.C:
			if e = store.Recover(ctx); e != nil {
				log.Print("ledger maintenance failed")
			}
		}
	}
}
func reply(w http.ResponseWriter, status int, value any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	json.NewEncoder(w).Encode(value)
}
func fail(w http.ResponseWriter, err error) {
	var pending *ledger.Pending
	status, msg := 500, "gateway internal error"
	switch {
	case errors.As(err, &pending):
		w.Header().Set("X-Request-ID", pending.ID)
		status, msg = 409, pending.Error()
	case errors.Is(err, ledger.ErrBusy):
		status, msg = 409, err.Error()
	case errors.Is(err, ledger.ErrBudget):
		status, msg = 402, err.Error()
	case errors.Is(err, ledger.ErrCurrency):
		status, msg = 400, err.Error()
	case errors.Is(err, pgx.ErrNoRows):
		status, msg = 404, "not found"
	case errors.Is(err, provider.ErrProvider):
		status, msg = 502, err.Error()
	}
	if status == 500 {
		log.Printf("gateway failure (%T)", err)
	}
	reply(w, status, object{"detail": msg})
}
func (g *gateway) routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, r *http.Request) { reply(w, 200, object{"status": "ok"}) })
	mux.HandleFunc("GET /v1/balance", func(w http.ResponseWriter, r *http.Request) {
		scope := r.URL.Query().Get("scope")
		if scope == "" {
			scope = g.scope
		}
		b, e := g.store.Balance(r.Context(), scope)
		if e != nil {
			fail(w, e)
			return
		}
		reply(w, 200, object{"scope": scope, "currency": b.Currency, "limit": amount(b.Limit), "spent": amount(b.Spent), "reserved": amount(b.Reserved), "available": amount(b.Limit - b.Spent - b.Reserved)})
	})
	mux.HandleFunc("GET /v1/traces/{id}", func(w http.ResponseWriter, r *http.Request) {
		data, e := g.store.Trace(r.Context(), r.PathValue("id"))
		if e != nil {
			fail(w, e)
			return
		}
		reply(w, 200, json.RawMessage(data))
	})
	mux.HandleFunc("POST /v1/chat/completions", g.chat)
	mux.HandleFunc("GET /metrics", g.prometheus)
	if g.eval {
		return g.evaluation(mux)
	}
	return g.observe(mux)
}
func amount(n int64) json.Number { return json.Number(fmt.Sprintf("%d.%06d", n/1000000, n%1000000)) }
