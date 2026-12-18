// Package ledger shares the existing PostgreSQL tables with the reference gateway.
package ledger

import (
	"context"
	"crypto/rand"
	_ "embed"
	"encoding/binary"
	"errors"
	"fmt"
	"sync"
	"sync/atomic"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgtype"
	"github.com/jackc/pgx/v5/pgxpool"

	"modelpatchbay/gateway/internal/ledger/internal/db"
)

const (
	defaultPoolMaxConns    = 10
	schemaLockID           = int64(-781041122)
	ownerHeartbeatInterval = 2 * time.Second
	ownerPingTimeout       = time.Second
)

var ErrOwnerLost = errors.New("ledger owner lock lost")

//go:embed schema.sql
var schema string

type Store struct {
	Observe func(string, string, time.Time)
	pool    *pgxpool.Pool
	queries *db.Queries
	owner   *pgx.Conn
	ownerID int64

	alive    atomic.Bool
	stopOnce sync.Once
	stopCh   chan struct{}
	doneCh   chan struct{}
}

func Open(ctx context.Context, dsn string) (*Store, error) {
	cfg, err := pgxpool.ParseConfig(dsn)
	if err != nil {
		return nil, fmt.Errorf("parse ledger dsn: %w", err)
	}
	cfg.MaxConns = defaultPoolMaxConns

	pool, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		return nil, fmt.Errorf("create ledger pool: %w", err)
	}

	conn, err := pgx.Connect(ctx, dsn)
	if err != nil {
		pool.Close()
		return nil, fmt.Errorf("connect ledger owner: %w", err)
	}

	var b [8]byte
	_, _ = rand.Read(b[:])
	// pg_try_advisory_lock takes a signed 64-bit integer; mask to positive 63-bit ID.
	ownerID := int64(binary.BigEndian.Uint64(b[:]) >> 1)

	s := &Store{
		pool:    pool,
		queries: db.New(pool),
		owner:   conn,
		ownerID: ownerID,
		stopCh:  make(chan struct{}),
		doneCh:  make(chan struct{}),
	}

	ok, err := db.New(conn).TryAdvisoryLock(ctx, s.ownerID)
	if err != nil || !ok {
		close(s.doneCh)
		s.Close()
		if err != nil {
			return nil, fmt.Errorf("acquire owner lock: %w", err)
		}
		return nil, errors.New("owner lock unavailable")
	}

	s.alive.Store(true)
	go s.heartbeat()

	err = pgx.BeginFunc(ctx, pool, func(tx pgx.Tx) error {
		q := s.queries.WithTx(tx)
		if e := q.AdvisoryXactLock(ctx, schemaLockID); e != nil {
			return fmt.Errorf("acquire schema lock: %w", e)
		}

		// Even ALTER ... IF NOT EXISTS acquires ACCESS EXCLUSIVE. Avoid taking
		// it at every startup, especially when another instance is settling.
		var current bool
		if e := tx.QueryRow(ctx, `select to_regclass('request_traces') is not null
 and to_regclass('idempotency_keys') is not null and to_regclass('idx_attempts_status') is not null
 and (select count(*) from pg_attribute where not attisdropped and
 ((attrelid=to_regclass('budgets') and attname='eval_input_hash') or
 (attrelid=to_regclass('attempts') and attname in ('owner_id','overage_micros'))))=3`).Scan(&current); e != nil {
			return fmt.Errorf("check schema state: %w", e)
		}
		if !current {
			if _, e := tx.Exec(ctx, schema); e != nil {
				return fmt.Errorf("apply schema: %w", e)
			}
		}
		if e := q.CleanupOrphanIdempotencyKeys(ctx); e != nil {
			return fmt.Errorf("cleanup orphan idempotency keys: %w", e)
		}
		return nil
	})
	if err == nil {
		err = s.Recover(ctx)
	}
	if err != nil {
		s.Close()
		return nil, err
	}
	return s, nil
}

func (s *Store) heartbeat() {
	defer close(s.doneCh)
	ticker := time.NewTicker(ownerHeartbeatInterval)
	defer ticker.Stop()

	for {
		select {
		case <-s.stopCh:
			return
		case <-ticker.C:
			pingCtx, cancel := context.WithTimeout(context.Background(), ownerPingTimeout)
			err := s.owner.Ping(pingCtx)
			cancel()
			if err != nil {
				s.alive.Store(false)
				return
			}
		}
	}
}

func (s *Store) Close() {
	s.alive.Store(false)
	s.stopOnce.Do(func() {
		close(s.stopCh)
	})
	<-s.doneCh

	s.pool.Close()
	ctx, cancel := context.WithTimeout(context.Background(), ownerPingTimeout)
	defer cancel()
	if !s.owner.IsClosed() {
		_ = db.New(s.owner).AdvisoryUnlock(ctx, s.ownerID)
		_ = s.owner.Close(ctx)
	}
}

func (s *Store) checkAlive() error {
	if !s.alive.Load() {
		return ErrOwnerLost
	}
	return nil
}

// Recover marks orphaned RESERVED attempts as UNKNOWN.
// A shared transaction lock conflicts with the live owner's exclusive session lock.
func (s *Store) Recover(ctx context.Context) error {
	rows, err := s.queries.ListLostAttempts(ctx)
	if err != nil {
		return fmt.Errorf("list lost attempts: %w", err)
	}
	for _, r := range rows {
		p := Attempt{Scope: r.Scope, ID: r.RequestID, No: int(r.AttemptNo)}
		if e := s.Finish(ctx, p, Unknown, 0, "", nil); e != nil {
			return e
		}
	}
	return nil
}

func (s *Store) Budget(ctx context.Context, scope, currency string, limit int64, hash string) error {
	if scope == "" || limit < 0 {
		return ErrBudget
	}
	if err := s.queries.InsertBudgetIfAbsent(ctx, db.InsertBudgetIfAbsentParams{
		Scope:         scope,
		Currency:      currency,
		LimitMicros:   limit,
		EvalInputHash: hash,
	}); err != nil {
		return fmt.Errorf("insert budget: %w", err)
	}
	if hash == "" {
		return nil
	}
	ok, err := s.queries.CheckBudgetMatchesInput(ctx, db.CheckBudgetMatchesInputParams{
		Scope:         scope,
		EvalInputHash: pgtype.Text{String: hash, Valid: true},
		Currency:      currency,
		LimitMicros:   limit,
	})
	if err != nil {
		return fmt.Errorf("verify budget input hash: %w", err)
	}
	if !ok {
		return errors.New("evaluation input changed, use a new run ID")
	}
	return nil
}

type Balance struct {
	Currency               string
	Limit, Reserved, Spent int64
}

func (s *Store) Balance(ctx context.Context, scope string) (Balance, error) {
	row, err := s.queries.GetBalance(ctx, scope)
	if err != nil {
		return Balance{}, err
	}
	return Balance{
		Currency: row.Currency,
		Limit:    row.LimitMicros,
		Reserved: row.ReservedMicros,
		Spent:    row.SpentMicros,
	}, nil
}

func (s *Store) Trace(ctx context.Context, id string) ([]byte, error) {
	return s.queries.GetTraceJSON(ctx, id)
}
