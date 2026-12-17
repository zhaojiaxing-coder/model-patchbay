package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strings"
	"time"

	"modelpatchbay/gateway/internal/ledger"
	"modelpatchbay/gateway/internal/provider"
)

const defaultStreamWriteTimeout = 15 * time.Second

var errClient = errors.New("downstream closed")

// stream owns the SSE response lifecycle: single header emission, first visible
// commit tracking, synchronous bounded writes with per-frame write deadlines,
// and at-most-once terminal event emission.
type stream struct {
	w            http.ResponseWriter
	id           string
	writeTimeout time.Duration
	started      bool
	visible      bool
	terminated   bool
	cancelled    bool
	startedAt    time.Time
}

func newStream(w http.ResponseWriter, id string, writeTimeout time.Duration) stream {
	return stream{
		w:            w,
		id:           id,
		writeTimeout: writeTimeout,
	}
}

func (s *stream) start() bool {
	if s.started {
		return false
	}
	s.started = true
	s.startedAt = time.Now()
	s.w.Header().Set("Content-Type", "text/event-stream; charset=utf-8")
	s.w.Header().Set("Cache-Control", "no-cache")
	s.w.Header().Set("X-Accel-Buffering", "no")
	return true
}

func (s *stream) observeDelta(d provider.Delta) bool {
	if s.visible || !d.Visible() {
		return false
	}
	s.visible = true
	return true
}

func (s *stream) canFallback(attemptNo int) bool {
	return attemptNo == 1 && !s.visible
}

func (s *stream) takeTerminal() bool {
	if s.terminated {
		return false
	}
	s.terminated = true
	return true
}

func (s *stream) endState() string {
	if s.cancelled || !s.terminated {
		return "cancel"
	}
	if s.visible {
		return "visible"
	}
	return "empty"
}

func (s *stream) write(kind string, data object) error {
	data["request_id"] = s.id
	b, e := json.Marshal(data)
	if e != nil {
		return e
	}
	timeout := s.writeTimeout
	if timeout <= 0 {
		timeout = defaultStreamWriteTimeout
	}
	c := http.NewResponseController(s.w)
	_ = c.SetWriteDeadline(time.Now().Add(timeout))
	defer func() { _ = c.SetWriteDeadline(time.Time{}) }()
	if _, e = fmt.Fprintf(s.w, "event: %s\ndata: %s\n\n", kind, b); e != nil || c.Flush() != nil {
		s.cancelled = true
		return errClient
	}
	return nil
}

func (s *stream) emit(d provider.Delta) error {
	s.observeDelta(d)
	data := object{"content": d.Content}
	if len(d.Tools) > 0 {
		data["tool_calls"] = object{"tool_calls": d.Tools}
	}
	return s.write("delta", data)
}

func (s *stream) done(p ledger.Attempt, res provider.Result, source string, actual, over int64) error {
	if !s.takeTerminal() {
		return nil
	}
	var usage any
	if res.UsageKnown {
		usage = object{
			"prompt_tokens":     res.InputTokens,
			"completion_tokens": res.OutputTokens,
		}
	}
	var reason any
	if res.FinishReason != "" {
		reason = res.FinishReason
	}
	return s.write("done", object{
		"finish_reason": reason,
		"incomplete":    res.Incomplete,
		"usage_source":  source,
		"usage":         usage,
		"cost":          amount(actual),
		"overage":       amount(over),
		"provider":      p.Provider,
		"model":         p.Model,
		"fallback_used": p.No == 2,
	})
}

func (s *stream) failure(code string, fallback bool) {
	if !s.takeTerminal() {
		return
	}
	if s.write("error", object{"code": code, "message": strings.ReplaceAll(code, "_", " ")}) != nil {
		return
	}
	_ = s.write("done", object{
		"incomplete":    true,
		"finish_reason": nil,
		"usage_source":  "unknown",
		"usage":         nil,
		"cost":          0,
		"overage":       0,
		"fallback_used": fallback,
		"error":         code,
	})
}
