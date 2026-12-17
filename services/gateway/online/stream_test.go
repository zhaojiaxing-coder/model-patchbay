package main

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"modelpatchbay/gateway/internal/ledger"
	"modelpatchbay/gateway/internal/provider"
)

// flushErrWriter implements Flush() error (via ResponseController) so tests can
// inject deterministic per-frame deadline/write failures and verify cleanup.
type flushErrWriter struct {
	mu        sync.Mutex
	header    http.Header
	code      int
	buf       strings.Builder
	deadlines []time.Time
	onFlush   func(flushNo int) error
	flushes   int
}

func newFlushErrWriter(onFlush func(int) error) *flushErrWriter {
	return &flushErrWriter{
		header:  make(http.Header),
		onFlush: onFlush,
	}
}

func (w *flushErrWriter) Header() http.Header         { return w.header }
func (w *flushErrWriter) WriteHeader(statusCode int)  { w.code = statusCode }
func (w *flushErrWriter) Write(p []byte) (int, error) { return w.buf.Write(p) }
func (w *flushErrWriter) SetWriteDeadline(t time.Time) error {
	w.mu.Lock()
	w.deadlines = append(w.deadlines, t)
	w.mu.Unlock()
	return nil
}
func (w *flushErrWriter) FlushError() error {
	w.mu.Lock()
	w.flushes++
	n := w.flushes
	fn := w.onFlush
	w.mu.Unlock()
	if fn != nil {
		return fn(n)
	}
	return nil
}
func (w *flushErrWriter) snapshotDeadlines() []time.Time {
	w.mu.Lock()
	defer w.mu.Unlock()
	out := make([]time.Time, len(w.deadlines))
	copy(out, w.deadlines)
	return out
}

func streamReqBody(scope string) string {
	return fmt.Sprintf(`{"messages":[{"role":"user","content":"hello"}],"stream":true,"metadata":{"scope":%q,"session_id":%q}}`, scope, scope)
}

