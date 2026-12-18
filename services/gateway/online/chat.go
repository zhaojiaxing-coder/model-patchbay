package main

import (
	"context"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"time"

	"github.com/jackc/pgx/v5"
	"modelpatchbay/gateway/internal/ledger"
	"modelpatchbay/gateway/internal/provider"
	"modelpatchbay/gateway/internal/routing"
)

func (g *gateway) recordOutcome(stream bool, status string) {
	g.metrics.addCounter("chat_outcomes_total", fmt.Sprintf("stream=%q,status=%q", strconv.FormatBool(stream), status), 1)
}

func (g *gateway) recordFallback(fromTier, toTier, reason, result string) {
	if fromTier == "" {
		return
	}
	g.metrics.addCounter("fallbacks_total", fmt.Sprintf("from=%q,to=%q,reason=%q,result=%q", fromTier, toTier, reason, result), 1)
}

func reserveOutcomeStatus(err error) string {
	switch {
	case errors.Is(err, ledger.ErrBudget):
		return "insufficient_budget"
	case errors.Is(err, ledger.ErrPending):
		return "reconciliation_required"
	case errors.Is(err, ledger.ErrBusy):
		return "duplicate_in_progress"
	case errors.Is(err, ledger.ErrCurrency):
		return "currency_mismatch"
	case errors.Is(err, pgx.ErrNoRows):
		return "scope_not_found"
	default:
		return "internal_error"
	}
}

