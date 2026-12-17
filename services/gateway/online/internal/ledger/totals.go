package ledger

import "context"

type Totals struct {
	Actual   int64   `json:"actual"`
	Overage  int64   `json:"overage"`
	Unknown  int64   `json:"unknown"`
	Attempts int64   `json:"attempts"`
	Reserved int64   `json:"reserved"`
	Oldest   float64 `json:"oldest"`
}

func (s *Store) Totals(ctx context.Context, scopes []string) (Totals, error) {
	var v Totals
	e := s.pool.QueryRow(ctx, `select coalesce(sum(settled_micros),0)::bigint,
 coalesce(sum(overage_micros),0)::bigint,count(*) filter(where status='UNKNOWN'),count(*),
 (select coalesce(sum(reserved_micros),0)::bigint from budgets where $1::text[] is null or scope=any($1)),
 coalesce(extract(epoch from now()-min(created_at) filter(where status='UNKNOWN')),0)::float8
 from attempts where $1::text[] is null or scope=any($1)`, scopes).Scan(&v.Actual, &v.Overage, &v.Unknown, &v.Attempts, &v.Reserved, &v.Oldest)
	return v, e
}