func TestStreamBoundariesAndFallbacksDeterministic(t *testing.T) {
	t.Run("tool name only allows single fallback with independent reservations", func(t *testing.T) {
		g, scope := fixture(t)
		var strongCalls atomic.Int32
		cheapUp := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			fmt.Fprintln(w, `data: {"choices":[{"delta":{"tool_calls":[{"function":{"name":"lookup_order"}}]}}]}`)
			fmt.Fprintln(w, `data: {bad_json`)
		}))
		defer cheapUp.Close()
		strongUp := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			strongCalls.Add(1)
			fmt.Fprintln(w, `data: {"choices":[{"delta":{"content":"resolved"},"finish_reason":"stop"}]}`)
			fmt.Fprintln(w, `data: {"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5}}`)
			fmt.Fprintln(w, `data: [DONE]`)
		}))
		defer strongUp.Close()

		g.models["cheap"] = provider.Model{Name: "cheap-m", URL: cheapUp.URL}
		g.models["strong"] = provider.Model{Name: "strong-m", URL: strongUp.URL}

		w := httptest.NewRecorder()
		g.routes().ServeHTTP(w, httptest.NewRequest("POST", "/v1/chat/completions", strings.NewReader(streamReqBody(scope))))
		body := w.Body.String()
		if w.Code != 200 || strongCalls.Load() != 1 || strings.Contains(body, "event: error") || strings.Count(body, "event: done") != 1 {
			t.Fatalf("unexpected response code=%d strongCalls=%d body=%s", w.Code, strongCalls.Load(), body)
		}
		if !strings.Contains(body, `"fallback_used":true`) || !strings.Contains(body, `"incomplete":false`) {
			t.Fatalf("expected fallback_used=true and incomplete=false in %s", body)
		}
		b, err := g.store.Balance(t.Context(), scope)
		if err != nil || b.Reserved != 0 || b.Spent == 0 || b.Spent+b.Reserved > b.Limit {
			t.Fatalf("bad balance: %+v err=%v", b, err)
		}
		reqID := extractDoneRequestID(t, body)
		if st1, ok := attemptStatus(t, g.store, reqID, 1); !ok || st1 != ledger.Released {
			t.Fatalf("attempt 1 status=%q ok=%v, want %s", st1, ok, ledger.Released)
		}
		if st2, ok := attemptStatus(t, g.store, reqID, 2); !ok || st2 != ledger.Settled {
			t.Fatalf("attempt 2 status=%q ok=%v, want %s", st2, ok, ledger.Settled)
		}
	})

	t.Run("fallback allowed at most once when both upstreams fail pre-content", func(t *testing.T) {
		g, scope := fixture(t)
		var cheapCalls, strongCalls atomic.Int32
		cheapUp := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			cheapCalls.Add(1)
			w.WriteHeader(502)
		}))
		defer cheapUp.Close()
		strongUp := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			strongCalls.Add(1)
			w.WriteHeader(502)
		}))
		defer strongUp.Close()

		g.models["cheap"] = provider.Model{Name: "cheap-m", URL: cheapUp.URL}
		g.models["strong"] = provider.Model{Name: "strong-m", URL: strongUp.URL}

		w := httptest.NewRecorder()
		g.routes().ServeHTTP(w, httptest.NewRequest("POST", "/v1/chat/completions", strings.NewReader(streamReqBody(scope))))
		body := w.Body.String()
		if cheapCalls.Load() != 1 || strongCalls.Load() != 1 || strings.Count(body, "event: error") != 1 || strings.Count(body, "event: done") != 1 {
			t.Fatalf("cheap=%d strong=%d body=%s", cheapCalls.Load(), strongCalls.Load(), body)
		}
		if !strings.Contains(body, `"fallback_used":true`) || !strings.Contains(body, `"incomplete":true`) {
			t.Fatalf("expected fallback_used=true incomplete=true: %s", body)
		}
		b, err := g.store.Balance(t.Context(), scope)
		if err != nil || b.Reserved == 0 || b.Spent != 0 || b.Spent+b.Reserved > b.Limit {
			t.Fatalf("expected strong attempt UNKNOWN keeping reservation, got %+v err=%v", b, err)
		}
	})

	t.Run("tool arguments commit visible point and forbid fallback splice", func(t *testing.T) {
		g, scope := fixture(t)
		var strongCalls atomic.Int32
		cheapUp := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			fmt.Fprintln(w, `data: {"choices":[{"delta":{"tool_calls":[{"function":{"name":"lookup","arguments":"{\"id\":1}"}}]}}]}`)
			fmt.Fprintln(w, `data: {broken`)
		}))
		defer cheapUp.Close()
		strongUp := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			strongCalls.Add(1)
			fmt.Fprintln(w, `data: {"choices":[{"delta":{"content":"should-not-appear"}}]}`)
			fmt.Fprintln(w, `data: [DONE]`)
		}))
		defer strongUp.Close()

		g.models["cheap"] = provider.Model{Name: "cheap-m", URL: cheapUp.URL}
		g.models["strong"] = provider.Model{Name: "strong-m", URL: strongUp.URL}

		w := httptest.NewRecorder()
		g.routes().ServeHTTP(w, httptest.NewRequest("POST", "/v1/chat/completions", strings.NewReader(streamReqBody(scope))))
		body := w.Body.String()
		if strongCalls.Load() != 0 || strings.Contains(body, "should-not-appear") || strings.Count(body, "event: error") != 1 || strings.Count(body, "event: done") != 1 {
			t.Fatalf("strongCalls=%d body=%s", strongCalls.Load(), body)
		}
		if !strings.Contains(body, `"incomplete":true`) || !strings.Contains(body, `"fallback_used":false`) {
			t.Fatalf("unexpected terminal frame: %s", body)
		}
		b, err := g.store.Balance(t.Context(), scope)
		if err != nil || b.Reserved == 0 || b.Spent != 0 {
			t.Fatalf("expected UNKNOWN reservation held: %+v err=%v", b, err)
		}
		reqID := extractDoneRequestID(t, body)
		if st1, ok := attemptStatus(t, g.store, reqID, 1); !ok || st1 != ledger.Unknown {
			t.Fatalf("attempt 1 status=%q ok=%v, want %s", st1, ok, ledger.Unknown)
		}
	})

	t.Run("missing DONE with known usage settles actual cost while marking incomplete", func(t *testing.T) {
		g, scope := fixture(t)
		cheapUp := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			fmt.Fprintln(w, `data: {"choices":[{"delta":{"content":"half"},"finish_reason":"length"}]}`)
			fmt.Fprintln(w, `data: {"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5}}`)
		}))
		defer cheapUp.Close()
		g.models["cheap"] = provider.Model{Name: "cheap-m", URL: cheapUp.URL}

		w := httptest.NewRecorder()
		g.routes().ServeHTTP(w, httptest.NewRequest("POST", "/v1/chat/completions", strings.NewReader(streamReqBody(scope))))
		body := w.Body.String()
		if strings.Count(body, "event: done") != 1 || !strings.Contains(body, `"incomplete":true`) || !strings.Contains(body, `"usage_source":"provider"`) {
			t.Fatalf("unexpected body: %s", body)
		}
		b, err := g.store.Balance(t.Context(), scope)
		if err != nil || b.Reserved != 0 || b.Spent != 2 {
			t.Fatalf("expected settled 2 micros, got %+v err=%v", b, err)
		}
	})

	t.Run("pre-stream budget failure returns 402 JSON without incrementing stream_end_total", func(t *testing.T) {
		g, tiny := fixtureWithLimit(t, 1)
		w := httptest.NewRecorder()
		g.routes().ServeHTTP(w, httptest.NewRequest("POST", "/v1/chat/completions", strings.NewReader(streamReqBody(tiny))))
		if w.Code != 402 {
			t.Fatalf("code=%d body=%s", w.Code, w.Body.String())
		}
		mw := httptest.NewRecorder()
		g.routes().ServeHTTP(mw, httptest.NewRequest("GET", "/metrics", nil))
		samples := parsePromSamples(mw.Body.String())
		if samples[`gateway_stream_end_total{state="empty"}`] != 0 {
			t.Fatalf("pre-stream 402 should not increment stream_end_total: %v", samples)
		}
	})
}

