package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"regexp"
	"sort"
	"strings"
	"sync"
	"time"
)

var (
	histogramBuckets      = [...]float64{0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10}
	histogramBucketLabels = [...]string{"0.005", "0.01", "0.025", "0.05", "0.1", "0.25", "0.5", "1", "2.5", "5", "10"}
)

type histogramData struct {
	buckets [len(histogramBuckets)]float64
	sum     float64
	count   float64
}

// Metric keys use fixed routes, provider configuration and finite result enums.
// Histogram observations and Prometheus scrapes acquire mu once for atomic consistency.
type metrics struct {
	mu         sync.Mutex
	counters   map[string]map[string]float64
	gauges     map[string]map[string]float64
	histograms map[string]map[string]*histogramData
}

func (m *metrics) addCounter(name, labels string, value float64) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.counters == nil {
		m.counters = make(map[string]map[string]float64)
	}
	series := m.counters["gateway_"+name]
	if series == nil {
		series = make(map[string]float64)
		m.counters["gateway_"+name] = series
	}
	series[labels] += value
}

func (m *metrics) addGauge(name, labels string, delta float64) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.gauges == nil {
		m.gauges = make(map[string]map[string]float64)
	}
	series := m.gauges["gateway_"+name]
	if series == nil {
		series = make(map[string]float64)
		m.gauges["gateway_"+name] = series
	}
	series[labels] += delta
}

func (m *metrics) observe(key, labels string, start time.Time) {
	v := time.Since(start).Seconds()
	if v < 0 {
		v = 0
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.histograms == nil {
		m.histograms = make(map[string]map[string]*histogramData)
	}
	series := m.histograms["gateway_"+key]
	if series == nil {
		series = make(map[string]*histogramData)
		m.histograms["gateway_"+key] = series
	}
	h := series[labels]
	if h == nil {
		h = &histogramData{}
		series[labels] = h
	}
	h.count++
	h.sum += v
	for i, limit := range histogramBuckets {
		if v <= limit {
			h.buckets[i]++
		}
	}
}

func sortedKeys[V any](m map[string]V) []string {
	keys := make([]string, 0, len(m))
	for k := range m {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	return keys
}

func formatMetricLine(b *strings.Builder, name, labels string, val float64) {
	if labels == "" {
		fmt.Fprintf(b, "%s %g\n", name, val)
		return
	}
	fmt.Fprintf(b, "%s{%s} %g\n", name, labels, val)
}

var metricHelp = map[string]string{
	"gateway_http_requests_total":            "Completed gateway HTTP requests.",
	"gateway_http_requests_in_flight":        "Gateway HTTP requests currently executing.",
	"gateway_http_request_duration_seconds":  "Elapsed time serving gateway HTTP requests.",
	"gateway_chat_outcomes_total":            "Chat requests by terminal outcome, including pre-stream failures.",
	"gateway_streams_in_flight":              "Open streaming requests across all provider attempts.",
	"gateway_stream_end_total":               "Terminated streams by downstream visibility or cancellation.",
	"gateway_stream_duration_seconds":        "Time from first streaming attempt until handler completion.",
	"gateway_fallbacks_total":                "Fallback attempts by cause and outcome.",
	"gateway_provider_calls_total":           "Upstream model calls by result.",
	"gateway_provider_call_duration_seconds": "Upstream call duration including synchronous downstream writes.",
	"gateway_first_token_latency_seconds":    "Time from request start to first visible text or tool argument.",
	"gateway_upstream_first_seconds":         "Time from outbound call to first visible text or tool argument.",
	"gateway_pool_wait_seconds":              "Time waiting for a ledger connection.",
	"gateway_budget_lock_seconds":            "Time waiting for a budget row lock.",
	"gateway_otlp_spans_total":               "Spans enqueued or dropped by the trace exporter.",
	"gateway_otlp_exports_total":             "OTLP export attempts by result.",
}

func metricHeader(b *strings.Builder, name, kind string) {
	fmt.Fprintf(b, "# HELP %s %s\n# TYPE %s %s\n", name, metricHelp[name], name, kind)
}

func (m *metrics) writePrometheus(b *strings.Builder) {
	m.mu.Lock()
	defer m.mu.Unlock()

	for _, name := range sortedKeys(m.counters) {
		metricHeader(b, name, "counter")
		series := m.counters[name]
		for _, labels := range sortedKeys(series) {
			formatMetricLine(b, name, labels, series[labels])
		}
	}
	for _, name := range sortedKeys(m.gauges) {
		metricHeader(b, name, "gauge")
		series := m.gauges[name]
		for _, labels := range sortedKeys(series) {
			formatMetricLine(b, name, labels, series[labels])
		}
	}
	for _, name := range sortedKeys(m.histograms) {
		metricHeader(b, name, "histogram")
		series := m.histograms[name]
		for _, labels := range sortedKeys(series) {
			h := series[labels]
			prefix := ""
			if labels != "" {
				prefix = labels + ","
			}
			for i, le := range histogramBucketLabels {
				fmt.Fprintf(b, "%s_bucket{%sle=%q} %g\n", name, prefix, le, h.buckets[i])
			}
			fmt.Fprintf(b, "%s_bucket{%sle=\"+Inf\"} %g\n", name, prefix, h.count)
			formatMetricLine(b, name+"_sum", labels, h.sum)
			formatMetricLine(b, name+"_count", labels, h.count)
		}
	}
}

func (g *gateway) prometheus(w http.ResponseWriter, r *http.Request) {
	t, e := g.store.Totals(r.Context(), nil)
	if e != nil {
		fail(w, e)
		return
	}
	var b strings.Builder
	g.metrics.writePrometheus(&b)
	fmt.Fprintf(&b, `# HELP gateway_ledger_micros Ledger totals in integer currency micros.
# TYPE gateway_ledger_micros gauge
gateway_ledger_micros{kind="settled"} %d
gateway_ledger_micros{kind="overage"} %d
gateway_ledger_micros{kind="outstanding"} %d
# HELP gateway_unknown_count Unresolved attempts with unknown usage.
# TYPE gateway_unknown_count gauge
gateway_unknown_count %d
# HELP gateway_unknown_oldest_seconds Age of the oldest unresolved attempt.
# TYPE gateway_unknown_oldest_seconds gauge
gateway_unknown_oldest_seconds %g
`, t.Actual, t.Overage, t.Reserved, t.Unknown, t.Oldest)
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
		routeLabel := fmt.Sprintf("route=%q", route)
		g.metrics.addGauge("http_requests_in_flight", routeLabel, 1)
		defer g.metrics.addGauge("http_requests_in_flight", routeLabel, -1)

		start := time.Now()
		rw := &recorder{w, 200}
		if g.spans != nil {
			r = r.WithContext(parentTrace(r))
		}
		mux.ServeHTTP(rw, r)
		g.metrics.addCounter("http_requests_total", fmt.Sprintf("route=%q,status=\"%d\"", route, rw.status), 1)
		g.metrics.observe("http_request_duration_seconds", routeLabel, start)
		g.span(r.Context(), "gateway.http", start, object{"http.route": route, "http.response.status_code": rw.status})
	})
}

