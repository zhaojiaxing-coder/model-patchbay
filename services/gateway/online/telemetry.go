package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Metric keys use fixed routes, provider configuration and finite result enums.
type metrics struct {
	mu     sync.Mutex
	values map[string]float64
}

func (m *metrics) add(key string, value float64) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.values == nil {
		m.values = make(map[string]float64)
	}
	m.values["gateway_"+key] += value
}
func (m *metrics) observe(key, labels string, start time.Time) {
	v := time.Since(start).Seconds()
	suffix := ""
	if labels != "" {
		suffix = "{" + labels + "}"
		labels += ","
	}
	m.add(key+"_count"+suffix, 1)
	m.add(key+"_sum"+suffix, v)
	for _, le := range []string{"0.005", "0.01", "0.025", "0.05", "0.1", "0.25", "0.5", "1", "2.5", "5", "10", "+Inf"} {
		limit, _ := strconv.ParseFloat(le, 64)
		var inc float64
		if v <= limit {
			inc = 1
		}
		m.add(key+"_bucket{"+labels+"le=\""+le+"\"}", inc)
	}
}
func (g *gateway) prometheus(w http.ResponseWriter, r *http.Request) {
	t, e := g.store.Totals(r.Context(), nil)
	if e != nil {
		fail(w, e)
		return
	}
	var b strings.Builder
	g.metrics.mu.Lock()
	for k, v := range g.metrics.values {
		fmt.Fprintf(&b, "%s %g\n", k, v)
	}
	g.metrics.mu.Unlock()
	fmt.Fprintf(&b, "gateway_ledger_micros{kind=\"settled\"} %d\ngateway_ledger_micros{kind=\"overage\"} %d\ngateway_ledger_micros{kind=\"outstanding\"} %d\ngateway_unknown_count %d\ngateway_unknown_oldest_seconds %g\n", t.Actual, t.Overage, t.Reserved, t.Unknown, t.Oldest)
	w.Header().Set("Content-Type", "text/plain; version=0.0.4")
	fmt.Fprint(w, b.String())
}

type recorder struct {
	http.ResponseWriter
	status int
}

func (w *recorder) WriteHeader(code int)        { w.status = code; w.ResponseWriter.WriteHeader(code) }
func (w *recorder) Unwrap() http.ResponseWriter { return w.ResponseWriter }
func (g *gateway) observe(mux *http.ServeMux) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		route := "other"
		switch {
		case r.URL.Path == "/v1/chat/completions":
			route = "chat_completions"
		case strings.HasPrefix(r.URL.Path, "/v1/traces/"):
			route = "trace_lookup"
		case r.URL.Path == "/v1/balance":
			route = "balance"
		}
		start := time.Now()
		rw := &recorder{w, 200}
		if g.spans != nil {
			r = r.WithContext(parentTrace(r))
		}
		mux.ServeHTTP(rw, r)
		g.metrics.add(fmt.Sprintf("http_requests_total{route=%q,status=\"%d\"}", route, rw.status), 1)
		g.metrics.observe("http_request_duration_seconds", fmt.Sprintf("route=%q", route), start)
		g.span(r.Context(), "gateway.http", start, object{"http.route": route, "http.response.status_code": rw.status})
	})
}

// Send OTLP/HTTP JSON via a bounded queue. Collection never blocks model calls.
type traceKey struct{}
type traceInfo struct{ trace, parent, id string }

var traceparent = regexp.MustCompile(`^00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})$`)

func randomHex(n int) string { b := make([]byte, n); rand.Read(b); return hex.EncodeToString(b) }
func parentTrace(r *http.Request) context.Context {
	t := traceInfo{trace: randomHex(16), id: randomHex(8)}
	if a := traceparent.FindStringSubmatch(r.Header.Get("traceparent")); a != nil {
		if a[3] == "00" {
			return r.Context()
		}
		t.trace, t.parent = a[1], a[2]
	}
	return context.WithValue(r.Context(), traceKey{}, t)
}
func (g *gateway) span(ctx context.Context, name string, start time.Time, attrs object) {
	t, ok := ctx.Value(traceKey{}).(traceInfo)
	if !ok {
		return
	}
	id, parent := t.id, t.parent
	if name != "gateway.http" {
		id, parent = randomHex(8), t.id
	}
	fields := []object{}
	for k, v := range attrs {
		fields = append(fields, object{"key": k, "value": object{"stringValue": fmt.Sprint(v)}})
	}
	data := object{"name": name, "kind": 1, "traceId": t.trace, "spanId": id, "parentSpanId": parent, "attributes": fields,
		"startTimeUnixNano": fmt.Sprint(start.UnixNano()), "endTimeUnixNano": fmt.Sprint(time.Now().UnixNano())}
	select {
	case g.spans <- data:
	default:
	}
}

var exportClient = &http.Client{
	CheckRedirect: func(*http.Request, []*http.Request) error {
		return http.ErrUseLastResponse
	},
}

func (g *gateway) export(ctx context.Context, endpoint string) {
	for {
		select {
		case <-ctx.Done():
			return
		case span := <-g.spans:
			resource := object{"attributes": []object{{"key": "service.name", "value": object{"stringValue": "model-patchbay-gateway"}}}}
			data, _ := json.Marshal(object{"resourceSpans": []object{{"resource": resource, "scopeSpans": []object{{"spans": []object{span}}}}}})
			timeout, cancel := context.WithTimeout(ctx, time.Second)
			req, e := http.NewRequestWithContext(timeout, "POST", endpoint, bytes.NewReader(data))
			if e == nil {
				req.Header.Set("Content-Type", "application/json")
				if resp, e := exportClient.Do(req); e == nil {
					resp.Body.Close()
				}
			}
			cancel()
		}
	}
}