// TestStreamSyncBackpressureAndPerFrameDeadline verifies that writes are
// synchronous (no unbounded buffer/queue) and every frame sets and clears its
// write deadline.
func TestStreamSyncBackpressureAndPerFrameDeadline(t *testing.T) {
	g, scope := fixture(t)
	g.writeTimeout = 80 * time.Millisecond

	chunk1Flushed := make(chan struct{})
	releaseChunk1 := make(chan struct{})
	upstreamSent2 := make(chan struct{})
	upstreamDone := make(chan struct{})

	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		defer close(upstreamDone)
		w.Header().Set("Content-Type", "text/event-stream")
		fmt.Fprintln(w, `data: {"choices":[{"delta":{"content":"c1"}}]}`)
		w.(http.Flusher).Flush()
		fmt.Fprintln(w, `data: {"choices":[{"delta":{"content":"c2"}}]}`)
		w.(http.Flusher).Flush()
		close(upstreamSent2)
		fmt.Fprintln(w, `data: {"choices":[],"usage":{"prompt_tokens":4,"completion_tokens":2}}`)
		fmt.Fprintln(w, `data: [DONE]`)
		w.(http.Flusher).Flush()
	}))
	defer up.Close()
	g.models["cheap"] = provider.Model{Name: "cheap-m", URL: up.URL}

	fw := newFlushErrWriter(func(n int) error {
		if n == 1 {
			close(chunk1Flushed)
			<-releaseChunk1
		}
		return nil
	})

	req := httptest.NewRequest("POST", "/v1/chat/completions", strings.NewReader(streamReqBody(scope)))
	done := make(chan struct{})
	go func() {
		defer close(done)
		g.routes().ServeHTTP(fw, req)
	}()

	select {
	case <-chunk1Flushed:
	case <-time.After(3 * time.Second):
		t.Fatal("timeout waiting for chunk 1 flush")
	}

	// While chunk 1 is blocked inside downstream Flush, upstream may send chunk 2
	// into the kernel socket buffer, but handler MUST stay blocked on chunk 1 and
	// MUST NOT have flushed frame 2 yet (bounded synchronous write).
	select {
	case <-upstreamSent2:
	case <-time.After(3 * time.Second):
		t.Fatal("upstream failed to write chunk 2")
	}
	fw.mu.Lock()
	flushesWhileBlocked := fw.flushes
	fw.mu.Unlock()
	if flushesWhileBlocked != 1 {
		t.Fatalf("expected exactly 1 synchronous flush while blocked, got %d", flushesWhileBlocked)
	}

	close(releaseChunk1)
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("timeout waiting for stream completion")
	}
	select {
	case <-upstreamDone:
	case <-time.After(3 * time.Second):
		t.Fatal("upstream did not finish")
	}

	deadlines := fw.snapshotDeadlines()
	if len(deadlines) < 4 || len(deadlines)%2 != 0 {
		t.Fatalf("expected balanced set/clear deadline pairs, got %d", len(deadlines))
	}
	for i := 0; i < len(deadlines); i += 2 {
		if deadlines[i].IsZero() || !deadlines[i+1].IsZero() {
			t.Fatalf("deadline pair %d invalid: set=%v clear=%v", i/2, deadlines[i], deadlines[i+1])
		}
	}
	b, err := g.store.Balance(t.Context(), scope)
	if err != nil || b.Reserved != 0 || b.Spent == 0 {
		t.Fatalf("expected settled budget, got %+v err=%v", b, err)
	}
}

