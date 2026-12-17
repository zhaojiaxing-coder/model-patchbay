package main

import (
	"context"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"

	"modelpatchbay/gateway/internal/ledger"
	"modelpatchbay/gateway/internal/provider"
	"modelpatchbay/gateway/internal/routing"
)

var errClient = errors.New("downstream closed")

func (g *gateway) chat(w http.ResponseWriter, r *http.Request) {
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 8<<20))
	q, ok := g.decodeChat(dec)
	if !ok || dec.Decode(new(any)) != io.EOF {
		reply(w, 400, object{"detail": "invalid chat request"})
		return
	}
	if _, e := g.store.Balance(r.Context(), q.Meta.Scope); e != nil {
		fail(w, e)
		return
	}
	p := ledger.Attempt{ID: "req_" + rand.Text(), No: 1, Scope: q.Meta.Scope, Currency: g.currency, Session: traceText(q.Meta.Session), Prompt: traceText(q.Meta.Prompt), Task: traceText(q.Meta.Task), Start: time.Now()}
	if hasCard(q.Messages) {
		p.Reason = "guardrail_payment_card"
		if g.store.Reject(r.Context(), p, p.Reason) == nil {
			w.Header().Set("X-Request-ID", p.ID)
		}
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
		fail(w, err)
		return
	}
	p.Provider = decision.Tier
	p.Reason = traceText(decision.Reason)
	s := stream{w: w, id: p.ID}
	if q.Stream {
		defer func() {
			label := "empty"
			if r.Context().Err() != nil {
				label = "cancel"
			} else if s.visible {
				label = "visible"
			}
			g.metrics.add(fmt.Sprintf("stream_end_total{state=%q}", label), 1)
		}()
	}
	for {
		p.Model = g.models[p.Provider].Name
		p.Amount = routing.Cost(p.Provider, p.Model, provider.RuneLength(q.Messages)+4, int64(q.Meta.Max))
		// Reservation and termination must finish even when the caller disconnects.
		ctx, cancel := context.WithTimeout(context.WithoutCancel(r.Context()), 5*time.Second)
		replay, err := g.store.Reserve(ctx, p)
		cancel()
		if err != nil {
			if p.No == 2 {
				g.store.Reject(r.Context(), p, "fallback_unavailable")
				g.store.Discard(r.Context(), p)
			}
			if s.started {
				s.failure("fallback_unavailable", true)
			} else {
				fail(w, err)
			}
			return
		}
		if replay != nil {
			reply(w, 200, json.RawMessage(replay))
			return
		}
		finish, denied, delay := g.control.acquire(r.Context(), p)
		if denied != "" {
			retry := denied == "provider_circuit_open" && p.No == 1
			status := denied
			if retry {
				status = ""
			}
			if e := g.end(p, ledger.Released, 0, status, nil); e != nil {
				fail(w, e)
				return
			}
			if retry {
				fallback(&p)
				continue
			}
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
		if q.Stream {
			s.start()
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
		g.span(r.Context(), name, outbound, object{"provider.name": p.Provider, "provider.model": p.Model, "provider.attempt": p.No})
		outcome := "ok"
		if err != nil {
			outcome = "provider_error"
		} else if res.Incomplete {
			outcome = "incomplete"
		}
		g.metrics.add(fmt.Sprintf("provider_calls_total{%s,result=%q}", labels, outcome), 1)
		if err != nil {
			if r.Context().Err() != nil || errors.Is(err, errClient) {
				finish("neutral")
				g.end(p, ledger.Unknown, 0, "cancelled", nil)
				return
			}
			if errors.Is(err, provider.ErrRejected) {
				finish("neutral")
			} else {
				finish("failure")
			}
			if q.Stream && !s.visible && p.No == 1 {
				if e := g.end(p, ledger.Released, 0, "", nil); e != nil {
					s.failure("internal_error", false)
					return
				}
				fallback(&p)
				continue
			}
			if q.Stream {
				g.end(p, ledger.Unknown, 0, "provider_error", nil)
				s.failure("upstream_error", p.No == 2)
			} else if e := g.end(p, ledger.Released, 0, "provider_error", nil); e != nil {
				fail(w, e)
			} else {
				fail(w, provider.ErrProvider)
			}
			return
		}
		if res.Incomplete {
			finish("failure")
		} else {
			finish("success")
		}
		g.complete(w, q, p, res, &s)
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
func (g *gateway) complete(w http.ResponseWriter, q request, p ledger.Attempt, res provider.Result, s *stream) {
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
	usage := object{"prompt_tokens": res.InputTokens, "completion_tokens": res.OutputTokens}
	if q.Stream {
		if e := g.end(p, target, actual, status, nil); e != nil {
			s.failure("internal_error", p.No == 2)
			return
		}
		if !res.UsageKnown {
			usage = nil
		}
		var reason any
		if res.FinishReason != "" {
			reason = res.FinishReason
		}
		s.write("done", object{"finish_reason": reason, "incomplete": res.Incomplete, "usage_source": source, "usage": usage, "cost": amount(actual), "overage": amount(over), "provider": p.Provider, "model": p.Model, "fallback_used": p.No == 2})
		return
	}
	usage["total_tokens"] = res.InputTokens + res.OutputTokens
	body := object{"id": p.ID, "object": "chat.completion", "created": time.Now().Unix(), "model": res.Model,
		"choices": []object{{"index": 0, "message": provider.Message{Role: "assistant", Content: res.Content}, "finish_reason": "stop"}}, "usage": usage,
		"metadata": object{"request_id": p.ID, "provider": p.Provider, "route_reason": p.Reason, "prompt_version": p.Prompt, "cost": amount(actual), "currency": p.Currency, "reserved": amount(p.Amount), "overage": amount(over), "usage_source": source, "latency_ms": time.Since(p.Start).Milliseconds()}}
	snapshot, e := json.Marshal(body)
	if e == nil {
		e = g.end(p, target, actual, status, snapshot)
	}
	if e != nil {
		fail(w, e)
		return
	}
	reply(w, 200, json.RawMessage(snapshot))
}

type stream struct {
	w                http.ResponseWriter
	id               string
	started, visible bool
}

func (s *stream) start() {
	if s.started {
		return
	}
	s.started = true
	s.w.Header().Set("Content-Type", "text/event-stream; charset=utf-8")
	s.w.Header().Set("Cache-Control", "no-cache")
	s.w.Header().Set("X-Accel-Buffering", "no")
}
func (s *stream) write(kind string, data object) error {
	data["request_id"] = s.id
	b, e := json.Marshal(data)
	if e != nil {
		return e
	}
	c := http.NewResponseController(s.w)
	c.SetWriteDeadline(time.Now().Add(15 * time.Second))
	defer c.SetWriteDeadline(time.Time{})
	if _, e = fmt.Fprintf(s.w, "event: %s\ndata: %s\n\n", kind, b); e != nil || c.Flush() != nil {
		return errClient
	}
	return nil
}
func (s *stream) emit(d provider.Delta) error {
	s.visible = s.visible || d.Visible()
	data := object{"content": d.Content}
	if len(d.Tools) > 0 {
		data["tool_calls"] = object{"tool_calls": d.Tools}
	}
	return s.write("delta", data)
}
func (s *stream) failure(code string, fallback bool) {
	s.write("error", object{"code": code, "message": strings.ReplaceAll(code, "_", " ")})
	s.write("done", object{"incomplete": true, "finish_reason": nil, "usage_source": "unknown", "usage": nil, "cost": 0, "overage": 0, "fallback_used": fallback, "error": code})
}
