package ledger

import (
	"context"
	"errors"
	"fmt"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgtype"

	"modelpatchbay/gateway/internal/ledger/internal/db"
)

const defaultPriceVersion = "v1"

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
	ID, Scope, Currency, Key, Provider, Model, Session, Task, Reason, Prompt, PriceVersion string
	No                                                                                     int
	Amount                                                                                 int64
	Start                                                                                  time.Time
}

// Reserve returns a completed response before checking owner availability.
// No caller may dispatch until both the claim and the reservation commit.
func (s *Store) Reserve(ctx context.Context, p Attempt) ([]byte, error) {
	var replay []byte
	wait := time.Now()
	err := pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) error {
		q := s.queries.WithTx(tx)
		if s.Observe != nil {
			s.Observe("pool_wait_seconds", "", wait)
		}

		lock := time.Now()
		budget, err := q.LockBudgetForReserve(ctx, p.Scope)
		if err != nil {
			return fmt.Errorf("lock budget: %w", err)
		}
		if s.Observe != nil {
			s.Observe("budget_lock_seconds", "", lock)
		}

		if p.Key != "" {
			rows, err := q.ClaimIdempotencyKey(ctx, db.ClaimIdempotencyKeyParams{
				Scope:          p.Scope,
				IdempotencyKey: p.Key,
				RequestID:      p.ID,
			})
			if err != nil {
				return fmt.Errorf("claim idempotency key: %w", err)
			}
			if rows == 0 {
				existing, err := q.LockIdempotencyKey(ctx, db.LockIdempotencyKeyParams{
					Scope:          p.Scope,
					IdempotencyKey: p.Key,
				})
				if err != nil {
					return fmt.Errorf("lock idempotency key: %w", err)
				}
				if existing.Status == "completed" && len(existing.ResponseJson) > 0 {
					replay = existing.ResponseJson
					return nil
				}
				if existing.Pending {
					return &Pending{ID: existing.RequestID}
				}
				if existing.RequestID != p.ID || p.No != 2 {
					return ErrBusy
				}
			}
		}

		if budget.Currency != p.Currency {
			return ErrCurrency
		}
		if p.Amount < 0 || budget.Available < p.Amount {
			return ErrBudget
		}
		if err := s.checkAlive(); err != nil {
			return err
		}

		priceVersion := p.PriceVersion
		if priceVersion == "" {
			priceVersion = defaultPriceVersion
		}
		if err := q.InsertAttempt(ctx, db.InsertAttemptParams{
			RequestID:      p.ID,
			AttemptNo:      int32(p.No),
			Scope:          p.Scope,
			Provider:       p.Provider,
			Model:          p.Model,
			Currency:       budget.Currency,
			ReservedMicros: p.Amount,
			PriceVersion:   pgtype.Text{String: priceVersion, Valid: true},
			OwnerID:        pgtype.Int8{Int64: s.ownerID, Valid: true},
		}); err != nil {
			return fmt.Errorf("insert attempt: %w", err)
		}
		if err := q.AddBudgetReserved(ctx, db.AddBudgetReservedParams{
			Scope:          p.Scope,
			ReservedMicros: p.Amount,
		}); err != nil {
			return fmt.Errorf("reserve budget: %w", err)
		}
		return nil
	})
	return replay, err
}

type Pending struct{ ID string }

func (*Pending) Error() string { return ErrPending.Error() }
func (*Pending) Unwrap() error { return ErrPending }

func trace(ctx context.Context, q *db.Queries, p Attempt, status string, cost int64) error {
	var ms int32
	if !p.Start.IsZero() {
		ms = int32(time.Since(p.Start).Milliseconds())
	}
	return q.UpsertRequestTrace(ctx, db.UpsertRequestTraceParams{
		RequestID:       p.ID,
		SessionID:       p.Session,
		Task:            p.Task,
		RouteReason:     pgtype.Text{String: p.Reason, Valid: p.Reason != ""},
		Provider:        p.Provider,
		Model:           p.Model,
		PromptVersion:   p.Prompt,
		Status:          status,
		TotalCostMicros: cost,
		Currency:        p.Currency,
		LatencyMs:       pgtype.Int4{Int32: ms, Valid: true},
	})
}

func (s *Store) Reject(ctx context.Context, p Attempt, status string) error {
	return pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) error {
		return trace(ctx, s.queries.WithTx(tx), p, status, 0)
	})
}

// Finish always locks the budget before the attempt. An empty status marks an
// intermediate release (retain claim for fallback) or orphan recovery.
func (s *Store) Finish(ctx context.Context, p Attempt, target string, actual int64, status string, snapshot []byte) error {
	if actual < 0 || target != Released && target != Unknown && target != Settled {
		return errors.New("invalid settlement")
	}
	return pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) error {
		q := s.queries.WithTx(tx)
		if err := q.LockBudgetForFinish(ctx, p.Scope); err != nil {
			return fmt.Errorf("lock budget for finish: %w", err)
		}
		att, err := q.LockAttemptForFinish(ctx, db.LockAttemptForFinishParams{
			RequestID: p.ID,
			AttemptNo: int32(p.No),
			Scope:     p.Scope,
		})
		if err != nil {
			return fmt.Errorf("lock attempt for finish: %w", err)
		}
		if att.Status == Settled || att.Status == Released {
			if target != att.Status && target != Unknown {
				return errors.New("conflicting terminal state")
			}
			return nil
		}

		var charge int64
		if target == Settled {
			charge = min(att.ReservedMicros, actual)
		}
		if target != Unknown {
			if err := q.SettleBudget(ctx, db.SettleBudgetParams{
				Scope:          p.Scope,
				ReservedMicros: att.ReservedMicros,
				SpentMicros:    charge,
			}); err != nil {
				return fmt.Errorf("settle budget: %w", err)
			}
		}
		if err := q.UpdateAttemptFinish(ctx, db.UpdateAttemptFinishParams{
			RequestID:     p.ID,
			AttemptNo:     int32(p.No),
			Status:        target,
			SettledMicros: actual,
			OverageMicros: actual - charge,
		}); err != nil {
			return fmt.Errorf("update attempt finish: %w", err)
		}

		if status == "" {
			return nil
		}
		if err := trace(ctx, q, p, status, actual); err != nil {
			return fmt.Errorf("upsert trace: %w", err)
		}
		if p.Key == "" {
			return nil
		}
		if target == Released {
			return q.DeleteInProgressIdempotencyKey(ctx, db.DeleteInProgressIdempotencyKeyParams{
				Scope:          p.Scope,
				IdempotencyKey: p.Key,
				RequestID:      p.ID,
			})
		}
		if snapshot == nil {
			return nil
		}
		rows, err := q.CompleteIdempotencyKey(ctx, db.CompleteIdempotencyKeyParams{
			Scope:          p.Scope,
			IdempotencyKey: p.Key,
			RequestID:      p.ID,
			ResponseJson:   snapshot,
		})
		if err != nil {
			return fmt.Errorf("complete idempotency key: %w", err)
		}
		if rows != 1 {
			return ErrBusy
		}
		return nil
	})
}

// Discard a claim whose next attempt could not be reserved.
func (s *Store) Discard(ctx context.Context, p Attempt) error {
	if p.Key == "" {
		return nil
	}
	return s.queries.DiscardIdempotencyKey(ctx, db.DiscardIdempotencyKeyParams{
		Scope:          p.Scope,
		IdempotencyKey: p.Key,
		RequestID:      p.ID,
	})
}
