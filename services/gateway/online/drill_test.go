package main

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"modelpatchbay/gateway/internal/provider"
)

type otlpSpan struct {
	Name         string `json:"name"`
	TraceID      string `json:"traceId"`
	SpanID       string `json:"spanId"`
	ParentSpanID string `json:"parentSpanId"`
	Attributes   []struct {
		Key   string `json:"key"`
		Value struct {
			StringValue string `json:"stringValue"`
		} `json:"value"`
	} `json:"attributes"`
}

func otlpAttr(s otlpSpan, key string) string {
	for _, a := range s.Attributes {
		if a.Key == key {
			return a.Value.StringValue
		}
	}
	return ""
}

// TestDrillFaultScenarios runs an end-to-end repeatable HTTP drill exercising:
// 1. Live in-flight stream & HTTP gauges
// 2. Pre-content failure with single fallback to strong
// 3. Post-content mid-stream failure without splice + UNKNOWN reservation
// 4. Client cancellation stopping upstream + UNKNOWN reservation
// 5. Guardrail 422, idempotent non-stream replay, and budget 402
// 6. /metrics histograms & counters, /v1/traces/{id}, /v1/balance, and local OTLP collector spans.
func TestDrillFaultScenarios(t *testing.T) {
	g, scope := fixture(t)
	g.spans = make(chan object, 128)

	var otlpMu sync.Mutex
	var capturedSpans []otlpSpan
	collector := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var payload struct {
			ResourceSpans []struct {
				ScopeSpans []struct {
					Spans []otlpSpan `json:"spans"`
				} `json:"scopeSpans"`
			} `json:"resourceSpans"`
		}
		if err := json.NewDecoder(r.Body).Decode(&payload); err != nil {
			w.WriteHeader(400)
			return
		}
		otlpMu.Lock()
		for _, rs := range payload.ResourceSpans {
			for _, ss := range rs.ScopeSpans {
				capturedSpans = append(capturedSpans, ss.Spans...)
			}
		}
		otlpMu.Unlock()
		w.WriteHeader(200)
	}))
	defer collector.Close()

	exportCtx, cancelExport := context.WithCancel(context.Background())
	defer cancelExport()
	go g.export(exportCtx, collector.URL)

	type upstreamBehavior int
	const (
		modeNormalSlow upstreamBehavior = iota
		modePreContentFail
		modeMidStreamFail
		modeHangAfterFirst
		modeNonStreamOK
	)
	var cheapMode atomic.Int32
	var cheapCalls, strongCalls atomic.Int32
	pauseStarted := make(chan struct{}, 1)
	releasePause := make(chan struct{})
	hangStopped := make(chan struct{}, 1)

	cheapUp := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		cheapCalls.Add(1)
		io.Copy(io.Discard, r.Body)
		switch upstreamBehavior(cheapMode.Load()) {
		case modeNormalSlow:
			w.Header().Set("Content-Type", "text/event-stream")
			fmt.Fprintln(w, `data: {"choices":[{"delta":{"content":"hello "}}]}`)
			w.(http.Flusher).Flush()
			select {
			case pauseStarted <- struct{}{}:
			default:
			}
			select {
			case <-releasePause:
			case <-r.Context().Done():
				return
			}
			fmt.Fprintln(w, `data: {"choices":[{"delta":{"content":"world"},"finish_reason":"stop"}]}`)
			fmt.Fprintln(w, `data: {"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5}}`)
			fmt.Fprintln(w, `data: [DONE]`)
		case modePreContentFail:
			w.Header().Set("Content-Type", "text/event-stream")
			fmt.Fprintln(w, `data: {"choices":[{"delta":{"tool_calls":[{"function":{"name":"lookup"}}]}}]}`)
			fmt.Fprintln(w, `data: {corrupted`)
		case modeMidStreamFail:
			w.Header().Set("Content-Type", "text/event-stream")
			fmt.Fprintln(w, `data: {"choices":[{"delta":{"content":"partial-"}}]}`)
			w.(http.Flusher).Flush()
			fmt.Fprintln(w, `data: {corrupted`)
		case modeHangAfterFirst:
			w.Header().Set("Content-Type", "text/event-stream")
			fmt.Fprintln(w, `data: {"choices":[{"delta":{"content":"hang-first"}}]}`)
			w.(http.Flusher).Flush()
			<-r.Context().Done()
			select {
			case hangStopped <- struct{}{}:
			default:
			}
		case modeNonStreamOK:
			fmt.Fprint(w, `{"model":"cheap-drill","choices":[{"message":{"content":"cached-reply"}}],"usage":{"prompt_tokens":8,"completion_tokens":4}}`)
		}
	}))
	defer cheapUp.Close()

	strongUp := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		strongCalls.Add(1)
		io.Copy(io.Discard, r.Body)
		w.Header().Set("Content-Type", "text/event-stream")
		fmt.Fprintln(w, `data: {"choices":[{"delta":{"content":"strong-recovered"},"finish_reason":"stop"}]}`)
		fmt.Fprintln(w, `data: {"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5}}`)
		fmt.Fprintln(w, `data: [DONE]`)
	}))
	defer strongUp.Close()

	g.models["cheap"] = provider.Model{Name: "cheap-drill", URL: cheapUp.URL, Key: "drill-key"}
	g.models["strong"] = provider.Model{Name: "strong-drill", URL: strongUp.URL, Key: "drill-key"}

	srv := httptest.NewServer(g.routes())
	defer srv.Close()

	scrape := func() map[string]float64 {
		t.Helper()
		resp, err := http.Get(srv.URL + "/metrics")
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		raw, err := io.ReadAll(resp.Body)
		if err != nil {
			t.Fatal(err)
		}
		if resp.StatusCode != 200 {
			t.Fatalf("/metrics status=%d body=%s", resp.StatusCode, raw)
		}
		return parsePromSamples(string(raw))
	}

	getJSON := func(path string) (int, map[string]any) {
		t.Helper()
		resp, err := http.Get(srv.URL + path)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		var out map[string]any
		if err := json.NewDecoder(resp.Body).Decode(&out); err != nil {
			t.Fatal(err)
		}
		return resp.StatusCode, out
	}

	// 1. Live in-flight stream + normal completion.
	cheapMode.Store(int32(modeNormalSlow))
	const trace1 = "11111111111111111111111111111111"
	stream1Done := make(chan string, 1)
	go func() {
		req, _ := http.NewRequest("POST", srv.URL+"/v1/chat/completions", strings.NewReader(streamReqBody(scope)))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("traceparent", "00-"+trace1+"-2222222222222222-01")
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Error(err)
			stream1Done <- ""
			return
		}
		defer resp.Body.Close()
		b, _ := io.ReadAll(resp.Body)
		stream1Done <- string(b)
	}()

	select {
	case <-pauseStarted:
	case <-time.After(3 * time.Second):
		t.Fatal("stream 1 did not reach upstream pause")
	}
	// While stream 1 is active, in-flight gauges must reflect active stream & HTTP request.
	inFlight := scrape()
	if inFlight["gateway_streams_in_flight"] < 1 || inFlight[`gateway_http_requests_in_flight{route="chat_completions"}`] < 1 {
		close(releasePause)
		t.Fatalf("expected active in-flight gauges >= 1, got streams=%v http=%v",
			inFlight["gateway_streams_in_flight"], inFlight[`gateway_http_requests_in_flight{route="chat_completions"}`])
	}
	close(releasePause)

	body1 := <-stream1Done
	if !strings.Contains(body1, `"incomplete":false`) || !strings.Contains(body1, `"provider":"cheap"`) {
		t.Fatalf("stream 1 unexpected body: %s", body1)
	}
	req1ID := extractDoneRequestID(t, body1)
	code, tr1 := getJSON("/v1/traces/" + req1ID)
	if code != 200 || tr1["status"] != "ok" {
		t.Fatalf("trace1 code=%d body=%v", code, tr1)
	}

	// 2. Pre-content failure -> single fallback to strong.
	cheapMode.Store(int32(modePreContentFail))
	resp2, err := http.Post(srv.URL+"/v1/chat/completions", "application/json", strings.NewReader(streamReqBody(scope)))
	if err != nil {
		t.Fatal(err)
	}
	raw2, _ := io.ReadAll(resp2.Body)
	resp2.Body.Close()
	body2 := string(raw2)
	if strongCalls.Load() != 1 || strings.Contains(body2, "event: error") || !strings.Contains(body2, `"fallback_used":true`) || !strings.Contains(body2, `"incomplete":false`) {
		t.Fatalf("fallback drill failed strongCalls=%d body=%s", strongCalls.Load(), body2)
	}
	req2ID := extractDoneRequestID(t, body2)
	code, tr2 := getJSON("/v1/traces/" + req2ID)
	if code != 200 || tr2["status"] != "ok" {
		t.Fatalf("trace2 code=%d body=%v", code, tr2)
	}
	attempts2, _ := tr2["attempts"].([]any)
	if len(attempts2) != 2 {
		t.Fatalf("expected 2 attempts in trace2, got %v", tr2)
	}

	// 3. Mid-stream failure after visible delta -> no fallback splice, UNKNOWN preserved.
	cheapMode.Store(int32(modeMidStreamFail))
	resp3, err := http.Post(srv.URL+"/v1/chat/completions", "application/json", strings.NewReader(streamReqBody(scope)))
	if err != nil {
		t.Fatal(err)
	}
	raw3, _ := io.ReadAll(resp3.Body)
	resp3.Body.Close()
	body3 := string(raw3)
	if strongCalls.Load() != 1 || !strings.Contains(body3, "event: error") || !strings.Contains(body3, `"incomplete":true`) || !strings.Contains(body3, `"fallback_used":false`) {
		t.Fatalf("mid-stream drill failed strongCalls=%d body=%s", strongCalls.Load(), body3)
	}
	req3ID := extractDoneRequestID(t, body3)
	code, tr3 := getJSON("/v1/traces/" + req3ID)
	if code != 200 || tr3["status"] != "provider_error" {
		t.Fatalf("trace3 code=%d body=%v", code, tr3)
	}

	// 4. Client cancellation stops upstream and preserves UNKNOWN reservation.
	cheapMode.Store(int32(modeHangAfterFirst))
	cancelCtx, cancelCall := context.WithCancel(context.Background())
	req4, _ := http.NewRequestWithContext(cancelCtx, "POST", srv.URL+"/v1/chat/completions", strings.NewReader(streamReqBody(scope)))
	req4.Header.Set("Content-Type", "application/json")
	resp4, err := http.DefaultClient.Do(req4)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := bufio.NewReader(resp4.Body).ReadString('\n'); err != nil {
		t.Fatal(err)
	}
	cancelCall()
	resp4.Body.Close()
	select {
	case <-hangStopped:
	case <-time.After(3 * time.Second):
		t.Fatal("cancelled upstream did not stop")
	}

	// 5. Guardrail 422 and idempotent non-stream replay.
	guardResp, err := http.Post(srv.URL+"/v1/chat/completions", "application/json",
		strings.NewReader(fmt.Sprintf(`{"messages":[{"role":"user","content":"4111-1111-1111-1111"}],"metadata":{"scope":%q,"session_id":%q}}`, scope, scope)))
	if err != nil {
		t.Fatal(err)
	}
	guardResp.Body.Close()
	if guardResp.StatusCode != 422 || guardResp.Header.Get("X-Request-ID") == "" {
		t.Fatalf("guardrail drill failed: status=%d x-request-id=%q", guardResp.StatusCode, guardResp.Header.Get("X-Request-ID"))
	}

	cheapMode.Store(int32(modeNonStreamOK))
	callsBeforeReplay := cheapCalls.Load()
	replayPayload := fmt.Sprintf(`{"messages":[{"role":"user","content":"refund policy"}],"metadata":{"scope":%q,"session_id":%q,"idempotency_key":"drill-replay"}}`, scope, scope)
	var firstReplayID string
	for i := range 2 {
		r, err := http.Post(srv.URL+"/v1/chat/completions", "application/json", strings.NewReader(replayPayload))
		if err != nil {
			t.Fatal(err)
		}
		var out struct{ ID string }
		err = json.NewDecoder(r.Body).Decode(&out)
		r.Body.Close()
		if err != nil || r.StatusCode != 200 || out.ID == "" {
			t.Fatalf("replay iteration %d failed: status=%d err=%v", i, r.StatusCode, err)
		}
		if i == 0 {
			firstReplayID = out.ID
		} else if out.ID != firstReplayID {
			t.Fatalf("replay returned different ID %q vs %q", out.ID, firstReplayID)
		}
	}
	if cheapCalls.Load() != callsBeforeReplay+1 {
		t.Fatalf("replay called upstream %d times, want 1", cheapCalls.Load()-callsBeforeReplay)
	}

	// Budget exhaustion 402 on the same scope (ticket_extract routes strong; cost > 10000 micros).
	callsBefore402 := cheapCalls.Load() + strongCalls.Load()
	overBudgetPayload := fmt.Sprintf(`{"messages":[{"role":"user","content":%q}],"metadata":{"scope":%q,"session_id":%q,"task":"ticket_extract","max_output_tokens":4096}}`,
		strings.Repeat("a", 5000), scope, scope)
	r402, err := http.Post(srv.URL+"/v1/chat/completions", "application/json", strings.NewReader(overBudgetPayload))
	if err != nil {
		t.Fatal(err)
	}
	r402.Body.Close()
	if r402.StatusCode != 402 {
		t.Fatalf("expected 402 for over-budget request, got %d", r402.StatusCode)
	}
	if cheapCalls.Load()+strongCalls.Load() != callsBefore402 {
		t.Fatalf("402 over-budget request must not call upstream")
	}

	// Verify budget invariants via /v1/balance.
	code, bal := getJSON("/v1/balance?scope=" + scope)
	if code != 200 || bal["spent"] == nil || bal["reserved"] == nil || bal["available"] == nil {
		t.Fatalf("balance check failed: code=%d body=%v", code, bal)
	}

	// Wait briefly for OTLP spans and stream defers to flush.
	var samples map[string]float64
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		samples = scrape()
		otlpMu.Lock()
		nSpans := len(capturedSpans)
		otlpMu.Unlock()
		if samples["gateway_streams_in_flight"] == 0 &&
			samples[`gateway_http_requests_in_flight{route="chat_completions"}`] == 0 &&
			samples[`gateway_stream_end_total{state="cancel"}`] >= 1 &&
			nSpans >= 8 {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}

	samples = scrape()
	if samples["gateway_streams_in_flight"] != 0 || samples[`gateway_http_requests_in_flight{route="chat_completions"}`] != 0 {
		t.Fatalf("in-flight gauges did not drain to 0: %v", samples)
	}
	if samples[`gateway_fallbacks_total{from="cheap",to="strong",reason="provider_error",result="ok"}`] < 1 {
		t.Fatalf("expected fallback counter >= 1, got %v", samples)
	}
	if samples[`gateway_stream_end_total{state="visible"}`] < 3 || samples[`gateway_stream_end_total{state="cancel"}`] < 1 {
		t.Fatalf("unexpected stream_end_total counters: visible=%v cancel=%v",
			samples[`gateway_stream_end_total{state="visible"}`], samples[`gateway_stream_end_total{state="cancel"}`])
	}
	if samples["gateway_unknown_count"] < 2 || samples[`gateway_ledger_micros{kind="outstanding"}`] <= 0 {
		t.Fatalf("expected unknown attempts and outstanding micros > 0: unknown=%v outstanding=%v",
			samples["gateway_unknown_count"], samples[`gateway_ledger_micros{kind="outstanding"}`])
	}
	if samples[`gateway_otlp_exports_total{result="ok"}`] < 1 || samples[`gateway_otlp_spans_total{result="dropped"}`] != 0 {
		t.Fatalf("unexpected OTLP metrics: exports_ok=%v dropped=%v",
			samples[`gateway_otlp_exports_total{result="ok"}`], samples[`gateway_otlp_spans_total{result="dropped"}`])
	}
	if samples[`gateway_provider_call_duration_seconds_count{provider="cheap",model="cheap-drill",stream="true"}`] < 3 {
		t.Fatalf("expected provider_call_duration_seconds_count >= 3, got %v", samples)
	}
	if samples[`gateway_stream_duration_seconds_count{state="visible"}`] < 3 {
		t.Fatalf("expected stream_duration_seconds_count{state=\"visible\"} >= 3, got %v", samples)
	}
	if samples[`gateway_chat_outcomes_total{stream="false",status="insufficient_budget"}`] < 1 {
		t.Fatalf("expected insufficient_budget outcome >= 1, got %v", samples)
	}
	if samples[`gateway_http_request_duration_seconds_bucket{route="chat_completions",le="+Inf"}`] != samples[`gateway_http_request_duration_seconds_count{route="chat_completions"}`] {
		t.Fatalf("http_request_duration_seconds histogram +Inf != count")
	}
	if samples[`gateway_stream_duration_seconds_bucket{state="visible",le="+Inf"}`] != samples[`gateway_stream_duration_seconds_count{state="visible"}`] {
		t.Fatalf("stream_duration_seconds histogram +Inf != count")
	}

	// Verify OTLP spans captured locally: parent-child link and propagated trace1.
	otlpMu.Lock()
	spansCopy := append([]otlpSpan(nil), capturedSpans...)
	otlpMu.Unlock()

	var httpSpanID string
	var linkedProvider bool
	for _, sp := range spansCopy {
		if sp.TraceID == trace1 && sp.Name == "gateway.http" {
			httpSpanID = sp.SpanID
		}
	}
	for _, sp := range spansCopy {
		if sp.TraceID == trace1 && sp.Name == "gateway.provider.stream" && sp.ParentSpanID == httpSpanID && otlpAttr(sp, "gateway.request_id") == req1ID {
			linkedProvider = true
		}
	}
	if httpSpanID == "" || !linkedProvider {
		t.Fatalf("OTLP spans missing linked HTTP->provider hierarchy for trace1=%s httpSpanID=%s spans=%+v", trace1, httpSpanID, spansCopy)
	}
}

func extractDoneRequestID(t *testing.T, sseBody string) string {
	t.Helper()
	_, rest, ok := strings.Cut(sseBody, "event: done\ndata: ")
	if !ok {
		t.Fatalf("missing event: done in %s", sseBody)
	}
	line, _, _ := strings.Cut(rest, "\n")
	var v struct {
		RequestID string `json:"request_id"`
	}
	if err := json.Unmarshal([]byte(line), &v); err != nil || v.RequestID == "" {
		t.Fatalf("invalid done payload %q: err=%v", line, err)
	}
	return v.RequestID
}
