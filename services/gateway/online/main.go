package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/jackc/pgx/v5"

	"modelpatchbay/gateway/internal/ledger"
	"modelpatchbay/gateway/internal/provider"
)

// LedgerStore defines the ledger operations required by the gateway.
type LedgerStore interface {
	Recover(ctx context.Context) error
	Budget(ctx context.Context, scope, currency string, limit int64, hash string) error
	Balance(ctx context.Context, scope string) (ledger.Balance, error)
	Trace(ctx context.Context, id string) ([]byte, error)
	Totals(ctx context.Context, scopes []string) (ledger.Totals, error)
	Reserve(ctx context.Context, p ledger.Attempt) ([]byte, error)
	Reject(ctx context.Context, p ledger.Attempt, status string) error
	Finish(ctx context.Context, p ledger.Attempt, target string, actual int64, status string, snapshot []byte) error
	Discard(ctx context.Context, p ledger.Attempt) error
}

type gateway struct {
	token                                          string
	metrics                                        metrics
	spans                                          chan object
	store                                          LedgerStore
	scope, currency, profile, prompt, priceVersion string
	models                                         map[string]provider.Model
	control                                        *control
	eval                                           bool
	writeTimeout                                   time.Duration
}

func main() {
	if err := run(); err != nil {
		log.Fatalf("gateway stopped (%T): %v", err, err)
	}
}

func run() error {
	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()

	cfg, err := loadConfig()
	if err != nil {
		return fmt.Errorf("load config: %w", err)
	}

	store, err := ledger.Open(ctx, cfg.DatabaseURL)
	if err != nil {
		return fmt.Errorf("open ledger: %w", err)
	}
	defer store.Close()

	g := &gateway{
		token:        cfg.EvalToken,
		store:        store,
		scope:        cfg.DefaultScope,
		currency:     cfg.Currency,
		profile:      cfg.RoutingProfile,
		prompt:       cfg.PromptVersion,
		priceVersion: cfg.PriceVersion,
		models:       cfg.Models,
		eval:         cfg.EvalMode,
	}

	if cfg.RedisURL != "" {
		g.control, err = newControl(cfg.RedisURL)
		if err != nil {
			return fmt.Errorf("connect outbound redis: %w", err)
		}
		defer g.control.db.Close()
	}

	for scope, limit := range cfg.Budgets {
		if err := store.Budget(ctx, scope, g.currency, limit, ""); err != nil {
			return fmt.Errorf("seed budget %q: %w", scope, err)
		}
	}

	store.Observe = g.metrics.observe
	if cfg.OTLPEndpoint != "" {
		g.spans = make(chan object, 256)
		go g.export(ctx, cfg.OTLPEndpoint)
	}

	srv := &http.Server{
		Addr:              cfg.Addr,
		Handler:           g.routes(),
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       15 * time.Second,
		IdleTimeout:       60 * time.Second,
	}
	done := make(chan error, 1)
	go func() { done <- srv.ListenAndServe() }()

	tick := time.NewTicker(15 * time.Second)
	defer tick.Stop()
	for {
		select {
		case <-ctx.Done():
			shutdown, stop := context.WithTimeout(context.Background(), 30*time.Second)
			defer stop()
			if err := srv.Shutdown(shutdown); err != nil {
				return srv.Close()
			}
			return nil
		case err := <-done:
			return err
		case <-tick.C:
			if err := store.Recover(ctx); err != nil {
				log.Printf("ledger maintenance failed: %v", err)
			}
		}
	}
}

func reply(w http.ResponseWriter, status int, value any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(value)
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
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, r *http.Request) {
		reply(w, 200, object{"status": "ok"})
	})
	mux.HandleFunc("GET /v1/balance", func(w http.ResponseWriter, r *http.Request) {
		scope := r.URL.Query().Get("scope")
		if scope == "" {
			scope = g.scope
		}
		b, err := g.store.Balance(r.Context(), scope)
		if err != nil {
			fail(w, err)
			return
		}
		reply(w, 200, object{
			"scope":     scope,
			"currency":  b.Currency,
			"limit":     amount(b.Limit),
			"spent":     amount(b.Spent),
			"reserved":  amount(b.Reserved),
			"available": amount(b.Limit - b.Spent - b.Reserved),
		})
	})
	mux.HandleFunc("GET /v1/traces/{id}", func(w http.ResponseWriter, r *http.Request) {
		data, err := g.store.Trace(r.Context(), r.PathValue("id"))
		if err != nil {
			fail(w, err)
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

func amount(n int64) json.Number {
	return json.Number(fmt.Sprintf("%d.%06d", n/1000000, n%1000000))
}