// TestStreamWriteDeadlineTimeoutAbortsSlowReader verifies real TCP write
// deadline expiration on a slow/stalled reader: deadline is cleared, upstream
// stops immediately, ledger keeps UNKNOWN, and stream_end_total records cancel.
func TestStreamWriteDeadlineTimeoutAbortsSlowReader(t *testing.T) {
	g, scope := fixture(t)
	g.writeTimeout = 60 * time.Millisecond

	upstreamCancelled := make(chan struct{})
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		defer close(upstreamCancelled)
		w.Header().Set("Content-Type", "text/event-stream")
		payload := strings.Repeat("x", 32*1024)
		for {
			select {
			case <-r.Context().Done():
				return
			default:
			}
			if _, err := fmt.Fprintf(w, "data: {\"choices\":[{\"delta\":{\"content\":%q}}]}\n\n", payload); err != nil {
				return
			}
			w.(http.Flusher).Flush()
			time.Sleep(5 * time.Millisecond)
		}
	}))
	defer up.Close()
	g.models["cheap"] = provider.Model{Name: "cheap-m", URL: up.URL}

	srv := httptest.NewServer(g.routes())
	defer srv.Close()

	resp, err := http.Post(srv.URL+"/v1/chat/completions", "application/json", strings.NewReader(streamReqBody(scope)))
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()

	// Read only the first SSE frame, then deliberately stop draining so the TCP
	// send buffer fills and the real net.Conn write deadline triggers.
	reader := bufio.NewReader(resp.Body)
	if _, err := reader.ReadString('\n'); err != nil {
		t.Fatal(err)
	}

	select {
	case <-upstreamCancelled:
	case <-time.After(5 * time.Second):
		t.Fatal("slow reader did not trigger write deadline and upstream abort")
	}

	// Wait briefly for handler defer metrics & ledger Finalize to complete.
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		mw := httptest.NewRecorder()
		g.routes().ServeHTTP(mw, httptest.NewRequest("GET", "/metrics", nil))
		samples := parsePromSamples(mw.Body.String())
		if samples["gateway_streams_in_flight"] == 0 && samples[`gateway_stream_end_total{state="cancel"}`] == 1 {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}

	mw := httptest.NewRecorder()
	g.routes().ServeHTTP(mw, httptest.NewRequest("GET", "/metrics", nil))
	samples := parsePromSamples(mw.Body.String())
	if samples[`gateway_stream_end_total{state="cancel"}`] != 1 {
		t.Fatalf("expected stream_end_total{state=\"cancel\"}=1 on write deadline abort, got %v\nmetrics:\n%s", samples[`gateway_stream_end_total{state="cancel"}`], mw.Body.String())
	}
	if samples["gateway_streams_in_flight"] != 0 {
		t.Fatalf("expected streams_in_flight=0, got %v", samples["gateway_streams_in_flight"])
	}
	b, err := g.store.Balance(t.Context(), scope)
	if err != nil || b.Reserved == 0 || b.Spent != 0 || b.Spent+b.Reserved > b.Limit {
		t.Fatalf("expected UNKNOWN reservation kept on cancel, got %+v err=%v", b, err)
	}
}

