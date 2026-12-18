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
	row, err := s.queries.GetTotals(ctx, scopes)
	if err != nil {
		return Totals{}, err
	}
	return Totals{
		Actual:   row.Actual,
		Overage:  row.Overage,
		Unknown:  row.Unknown,
		Attempts: row.Attempts,
		Reserved: row.Reserved,
		Oldest:   row.Oldest,
	}, nil
}