// Send OTLP/HTTP JSON via a bounded queue. Collection never blocks model calls.
type traceKey struct{}
type traceInfo struct{ trace, parent, id string }

var traceparent = regexp.MustCompile(`^00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})$`)

func isAllZeroHex(s string) bool {
	for i := range len(s) {
		if s[i] != '0' {
			return false
		}
	}
	return true
}

func randomHex(n int) string { b := make([]byte, n); rand.Read(b); return hex.EncodeToString(b) }
func parentTrace(r *http.Request) context.Context {
	t := traceInfo{trace: randomHex(16), id: randomHex(8)}
	if a := traceparent.FindStringSubmatch(r.Header.Get("traceparent")); a != nil {
		if a[3] == "00" {
			return r.Context()
		}
		if !isAllZeroHex(a[1]) && !isAllZeroHex(a[2]) {
			t.trace, t.parent = a[1], a[2]
		}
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
	fields := make([]object, 0, len(attrs))
	for _, k := range sortedKeys(attrs) {
		fields = append(fields, object{"key": k, "value": object{"stringValue": fmt.Sprint(attrs[k])}})
	}
	data := object{"name": name, "kind": 1, "traceId": t.trace, "spanId": id, "parentSpanId": parent, "attributes": fields,
		"startTimeUnixNano": fmt.Sprint(start.UnixNano()), "endTimeUnixNano": fmt.Sprint(time.Now().UnixNano())}
	select {
	case g.spans <- data:
		g.metrics.addCounter("otlp_spans_total", `result="enqueued"`, 1)
	default:
		g.metrics.addCounter("otlp_spans_total", `result="dropped"`, 1)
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
			data, err := json.Marshal(object{"resourceSpans": []object{{"resource": resource, "scopeSpans": []object{{"spans": []object{span}}}}}})
			if err != nil {
				g.metrics.addCounter("otlp_exports_total", `result="request_error"`, 1)
				continue
			}
			timeout, cancel := context.WithTimeout(ctx, time.Second)
			req, e := http.NewRequestWithContext(timeout, "POST", endpoint, bytes.NewReader(data))
			if e != nil {
				cancel()
				g.metrics.addCounter("otlp_exports_total", `result="request_error"`, 1)
				continue
			}
			req.Header.Set("Content-Type", "application/json")
			resp, e := exportClient.Do(req)
			if e != nil {
				cancel()
				g.metrics.addCounter("otlp_exports_total", `result="request_error"`, 1)
				continue
			}
			_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
			resp.Body.Close()
			cancel()
			if resp.StatusCode >= 200 && resp.StatusCode < 300 {
				g.metrics.addCounter("otlp_exports_total", `result="ok"`, 1)
			} else {
				g.metrics.addCounter("otlp_exports_total", `result="http_error"`, 1)
			}
		}
	}
}
