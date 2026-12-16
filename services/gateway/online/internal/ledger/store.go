// Package ledger shares the existing PostgreSQL tables with the reference gateway.
package ledger

import (
	"context"
	"crypto/rand"
	_ "embed"
	"encoding/binary"
	"errors"
	"sync"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

//go:embed schema.sql
var schema string

type Store struct {
	Observe func(string, string, time.Time)
	pool    *pgxpool.Pool
	owner   *pgx.Conn
	ownerID int64
	mu      sync.Mutex
}

func Open(ctx context.Context, dsn string) (*Store, error) {
	cfg, err := pgxpool.ParseConfig(dsn)
	if err != nil {
		return nil, err
	}
	cfg.MaxConns = 10
	pool, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		return nil, err
	}
	conn, err := pgx.Connect(ctx, dsn)
	if err != nil {
		pool.Close()
		return nil, err
	}
	var b [8]byte
	rand.Read(b[:])
	s := &Store{pool: pool, owner: conn, ownerID: int64(binary.BigEndian.Uint64(b[:]) >> 1)}
	var ok bool
	if err = conn.QueryRow(ctx, "select pg_try_advisory_lock($1)", s.ownerID).Scan(&ok); err != nil || !ok {
		s.Close()
		return nil, errors.New("owner lock unavailable")
	}
	err = pgx.BeginFunc(ctx, pool, func(tx pgx.Tx) error {
		if _, e := tx.Exec(ctx, "select pg_advisory_xact_lock(-781041122)"); e != nil {
			return e
		}
		// Even ALTER ... IF NOT EXISTS acquires ACCESS EXCLUSIVE. Avoid taking
		// it at every startup, especially when another instance is settling.
		var current bool
		if e := tx.QueryRow(ctx, `select to_regclass('request_traces') is not null
 and to_regclass('idempotency_keys') is not null and to_regclass('idx_attempts_status') is not null
 and (select count(*) from pg_attribute where not attisdropped and
 ((attrelid=to_regclass('budgets') and attname='eval_input_hash') or
 (attrelid=to_regclass('attempts') and attname in ('owner_id','overage_micros'))))=3`).Scan(&current); e != nil {
			return e
		}
		if !current {
			if _, e := tx.Exec(ctx, schema); e != nil {
				return e
			}
		}
		_, e := tx.Exec(ctx, `delete from idempotency_keys k where status='in_progress' and not exists
 (select 1 from attempts a where a.request_id=k.request_id and a.scope=k.scope and a.status<>'RELEASED')`)
		return e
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

func (s *Store) Close() {
	s.pool.Close()
	s.mu.Lock()
	defer s.mu.Unlock()
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	if !s.owner.IsClosed() {
		_, _ = s.owner.Exec(ctx, "select pg_advisory_unlock($1)", s.ownerID)
	}
	s.owner.Close(ctx)
}

func (s *Store) alive(ctx context.Context) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.owner.Ping(ctx)
}

// A shared transaction lock conflicts with the live owner's exclusive session lock.
func (s *Store) Recover(ctx context.Context) error {
	rows, err := s.pool.Query(ctx, `select scope,request_id,attempt_no from attempts
 where status='RESERVED' and (owner_id is null or pg_try_advisory_xact_lock_shared(owner_id))`)
	if err != nil {
		return err
	}
	lost, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (Attempt, error) {
		var p Attempt
		e := row.Scan(&p.Scope, &p.ID, &p.No)
		return p, e
	})
	if err != nil {
		return err
	}
	for _, p := range lost {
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
	_, e := s.pool.Exec(ctx, `insert into budgets(scope,currency,limit_micros,updated_at,eval_input_hash)
 values($1,$2,$3,now(),nullif($4,'')) on conflict do nothing`, scope, currency, limit, hash)
	if e != nil || hash == "" {
		return e
	}
	var ok bool
	e = s.pool.QueryRow(ctx, "select exists(select from budgets where scope=$1 and eval_input_hash=$2 and currency=$3 and limit_micros=$4)", scope, hash, currency, limit).Scan(&ok)
	if e == nil && !ok {
		return errors.New("evaluation input changed, use a new run ID")
	}
	return e
}

type Balance struct {
	Currency               string
	Limit, Reserved, Spent int64
}

func (s *Store) Balance(ctx context.Context, scope string) (Balance, error) {
	var b Balance
	e := s.pool.QueryRow(ctx, "select currency,limit_micros,reserved_micros,spent_micros from budgets where scope=$1", scope).Scan(&b.Currency, &b.Limit, &b.Reserved, &b.Spent)
	return b, e
}

func (s *Store) Trace(ctx context.Context, id string) ([]byte, error) {
	var data []byte
	err := s.pool.QueryRow(ctx, `select (to_jsonb(t)-'total_cost_micros') ||
 jsonb_build_object('total_cost',total_cost_micros/1000000.0,'attempts',
 coalesce((select jsonb_agg(to_jsonb(a)-'scope'-'owner_id'-'request_id'-'currency' order by attempt_no)
 from attempts a where a.request_id=t.request_id),'[]')) from request_traces t where request_id=$1`, id).Scan(&data)
	return data, err
}