func (g *gateway) chat(w http.ResponseWriter, r *http.Request) {
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 8<<20))
	q, ok := g.decodeChat(dec)
	if !ok || dec.Decode(new(any)) != io.EOF {
		g.recordOutcome(q.Stream, "invalid_request")
		reply(w, 400, object{"detail": "invalid chat request"})
		return
	}
	if _, e := g.store.Balance(r.Context(), q.Meta.Scope); e != nil {
		g.recordOutcome(q.Stream, reserveOutcomeStatus(e))
		fail(w, e)
		return
	}
	p := ledger.Attempt{
		ID:           "req_" + rand.Text(),
		No:           1,
		Scope:        q.Meta.Scope,
		Currency:     g.currency,
		Session:      traceText(q.Meta.Session),
		Prompt:       traceText(q.Meta.Prompt),
		Task:         traceText(q.Meta.Task),
		PriceVersion: g.priceVersion,
		Start:        time.Now(),
	}
	if hasCard(q.Messages) {
		p.Reason = "guardrail_payment_card"
		if g.store.Reject(r.Context(), p, p.Reason) == nil {
			w.Header().Set("X-Request-ID", p.ID)
		}
		g.recordOutcome(q.Stream, p.Reason)
		reply(w, 422, object{"detail": p.Reason})
		return
	}
	if q.Meta.Key != nil {
		p.Key = *q.Meta.Key
	}
	userMsgs := make([]string, 0, len(q.Messages))
	for _, m := range q.Messages {
		if m.Role == "user" {
			userMsgs = append(userMsgs, m.Content)
		}
	}
	decision, err := routing.Select(routing.Input{
		Task:           q.Meta.Task,
		UserMessages:   userMsgs,
		DefaultProfile: g.profile,
		ForceTier:      q.Meta.Force,
		RouteProfile:   q.Meta.Profile,
		EvalMode:       g.eval,
	})
	if err != nil {
		g.recordOutcome(q.Stream, "invalid_request")
		fail(w, err)
		return
	}
	p.Provider = decision.Tier
	p.Reason = traceText(decision.Reason)
	s := newStream(w, p.ID, g.writeTimeout)
	if q.Stream {
		defer func() {
			if !s.started {
				return
			}
			g.metrics.addGauge("streams_in_flight", "", -1)
			state := s.endState()
			g.metrics.addCounter("stream_end_total", fmt.Sprintf("state=%q", state), 1)
			g.metrics.observe("stream_duration_seconds", fmt.Sprintf("state=%q", state), s.startedAt)
		}()
	}

	var fallbackFrom, fallbackReason string
	for {
		p.Model = g.models[p.Provider].Name
		p.Amount = routing.Cost(p.Provider, p.Model, provider.RuneLength(q.Messages)+4, int64(q.Meta.Max))
		// Reservation and termination must finish even when the caller disconnects.
		ctx, cancel := context.WithTimeout(context.WithoutCancel(r.Context()), 5*time.Second)
		replay, err := g.store.Reserve(ctx, p)
		cancel()
		if err != nil {
			if p.No == 2 {
				rctx, rcancel := context.WithTimeout(context.Background(), 5*time.Second)
				_ = g.store.Reject(rctx, p, "fallback_unavailable")
				_ = g.store.Discard(rctx, p)
				rcancel()
				g.recordFallback(fallbackFrom, p.Provider, fallbackReason, "unavailable")
			}
			if s.started {
				g.recordOutcome(q.Stream, "fallback_unavailable")
				s.failure("fallback_unavailable", true)
			} else {
				g.recordOutcome(q.Stream, reserveOutcomeStatus(err))
				fail(w, err)
			}
			return
		}
		if replay != nil {
			g.recordOutcome(q.Stream, "replay")
			reply(w, 200, json.RawMessage(replay))
			return
		}
		finish, denied, delay := g.control.acquire(r.Context(), p)
		if denied != "" {
			retry := denied == "provider_circuit_open" && s.canFallback(p.No)
			status := denied
			if retry {
				status = ""
			}
			if e := g.end(p, ledger.Released, 0, status, nil); e != nil {
				if p.No == 2 {
					g.recordFallback(fallbackFrom, p.Provider, fallbackReason, "unavailable")
				}
				g.recordOutcome(q.Stream, "internal_error")
				if s.started {
					s.failure("internal_error", p.No == 2)
				} else {
					fail(w, e)
				}
				return
			}
			if retry {
				fallbackFrom, fallbackReason = p.Provider, "circuit_open"
				fallback(&p)
				continue
			}
			if p.No == 2 {
				g.recordFallback(fallbackFrom, p.Provider, fallbackReason, "unavailable")
			}
			g.recordOutcome(q.Stream, denied)
			if s.started {
				s.failure(denied, true)
				return
			}
			code := 503
			body := object{"detail": denied}
			if delay > 0 {
				w.Header().Set("Retry-After", fmt.Sprint(max(1, (delay+999)/1000)))
			}
			if denied == "provider_rate_limited" {
				code = 429
				body["retry_after_ms"] = delay
			}
			reply(w, code, body)
			return
		}
		if q.Stream && s.start() {
			g.metrics.addGauge("streams_in_flight", "", 1)
		}
		outbound := time.Now()
		labels := fmt.Sprintf("provider=%q,model=%q", p.Provider, p.Model)
		res, err := g.models[p.Provider].Call(r.Context(), provider.Request{
			Tier:      p.Provider,
			Messages:  q.Messages,
			MaxTokens: q.Meta.Max,
			Stream:    q.Stream,
		}, func(d provider.Delta) error {
			if !s.visible && d.Visible() {
				g.metrics.observe("first_token_latency_seconds", labels, p.Start)
				g.metrics.observe("upstream_first_seconds", fmt.Sprintf("provider=%q", p.Provider), outbound)
			}
			return s.emit(d)
		})
		name := "gateway.provider"
		if q.Stream {
			name += ".stream"
		}
		outcome := "ok"
		if err != nil {
			if r.Context().Err() != nil || errors.Is(err, errClient) {
				outcome = "cancelled"
			} else {
				outcome = "provider_error"
			}
		} else if res.Incomplete {
			outcome = "incomplete"
		}
		g.span(r.Context(), name, outbound, object{
			"gateway.request_id": p.ID,
			"gateway.fallback":   p.No == 2,
			"provider.name":      p.Provider,
			"provider.model":     p.Model,
			"provider.attempt":   p.No,
			"provider.outcome":   outcome,
		})
		g.metrics.addCounter("provider_calls_total", fmt.Sprintf("%s,result=%q", labels, outcome), 1)
		g.metrics.observe("provider_call_duration_seconds", fmt.Sprintf("%s,stream=%q", labels, strconv.FormatBool(q.Stream)), outbound)

		if err != nil {
			if r.Context().Err() != nil || errors.Is(err, errClient) {
				finish("neutral")
				_ = g.end(p, ledger.Unknown, 0, "cancelled", nil)
				if p.No == 2 {
					g.recordFallback(fallbackFrom, p.Provider, fallbackReason, "cancelled")
				}
				g.recordOutcome(q.Stream, "cancelled")
				return
			}
			if errors.Is(err, provider.ErrRejected) {
				finish("neutral")
			} else {
				finish("failure")
			}
			if q.Stream && s.canFallback(p.No) {
				if e := g.end(p, ledger.Released, 0, "", nil); e != nil {
					g.recordOutcome(q.Stream, "internal_error")
					s.failure("internal_error", false)
					return
				}
				fallbackFrom, fallbackReason = p.Provider, "provider_error"
				fallback(&p)
				continue
			}
			if p.No == 2 {
				g.recordFallback(fallbackFrom, p.Provider, fallbackReason, "error")
			}
			if q.Stream {
				_ = g.end(p, ledger.Unknown, 0, "provider_error", nil)
				g.recordOutcome(q.Stream, "upstream_error")
				s.failure("upstream_error", p.No == 2)
			} else if e := g.end(p, ledger.Released, 0, "provider_error", nil); e != nil {
				g.recordOutcome(q.Stream, "internal_error")
				fail(w, e)
			} else {
				g.recordOutcome(q.Stream, "provider_error")
				fail(w, provider.ErrProvider)
			}
			return
		}
		if res.Incomplete {
			finish("failure")
		} else {
			finish("success")
		}
		status := g.complete(w, q, p, res, &s)
		if p.No == 2 {
			fbResult := "ok"
			if status == "internal_error" {
				fbResult = "error"
			} else if res.Incomplete {
				fbResult = "incomplete"
			} else if s.cancelled {
				fbResult = "cancelled"
			}
			g.recordFallback(fallbackFrom, p.Provider, fallbackReason, fbResult)
		}
		g.recordOutcome(q.Stream, status)
		return
	}
}
func fallback(p *ledger.Attempt) {
	p.No = 2
	if p.Provider == routing.TierCheap {
		p.Provider = routing.TierStrong
	} else {
		p.Provider = routing.TierCheap
	}
	p.Reason += "; fallback=fallback(" + p.Task + ") -> tier=" + p.Provider
}
func (g *gateway) end(p ledger.Attempt, target string, actual int64, status string, snapshot []byte) error {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	return g.store.Finish(ctx, p, target, actual, status, snapshot)
}
func (g *gateway) complete(w http.ResponseWriter, q request, p ledger.Attempt, res provider.Result, s *stream) string {
	target, source, status := ledger.Settled, "provider", "ok"
	if res.Incomplete {
		status = "ok_incomplete"
	}
	if !res.UsageKnown {
		target, source, status = ledger.Unknown, "unknown", "ok_unknown_usage"
		if res.Incomplete {
			status = "incomplete_unknown_usage"
		}
	}
	actual := routing.Cost(p.Provider, p.Model, res.InputTokens, res.OutputTokens)
	over := max(0, actual-p.Amount)
	if q.Stream {
		if e := g.end(p, target, actual, status, nil); e != nil {
			s.failure("internal_error", p.No == 2)
			return "internal_error"
		}
		if s.done(p, res, source, actual, over) != nil {
			return "cancelled"
		}
		return status
	}
	usage := object{
		"prompt_tokens":     res.InputTokens,
		"completion_tokens": res.OutputTokens,
		"total_tokens":      res.InputTokens + res.OutputTokens,
	}
	body := object{"id": p.ID, "object": "chat.completion", "created": time.Now().Unix(), "model": res.Model,
		"choices": []object{{"index": 0, "message": provider.Message{Role: "assistant", Content: res.Content}, "finish_reason": "stop"}}, "usage": usage,
		"metadata": object{"request_id": p.ID, "provider": p.Provider, "route_reason": p.Reason, "prompt_version": p.Prompt, "cost": amount(actual), "currency": p.Currency, "reserved": amount(p.Amount), "overage": amount(over), "usage_source": source, "latency_ms": time.Since(p.Start).Milliseconds()}}
	snapshot, e := json.Marshal(body)
	if e == nil {
		e = g.end(p, target, actual, status, snapshot)
	}
	if e != nil {
		fail(w, e)
		return "internal_error"
	}
	reply(w, 200, json.RawMessage(snapshot))
	return status
}
