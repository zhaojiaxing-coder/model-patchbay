package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"modelpatchbay/gateway/internal/provider"
)

func TestTelemetryHistogramAtomicAndScrapable(t *testing.T) {
	g, _ := fixture(t)

	const writers = 8
	const iterations = 100
	start := make(chan struct{})
	stopScrape := make(chan struct{})
	var wg sync.WaitGroup
	wg.Add(writers)
	for i := range writers {
		go func(id int) {
			defer wg.Done()
			<-start
			labels := fmt.Sprintf("provider=%q,model=%q", "cheap", fmt.Sprintf("m%d", id%2))
			for j := range iterations {
				offset := time.Duration((j%15)+1) * time.Millisecond
				g.metrics.observe("first_token_latency_seconds", labels, time.Now().Add(-offset))
			}
		}(i)
	}

	scrapeDone := make(chan error, 1)
	go func() {
		<-start
		for {
			select {
			case <-stopScrape:
				scrapeDone <- nil
				return
			default:
			}
			w := httptest.NewRecorder()
			g.routes().ServeHTTP(w, httptest.NewRequest("GET", "/metrics", nil))
			if w.Code != 200 {
				scrapeDone <- fmt.Errorf("metrics status=%d", w.Code)
				return
			}
			text := w.Body.String()
			samples := parsePromSamples(text)
			if !strings.Contains(text, "# TYPE gateway_first_token_latency_seconds histogram") {
				if len(samples) > 0 && samples[`gateway_first_token_latency_seconds_count{provider="cheap",model="m0"}`] > 0 {
					scrapeDone <- fmt.Errorf("missing # TYPE histogram header:\n%s", text)
					return
				}
			}
			for _, model := range []string{"m0", "m1"} {
				lbl := fmt.Sprintf(`provider="cheap",model=%q`, model)
				cnt := samples["gateway_first_token_latency_seconds_count{"+lbl+"}"]
				inf := samples["gateway_first_token_latency_seconds_bucket{"+lbl+`,le="+Inf"}`]
				if cnt != inf {
					scrapeDone <- fmt.Errorf("torn histogram read for %s: count=%v inf=%v", model, cnt, inf)
					return
				}
				var prev float64
				for _, le := range []string{"0.005", "0.01", "0.025", "0.05", "0.1", "0.25", "0.5", "1", "2.5", "5", "10", "+Inf"} {
					b := samples["gateway_first_token_latency_seconds_bucket{"+lbl+`,le="`+le+`"}`]
					if b < prev {
						scrapeDone <- fmt.Errorf("non-monotonic bucket %s: %v < %v", le, b, prev)
						return
					}
					prev = b
				}
			}
		}
	}()

	close(start)
	wg.Wait()
	close(stopScrape)
	if err := <-scrapeDone; err != nil {
		t.Fatal(err)
	}

	w := httptest.NewRecorder()
	g.routes().ServeHTTP(w, httptest.NewRequest("GET", "/metrics", nil))
	samples := parsePromSamples(w.Body.String())
	total := samples[`gateway_first_token_latency_seconds_count{provider="cheap",model="m0"}`] +
		samples[`gateway_first_token_latency_seconds_count{provider="cheap",model="m1"}`]
	if total != writers*iterations {
		t.Fatalf("total count = %v, want %d", total, writers*iterations)
	}
}

func TestTelemetryLowCardinalityAndNoSecretLeak(t *testing.T) {
	var mu sync.Mutex
	var capturedPayloads []string

	collector := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var body json.RawMessage
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			w.WriteHeader(400)
			return
		}
		mu.Lock()
		capturedPayloads = append(capturedPayloads, string(body))
		mu.Unlock()
		w.WriteHeader(200)
	}))
	defer collector.Close()

	g, scope := fixture(t)
	g.spans = make(chan object, 32)
	ctx := t.Context()
	exportCtx, cancelExport := context.WithCancel(ctx)
	defer cancelExport()
	go g.export(exportCtx, collector.URL)

	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprint(w, `{"model":"cheap-m","choices":[{"message":{"content":"ok"}}],"usage":{"prompt_tokens":8,"completion_tokens":4}}`)
	}))
	defer up.Close()
	g.models["cheap"] = provider.Model{Name: "cheap-m", URL: up.URL, Key: "sk-top-secret-provider-key"}

	const secretPrompt = "SECRET_PROMPT_CONTENT_XYZ"
	secretSession := scope
	const secretIdem = "idem_secret_456789"
	body := fmt.Sprintf(`{"messages":[{"role":"user","content":%q}],"metadata":{"scope":%q,"session_id":%q,"idempotency_key":%q}}`,
		secretPrompt, scope, secretSession, secretIdem)

	w := httptest.NewRecorder()
	req := httptest.NewRequest("POST", "/v1/chat/completions", strings.NewReader(body))
	req.Header.Set("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
	g.routes().ServeHTTP(w, req)
	if w.Code != 200 {
		t.Fatalf("status=%d body=%s", w.Code, w.Body.String())
	}

	// Guardrail rejection should also never leak card digits or secrets.
	cardBody := fmt.Sprintf(`{"messages":[{"role":"user","content":"4111-1111-1111-1111"}],"metadata":{"scope":%q,"session_id":%q}}`, scope, secretSession)
	gw := httptest.NewRecorder()
	g.routes().ServeHTTP(gw, httptest.NewRequest("POST", "/v1/chat/completions", strings.NewReader(cardBody)))
	if gw.Code != 422 {
		t.Fatalf("expected 422, got %d", gw.Code)
	}

	// Wait for OTLP spans to arrive.
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		mu.Lock()
		n := len(capturedPayloads)
		mu.Unlock()
		if n >= 3 {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}

	mw := httptest.NewRecorder()
	g.routes().ServeHTTP(mw, httptest.NewRequest("GET", "/metrics", nil))
	metricsText := mw.Body.String()
	for _, forbidden := range []string{secretPrompt, secretSession, secretIdem, scope, "sk-top-secret-provider-key", "4111", "request_id=", "session_id=", "scope="} {
		if strings.Contains(metricsText, forbidden) {
			t.Fatalf("metrics leaked high-cardinality or sensitive value %q:\n%s", forbidden, metricsText)
		}
	}

	mu.Lock()
	allSpans := strings.Join(capturedPayloads, "\n")
	mu.Unlock()
	if !strings.Contains(allSpans, "4bf92f3577b34da6a3ce929d0e0e4736") {
		t.Fatalf("expected propagated traceId in OTLP spans, got:\n%s", allSpans)
	}
	for _, forbidden := range []string{secretPrompt, secretSession, secretIdem, scope, "sk-top-secret-provider-key", "4111"} {
		if strings.Contains(allSpans, forbidden) {
			t.Fatalf("OTLP spans leaked sensitive value %q:\n%s", forbidden, allSpans)
		}
	}
}

