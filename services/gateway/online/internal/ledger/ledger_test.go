package ledger

import (
	"context"
	"crypto/rand"
	"encoding/json"
	"errors"
	"os"
	"testing"
	"time"
)

// docs/00 §10: a competing claim must never reserve twice. Recovery must
// retain the original request until late settlement and never debit overage.
func TestRecovery(t *testing.T) {
	ctx := context.Background()
	dsn := os.Getenv("GATEWAY_TEST_DATABASE_URL")
	if dsn == "" {
		t.Skip("requires dedicated database")
	}
	open := func() *Store {
		s, e := Open(ctx, dsn)
		if e != nil {
			t.Fatal(e)
		}
		t.Cleanup(s.Close)
		return s
	}
	a, b := open(), open()
	scope := "unit_" + rand.Text()
	t.Cleanup(func() {
		for _, q := range []string{"delete from request_traces where session_id=$1", "delete from idempotency_keys where scope=$1", "delete from attempts where scope=$1", "delete from budgets where scope=$1"} {
			if _, e := b.pool.Exec(ctx, q, scope); e != nil {
				t.Error(e)
			}
		}
	})
	if e := a.Budget(ctx, scope, "CNY", 10, ""); e != nil {
		t.Fatal(e)
	}
	p := Attempt{ID: rand.Text(), No: 1, Scope: scope, Key: "same", Currency: "CNY", Provider: "cheap", Model: "fake", Amount: 9, Session: scope}
	start := make(chan struct{})
	result := make(chan error, 2)
	for range 2 {
		go func() { <-start; _, e := a.Reserve(ctx, p); result <- e }()
	}
	close(start)
	e, f := <-result, <-result
	if e != nil {
		e, f = f, e
	}
	if e != nil || !errors.Is(f, ErrBusy) {
		t.Fatal(e, f)
	}
	check := func(spent, reserved int64) {
		t.Helper()
		v, e := b.Balance(ctx, scope)
		if e != nil || v.Spent != spent || v.Reserved != reserved || v.Reserved+v.Spent > v.Limit {
			t.Fatal(v, e)
		}
	}
	check(0, 9)
	if e = b.Recover(ctx); e != nil {
		t.Fatal(e)
	}
	if _, e = b.Reserve(ctx, p); !errors.Is(e, ErrBusy) {
		t.Fatal(e)
	}
	other := p
	other.Key = ""
	other.ID = rand.Text()
	if _, e = b.Reserve(ctx, other); !errors.Is(e, ErrBudget) {
		t.Fatal(e)
	}
	a.Close()
	if e = b.Recover(ctx); e != nil {
		t.Fatal(e)
	}
	if _, e = b.Reserve(ctx, p); !errors.Is(e, ErrPending) {
		t.Fatal(e)
	}
	check(0, 9)
	if e = b.Finish(ctx, p, Settled, 13, "ok", []byte("broken")); e == nil {
		t.Fatal("invalid snapshot committed")
	}
	check(0, 9)
	if e = b.Finish(ctx, p, Settled, 13, "ok", []byte("{}")); e == nil {
		t.Fatal("foreign snapshot accepted")
	}
	check(0, 9)
	snap, _ := json.Marshal(map[string]string{"id": p.ID})
	for range 2 {
		if e = b.Finish(ctx, p, Settled, 13, "ok", snap); e != nil {
			t.Fatal(e)
		}
	}
	check(9, 0)
	var over int
	if e = b.pool.QueryRow(ctx, "select overage_micros from attempts where request_id=$1", p.ID).Scan(&over); e != nil || over != 4 {
		t.Fatal(e, over)
	}
	if v, e := b.Reserve(ctx, p); e != nil || !json.Valid(v) {
		t.Fatal(e, string(v))
	}
}

// A schema-current startup must not take an exclusive table lock while
// another instance is serving traffic (observed SQLSTATE 40P01).
func TestStartupWithActiveTransaction(t *testing.T) {
	dsn := os.Getenv("GATEWAY_TEST_DATABASE_URL")
	if dsn == "" {
		t.Skip("dedicated database required")
	}
	s, e := Open(t.Context(), dsn)
	if e != nil {
		t.Fatal(e)
	}
	defer s.Close()
	tx, e := s.pool.Begin(t.Context())
	if e != nil {
		t.Fatal(e)
	}
	defer tx.Rollback(t.Context())
	if _, e = tx.Exec(t.Context(), "lock table budgets, attempts in row share mode"); e != nil {
		t.Fatal(e)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 2*time.Second)
	defer cancel()
	other, e := Open(ctx, dsn)
	if e != nil {
		t.Fatal(e)
	}
	other.Close()
}