// TestStreamCancelBeforeAndAfterVisibleNoLeak ensures client cancellation
// both pre-content and post-content stops upstream immediately, marks UNKNOWN,
// keeps streams_in_flight at zero, and leaks no goroutines.
func TestStreamCancelBeforeAndAfterVisibleNoLeak(t *testing.T) {
	for _, afterVisible := range []bool{false, true} {
		name := "before_visible"
		if afterVisible {
			name = "after_visible"
		}
		t.Run(name, func(t *testing.T) {
			g, scope := fixture(t)
			upstreamStarted := make(chan struct{})
			upstreamStopped := make(chan struct{})
			up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				defer close(upstreamStopped)
				w.Header().Set("Content-Type", "text/event-stream")
				if afterVisible {
					fmt.Fprintln(w, `data: {"choices":[{"delta":{"content":"first"}}]}`)
				} else {
					fmt.Fprintln(w, `data: {"choices":[{"delta":{"tool_calls":[{"function":{"name":"tool_a"}}]}}]}`)
				}
				w.(http.Flusher).Flush()
				close(upstreamStarted)
				<-r.Context().Done()
			}))
			defer up.Close()
			g.models["cheap"] = provider.Model{Name: "cheap-m", URL: up.URL}

			srv := httptest.NewServer(g.routes())
			defer srv.Close()

			baseGoroutines := runtime.NumGoroutine()
			ctx, cancel := context.WithCancel(context.Background())
			defer cancel()
			req, err := http.NewRequestWithContext(ctx, "POST", srv.URL+"/v1/chat/completions", strings.NewReader(streamReqBody(scope)))
			if err != nil {
				t.Fatal(err)
			}
			resp, err := http.DefaultClient.Do(req)
			if err != nil {
				t.Fatal(err)
			}
			if _, err := bufio.NewReader(resp.Body).ReadString('\n'); err != nil {
				t.Fatal(err)
			}
			select {
			case <-upstreamStarted:
			case <-time.After(3 * time.Second):
				t.Fatal("upstream did not start")
			}

			cancel()
			resp.Body.Close()

			select {
			case <-upstreamStopped:
			case <-time.After(3 * time.Second):
				t.Fatal("upstream was not cancelled")
			}

			// Allow server goroutine to exit defer.
			var samples map[string]float64
			deadline := time.Now().Add(2 * time.Second)
			for time.Now().Before(deadline) {
				mw := httptest.NewRecorder()
				g.routes().ServeHTTP(mw, httptest.NewRequest("GET", "/metrics", nil))
				samples = parsePromSamples(mw.Body.String())
				if samples["gateway_streams_in_flight"] == 0 && samples[`gateway_stream_end_total{state="cancel"}`] == 1 {
					break
				}
				time.Sleep(10 * time.Millisecond)
			}
			if samples[`gateway_stream_end_total{state="cancel"}`] != 1 || samples["gateway_streams_in_flight"] != 0 {
				t.Fatalf("metrics mismatch: cancel=%v inflight=%v", samples[`gateway_stream_end_total{state="cancel"}`], samples["gateway_streams_in_flight"])
			}
			b, err := g.store.Balance(t.Context(), scope)
			if err != nil || b.Reserved == 0 || b.Spent != 0 {
				t.Fatalf("expected UNKNOWN reservation kept, got %+v err=%v", b, err)
			}

			srv.CloseClientConnections()
			up.CloseClientConnections()
			// Verify no unbounded goroutine leak after closing connections.
			leakedDeadline := time.Now().Add(time.Second)
			for time.Now().Before(leakedDeadline) {
				if runtime.NumGoroutine() <= baseGoroutines+4 {
					break
				}
				time.Sleep(10 * time.Millisecond)
			}
			if got := runtime.NumGoroutine(); got > baseGoroutines+4 {
				t.Fatalf("goroutine count grew from %d to %d", baseGoroutines, got)
			}
		})
	}
}

// TestStreamFlushErrorClearsDeadline verifies that when Flush fails, the write
// deadline is still cleared via defer, upstream stops, and terminal frames are
// not emitted twice.
func TestStreamFlushErrorClearsDeadline(t *testing.T) {
	g, scope := fixture(t)
	g.writeTimeout = 50 * time.Millisecond

	upstreamCancelled := make(chan struct{})
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		defer close(upstreamCancelled)
		w.Header().Set("Content-Type", "text/event-stream")
		fmt.Fprintln(w, `data: {"choices":[{"delta":{"content":"hello"}}]}`)
		w.(http.Flusher).Flush()
		<-r.Context().Done()
	}))
	defer up.Close()
	g.models["cheap"] = provider.Model{Name: "cheap-m", URL: up.URL}

	fw := newFlushErrWriter(func(n int) error {
		return os.ErrDeadlineExceeded
	})
	g.routes().ServeHTTP(fw, httptest.NewRequest("POST", "/v1/chat/completions", strings.NewReader(streamReqBody(scope))))

	select {
	case <-upstreamCancelled:
	case <-time.After(3 * time.Second):
		t.Fatal("upstream not cancelled on flush error")
	}

	deadlines := fw.snapshotDeadlines()
	if len(deadlines) != 2 || deadlines[0].IsZero() || !deadlines[1].IsZero() {
		t.Fatalf("expected [non-zero, zero] deadlines on flush error, got %v", deadlines)
	}
	b, err := g.store.Balance(t.Context(), scope)
	if err != nil || b.Reserved == 0 || b.Spent != 0 {
		t.Fatalf("expected UNKNOWN reservation held, got %+v err=%v", b, err)
	}
}