func TestTelemetryOTLPQueueDropAndExportResults(t *testing.T) {
	t.Run("bounded queue drop never blocks and increments drop metric", func(t *testing.T) {
		g, _ := fixture(t)
		g.spans = make(chan object, 2)

		req := httptest.NewRequest("GET", "/health", nil)
		ctx := parentTrace(req)
		for range 5 {
			g.span(ctx, "gateway.http", time.Now(), object{"http.route": "other"})
		}

		mw := httptest.NewRecorder()
		g.routes().ServeHTTP(mw, httptest.NewRequest("GET", "/metrics", nil))
		samples := parsePromSamples(mw.Body.String())
		if samples[`gateway_otlp_spans_total{result="enqueued"}`] != 2 {
			t.Fatalf("expected enqueued=2, got %v", samples[`gateway_otlp_spans_total{result="enqueued"}`])
		}
		if samples[`gateway_otlp_spans_total{result="dropped"}`] != 3 {
			t.Fatalf("expected dropped=3, got %v", samples[`gateway_otlp_spans_total{result="dropped"}`])
		}
	})

	t.Run("export http_error and request_error are counted", func(t *testing.T) {
		g, _ := fixture(t)
		g.spans = make(chan object, 8)
		failSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.WriteHeader(500)
		}))
		failURL := failSrv.URL

		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		go g.export(ctx, failURL)

		tctx := parentTrace(httptest.NewRequest("GET", "/health", nil))
		g.span(tctx, "gateway.http", time.Now(), object{"http.route": "other"})

		deadline := time.Now().Add(2 * time.Second)
		for time.Now().Before(deadline) {
			mw := httptest.NewRecorder()
			g.routes().ServeHTTP(mw, httptest.NewRequest("GET", "/metrics", nil))
			samples := parsePromSamples(mw.Body.String())
			if samples[`gateway_otlp_exports_total{result="http_error"}`] >= 1 {
				break
			}
			time.Sleep(10 * time.Millisecond)
		}
		failSrv.Close()

		// Now collector is closed -> next export triggers request_error.
		g.span(tctx, "gateway.http", time.Now(), object{"http.route": "other"})
		deadline = time.Now().Add(2 * time.Second)
		for time.Now().Before(deadline) {
			mw := httptest.NewRecorder()
			g.routes().ServeHTTP(mw, httptest.NewRequest("GET", "/metrics", nil))
			samples := parsePromSamples(mw.Body.String())
			if samples[`gateway_otlp_exports_total{result="request_error"}`] >= 1 {
				break
			}
			time.Sleep(10 * time.Millisecond)
		}

		mw := httptest.NewRecorder()
		g.routes().ServeHTTP(mw, httptest.NewRequest("GET", "/metrics", nil))
		samples := parsePromSamples(mw.Body.String())
		if samples[`gateway_otlp_exports_total{result="http_error"}`] < 1 {
			t.Fatalf("expected http_error >= 1, got %v", samples)
		}
		if samples[`gateway_otlp_exports_total{result="request_error"}`] < 1 {
			t.Fatalf("expected request_error >= 1, got %v", samples)
		}
	})

	t.Run("unsampled traceparent 00 skips span emission", func(t *testing.T) {
		g, _ := fixture(t)
		g.spans = make(chan object, 4)
		req := httptest.NewRequest("GET", "/health", nil)
		req.Header.Set("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-00")
		g.routes().ServeHTTP(httptest.NewRecorder(), req)
		if len(g.spans) != 0 {
			t.Fatalf("expected 0 spans when sampled=00, got %d", len(g.spans))
		}
	})
}

func parsePromSamples(text string) map[string]float64 {
	samples := make(map[string]float64)
	for line := range strings.SplitSeq(text, "\n") {
		line = strings.TrimSpace(line)
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		fields := strings.Fields(line)
		if len(fields) != 2 {
			continue
		}
		val, err := strconv.ParseFloat(fields[1], 64)
		if err != nil {
			continue
		}
		samples[fields[0]] = val
	}
	return samples
}
