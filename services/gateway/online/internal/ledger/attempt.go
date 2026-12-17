package ledger

import (
	"context"
	"errors"
	"time"

	"github.com/jackc/pgx/v5"
)

var (
	ErrBusy     = errors.New("duplicate request in progress")
	ErrPending  = errors.New("reconciliation_required")
	ErrBudget   = errors.New("insufficient budget")
	ErrCurrency = errors.New("currency mismatch")
)

const (
	Settled  = "SETTLED"
	Released = "RELEASED"
	Unknown  = "UNKNOWN"
)

type Attempt struct {
	ID, Scope, Currency, Key, Provider, Model, Session, Task, Reason, Prompt string
	No                                                                       int
	Amount                                                                   int64
	Start                                                                    time.Time
}

// Reserve returns a completed response before checking owner availability.
// No caller may dispatch until both the claim and the reservation commit.
func (s *Store) Reserve(ctx context.Context, p Attempt) ([]byte, error) {
	var replay []byte
	wait := time.Now()
	err := pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) error {
		if s.Observe != nil {
			s.Observe("pool_wait_seconds", "", wait)
		}
		lock := time.Now()
		var available int64
		var currency string
		if err := tx.QueryRow(ctx, "select limit_micros-spent_micros-reserved_micros,currency from budgets where scope=$1 for update", p.Scope).Scan(&available, &currency); err != nil {
			return err
		}
		if s.Observe != nil {
			s.Observe("budget_lock_seconds", "", lock)
		}
		if p.Key != "" {
			tag, err := tx.Exec(ctx, `insert into idempotency_keys(scope,idempotency_key,request_id,status,created_at)
 values($1,$2,$3,'in_progress',now()) on conflict do nothing`, p.Scope, p.Key, p.ID)
			if err != nil {
				return err
			}
			if tag.RowsAffected() == 0 {
				var state, id string
				var pending bool
				err = tx.QueryRow(ctx, `select k.status,k.response_json,k.request_id,exists(select from attempts a where
 a.scope=k.scope and a.request_id=k.request_id and a.status in ('UNKNOWN','SETTLED'))
 from idempotency_keys k where scope=$1 and idempotency_key=$2 for update`, p.Scope, p.Key).Scan(&state, &replay, &id, &pending)
				if err != nil {
					return err
				}
				if state == "completed" && len(replay) > 0 {
					return nil
				}
				if pending {
					return &Pending{ID: id}
				}
				if id != p.ID || p.No != 2 {
					return ErrBusy
				}
			}
		}
		if currency != p.Currency {
			return ErrCurrency
		}
		if p.Amount < 0 || available < p.Amount {
			return ErrBudget
		}
		if err := s.alive(ctx); err != nil {
			return err
		}
		if _, err := tx.Exec(ctx, `insert into attempts(request_id,attempt_no,scope,provider,model,currency,reserved_micros,status,price_version,created_at,updated_at,owner_id)
 values($1,$2,$3,$4,$5,$6,$7,'RESERVED','v1',now(),now(),$8)`, p.ID, p.No, p.Scope, p.Provider, p.Model, currency, p.Amount, s.ownerID); err != nil {
			return err
		}
		_, err := tx.Exec(ctx, "update budgets set reserved_micros=reserved_micros+$2,updated_at=now() where scope=$1", p.Scope, p.Amount)
		return err
	})
	return replay, err
}

type Pending struct{ ID string }

func (*Pending) Error() string { return ErrPending.Error() }
func (*Pending) Unwrap() error { return ErrPending }

func trace(ctx context.Context, tx pgx.Tx, p Attempt, status string, cost int64) error {
	ms := int64(0)
	if !p.Start.IsZero() {
		ms = time.Since(p.Start).Milliseconds()
	}
	_, e := tx.Exec(ctx, `insert into request_traces(request_id,session_id,task,route_reason,provider,model,prompt_version,status,total_cost_micros,currency,latency_ms,created_at)
 values($1,nullif($2,''),nullif($3,''),$4,nullif($5,''),nullif($6,''),nullif($7,''),$8,$9,$10,$11,now())
 on conflict(request_id) do update set provider=excluded.provider,model=excluded.model,route_reason=excluded.route_reason,
 status=excluded.status,total_cost_micros=excluded.total_cost_micros,latency_ms=excluded.latency_ms`, p.ID, p.Session, p.Task, p.Reason, p.Provider, p.Model, p.Prompt, status, cost, p.Currency, ms)
	return e
}
func (s *Store) Reject(ctx context.Context, p Attempt, status string) error {
	return pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) error { return trace(ctx, tx, p, status, 0) })
}

// Finish always locks the budget before the attempt. An empty status marks an
// intermediate release (retain claim for fallback) or orphan recovery.
func (s *Store) Finish(ctx context.Context, p Attempt, target string, actual int64, status string, snapshot []byte) error {
	if actual < 0 || target != Released && target != Unknown && target != Settled {
		return errors.New("invalid settlement")
	}
	return pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) error {
		if _, e := tx.Exec(ctx, "select 1 from budgets where scope=$1 for update", p.Scope); e != nil {
			return e
		}
		var state string
		var amount int64
		if e := tx.QueryRow(ctx, "select status,reserved_micros from attempts where request_id=$1 and attempt_no=$2 and scope=$3 for update", p.ID, p.No, p.Scope).Scan(&state, &amount); e != nil {
			return e
		}
		if state == Settled || state == Released {
			if target != state && target != Unknown {
				return errors.New("conflicting terminal state")
			}
			return nil
		}
		var charge int64
		if target == Settled {
			charge = min(amount, actual)
		}
		if target != Unknown {
			if _, e := tx.Exec(ctx, "update budgets set reserved_micros=reserved_micros-$2,spent_micros=spent_micros+$3,updated_at=now() where scope=$1", p.Scope, amount, charge); e != nil {
				return e
			}
		}
		if _, e := tx.Exec(ctx, `update attempts set status=$3,settled_micros=case when $3='SETTLED' then $4::bigint end,
 usage_source=case when $3='SETTLED' then 'provider' end,overage_micros=$5,updated_at=now() where request_id=$1 and attempt_no=$2`, p.ID, p.No, target, actual, actual-charge); e != nil {
			return e
		}
		if status == "" {
			return nil
		}
		if e := trace(ctx, tx, p, status, actual); e != nil {
			return e
		}
		if p.Key == "" {
			return nil
		}
		if target == Released {
			_, e := tx.Exec(ctx, "delete from idempotency_keys where scope=$1 and idempotency_key=$2 and request_id=$3 and status='in_progress'", p.Scope, p.Key, p.ID)
			return e
		}
		if snapshot == nil {
			return nil
		}
		tag, e := tx.Exec(ctx, "update idempotency_keys set status='completed',response_json=$4 where scope=$1 and idempotency_key=$2 and request_id=$3 and status='in_progress' and $4::jsonb->>'id'=$3", p.Scope, p.Key, p.ID, snapshot)
		if e == nil && tag.RowsAffected() != 1 {
			return ErrBusy
		}
		return e
	})
}

// Discard a claim whose next attempt could not be reserved.
func (s *Store) Discard(ctx context.Context, p Attempt) error {
	if p.Key == "" {
		return nil
	}
	_, e := s.pool.Exec(ctx, `delete from idempotency_keys k where scope=$1 and idempotency_key=$2 and request_id=$3 and status='in_progress' and not exists (select from attempts a where a.request_id=k.request_id and a.status<>'RELEASED')`, p.Scope, p.Key, p.ID)
	return e
}