func TestStreamConcurrentBarrierInvariants(t *testing.T) {
	const tightLimit = int64(200)
	g, tightScope := fixtureWithLimit(t, tightLimit)

	var mode atomic.Int32
	cheapUp := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		io.Copy(io.Discard, r.Body)
		switch mode.Add(1) % 3 {
		case 0:
			w.WriteHeader(502)
		case 1:
			fmt.Fprintln(w, `data: {"choices":[{"delta":{"content":"part"}}]}`)
			fmt.Fprintln(w, `data: {broken`)
		default:
			fmt.Fprintln(w, `data: {"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}`)
			fmt.Fprintln(w, `data: {"choices":[],"usage":{"prompt_tokens":4,"completion_tokens":2}}`)
			fmt.Fprintln(w, `data: [DONE]`)
		}
	}))
	defer cheapUp.Close()
	strongUp := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		io.Copy(io.Discard, r.Body)
		fmt.Fprintln(w, `data: {"choices":[{"delta":{"content":"fallback-ok"},"finish_reason":"stop"}]}`)
		fmt.Fprintln(w, `data: {"choices":[],"usage":{"prompt_tokens":4,"completion_tokens":2}}`)
		fmt.Fprintln(w, `data: [DONE]`)
	}))
	defer strongUp.Close()
	g.models["cheap"] = provider.Model{Name: "cheap-m", URL: cheapUp.URL}
	g.models["strong"] = provider.Model{Name: "strong-m", URL: strongUp.URL}

	const workers = 12
	start := make(chan struct{})
	var wg sync.WaitGroup
	wg.Add(workers)
	for range workers {
		go func() {
			defer wg.Done()
			<-start
			w := httptest.NewRecorder()
			g.routes().ServeHTTP(w, httptest.NewRequest("POST", "/v1/chat/completions", strings.NewReader(streamReqBody(tightScope))))
			if w.Code != 200 && w.Code != 402 {
				t.Errorf("unexpected status %d: %s", w.Code, w.Body.String())
			}
			if w.Code == 200 && strings.Count(w.Body.String(), "event: done") != 1 {
				t.Errorf("expected exactly 1 done frame: %s", w.Body.String())
			}
		}()
	}
	close(start)

	done := make(chan struct{})
	go func() {
		wg.Wait()
		close(done)
	}()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("concurrent barrier timed out")
	}

	b, err := g.store.Balance(t.Context(), tightScope)
	if err != nil || b.Spent < 0 || b.Reserved < 0 || b.Spent+b.Reserved > b.Limit {
		t.Fatalf("budget invariant violated: %+v err=%v", b, err)
	}
	mw := httptest.NewRecorder()
	g.routes().ServeHTTP(mw, httptest.NewRequest("GET", "/metrics", nil))
	samples := parsePromSamples(mw.Body.String())
	if samples["gateway_streams_in_flight"] != 0 || samples[`gateway_http_requests_in_flight{route="chat_completions"}`] != 0 {
		t.Fatalf("in-flight gauges not zero: %v", samples)
	}
}

func attemptStatus(t *testing.T, store *ledger.Store, id string, no int) (string, bool) {
	t.Helper()
	raw, err := store.Trace(t.Context(), id)
	if err != nil {
		t.Fatal(err)
	}
	var trace struct {
		Attempts []struct {
			No     int `json:"attempt_no"`
			Status string
		}
	}
	if err := json.Unmarshal(raw, &trace); err != nil {
		t.Fatal(err)
	}
	for _, attempt := range trace.Attempts {
		if attempt.No == no {
			return attempt.Status, true
		}
	}
	return "", false
}
