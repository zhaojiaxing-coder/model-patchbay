package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/rand"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"net/http/httptrace"
	"os"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"modelpatchbay/gateway/internal/ledger"
	"modelpatchbay/gateway/internal/provider"
	"modelpatchbay/gateway/internal/routing"
)

const (
	minLoadRequests    = 1
	maxLoadRequests    = 100000
	minLoadConcurrency = 1
	maxLoadConcurrency = 256
	defaultConcurrency = 8
)

var (
	benchInboundReq request
	benchHasCard    bool
)

func BenchmarkInboundDecodeChat(b *testing.B) {
	g := &gateway{scope: "default", prompt: "v1"}
	payload := []byte(`{"messages":[{"role":"system","content":"你是客服助手"},{"role":"user","content":"退款一般多久到账？"}],"stream":true,"metadata":{"scope":"business","session_id":"s_123","task":"faq_answer","prompt_version":"v1","max_output_tokens":256}}`)
	reader := bytes.NewReader(payload)

	b.ReportAllocs()
	b.ResetTimer()
	for range b.N {
		reader.Reset(payload)
		q, ok := g.decodeChat(json.NewDecoder(reader))
		if !ok {
			b.Fatal("decodeChat failed")
		}
		benchInboundReq = q
	}
}

func BenchmarkGuardrailHasCard(b *testing.B) {
	clean := []provider.Message{
		{Role: "system", Content: "请根据参考资料回答用户问题，订单号 FS20261217。"},
		{Role: "user", Content: "订单 1008610010 已经申请退款三天了，什么时候能到账？"},
	}
	b.Run("Clean", func(b *testing.B) {
		b.ReportAllocs()
		for b.Loop() {
			benchHasCard = hasCard(clean)
		}
	})

	card := []provider.Message{
		{Role: "user", Content: "我的卡号是 4111-1111 1111 1111，请帮我查询。"},
	}
	b.Run("CardHit", func(b *testing.B) {
		b.ReportAllocs()
		for b.Loop() {
			if !hasCard(card) {
				b.Fatal("expected card detection")
			}
			benchHasCard = true
		}
	})
}

func parseLoadConfig() (dsn string, requests int, concurrency int, skip string, err error) {
	dsn = os.Getenv("GATEWAY_TEST_DATABASE_URL")
	if dsn == "" {
		return "", 0, 0, "dedicated database required", nil
	}
	reqRaw := os.Getenv("GATEWAY_LOAD_REQUESTS")
	if reqRaw == "" {
		return "", 0, 0, "load test disabled; set GATEWAY_LOAD_REQUESTS to enable", nil
	}
	n, err := strconv.Atoi(strings.TrimSpace(reqRaw))
	if err != nil || n < minLoadRequests || n > maxLoadRequests {
		return "", 0, 0, "", fmt.Errorf("invalid GATEWAY_LOAD_REQUESTS=%q: must be integer in [%d, %d]", reqRaw, minLoadRequests, maxLoadRequests)
	}
	requests = n

	concRaw := os.Getenv("GATEWAY_LOAD_CONCURRENCY")
	if concRaw == "" {
		concurrency = min(defaultConcurrency, requests)
		return dsn, requests, concurrency, "", nil
	}
	c, err := strconv.Atoi(strings.TrimSpace(concRaw))
	if err != nil || c < minLoadConcurrency || c > maxLoadConcurrency {
		return "", 0, 0, "", fmt.Errorf("invalid GATEWAY_LOAD_CONCURRENCY=%q: must be integer in [%d, %d]", concRaw, minLoadConcurrency, maxLoadConcurrency)
	}
	return dsn, requests, c, "", nil
}

func TestLoadConfigBounds(t *testing.T) {
	t.Setenv("GATEWAY_TEST_DATABASE_URL", "")
	t.Setenv("GATEWAY_LOAD_REQUESTS", "")
	t.Setenv("GATEWAY_LOAD_CONCURRENCY", "")
	if _, _, _, skip, err := parseLoadConfig(); err != nil || skip == "" {
		t.Fatalf("missing DB: skip=%q err=%v", skip, err)
	}

	t.Setenv("GATEWAY_TEST_DATABASE_URL", "postgres://invalid")
	if _, _, _, skip, err := parseLoadConfig(); err != nil || skip == "" {
		t.Fatalf("missing requests: skip=%q err=%v", skip, err)
	}

	for _, bad := range []string{"0", "-5", "abc", "100001"} {
		t.Setenv("GATEWAY_LOAD_REQUESTS", bad)
		if _, _, _, skip, err := parseLoadConfig(); err == nil || skip != "" {
			t.Fatalf("GATEWAY_LOAD_REQUESTS=%q: want error, got skip=%q err=%v", bad, skip, err)
		}
	}

	t.Setenv("GATEWAY_LOAD_REQUESTS", "4")
	if _, reqs, conc, skip, err := parseLoadConfig(); err != nil || skip != "" || reqs != 4 || conc != 4 {
		t.Fatalf("default concurrency: reqs=%d conc=%d skip=%q err=%v", reqs, conc, skip, err)
	}

	t.Setenv("GATEWAY_LOAD_REQUESTS", "100")
	for _, bad := range []string{"0", "-1", "xyz", "257"} {
		t.Setenv("GATEWAY_LOAD_CONCURRENCY", bad)
		if _, _, _, skip, err := parseLoadConfig(); err == nil || skip != "" {
			t.Fatalf("GATEWAY_LOAD_CONCURRENCY=%q: want error, got skip=%q err=%v", bad, skip, err)
		}
	}

	t.Setenv("GATEWAY_LOAD_CONCURRENCY", "16")
	if dsn, reqs, conc, skip, err := parseLoadConfig(); err != nil || skip != "" || dsn == "" || reqs != 100 || conc != 16 {
		t.Fatalf("valid config: dsn=%q reqs=%d conc=%d skip=%q err=%v", dsn, reqs, conc, skip, err)
	}
}

type loadSpec struct {
	tier   string
	model  string
	task   string
	stream bool
	body   []byte
}

func TestGatewayLoad(t *testing.T) {
	dsn, requests, concurrency, skip, err := parseLoadConfig()
	if skip != "" {
		t.Skip(skip)
	}
	if err != nil {
		t.Fatal(err)
	}

	setupCtx, cancelSetup := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancelSetup()

	store, err := ledger.Open(setupCtx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	scope := "load_" + rand.Text()
	t.Cleanup(func() {
		store.Close()
		cleanupCtx, cancelCleanup := context.WithTimeout(context.Background(), 15*time.Second)
		defer cancelCleanup()
		conn, e := pgx.Connect(cleanupCtx, dsn)
		if e != nil {
			t.Error(e)
			return
		}
		defer conn.Close(cleanupCtx)
		for _, q := range []string{
			"delete from request_traces where session_id=$1",
			"delete from idempotency_keys where scope=$1",
			"delete from attempts where scope=$1",
			"delete from budgets where scope=$1",
		} {
			if _, e = conn.Exec(cleanupCtx, q, scope); e != nil {
				t.Error(e)
			}
		}
	})

	budgetLimit := max(int64(10000), int64(requests)*200)
	if err = store.Budget(setupCtx, scope, "CNY", budgetLimit, ""); err != nil {
		t.Fatal(err)
	}

	var upstreamCalls, upstreamInFlight, upstreamErrors atomic.Int64
	upstreamSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		upstreamCalls.Add(1)
		upstreamInFlight.Add(1)
		defer upstreamInFlight.Add(-1)

		if r.Method != http.MethodPost || r.URL.Path != "/chat/completions" {
			upstreamErrors.Add(1)
			http.Error(w, "invalid upstream path", http.StatusNotFound)
			return
		}
		var req struct {
			Model  string `json:"model"`
			Stream bool   `json:"stream"`
		}
		err := json.NewDecoder(io.LimitReader(r.Body, 1<<20)).Decode(&req)
		io.Copy(io.Discard, r.Body)
		if err != nil || req.Model == "" {
			upstreamErrors.Add(1)
			http.Error(w, "invalid upstream json", http.StatusBadRequest)
			return
		}
		if req.Stream {
			w.Header().Set("Content-Type", "text/event-stream")
			flusher, _ := w.(http.Flusher)
			chunks := []string{
				`data: {"choices":[{"delta":{"content":"load "}}]}`,
				`data: {"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}`,
				`data: {"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5}}`,
				`data: [DONE]`,
			}
			for _, line := range chunks {
				if _, werr := fmt.Fprintf(w, "%s\n\n", line); werr != nil {
					upstreamErrors.Add(1)
					return
				}
				if flusher != nil {
					flusher.Flush()
				}
			}
			return
		}
		w.Header().Set("Content-Type", "application/json")
		if err := json.NewEncoder(w).Encode(object{
			"model": req.Model,
			"choices": []object{
				{"message": object{"content": "load ok"}},
			},
			"usage": object{"prompt_tokens": 10, "completion_tokens": 5},
		}); err != nil {
			upstreamErrors.Add(1)
		}
	}))
	defer upstreamSrv.Close()

	g := &gateway{
		store:    store,
		scope:    scope,
		currency: "CNY",
		profile:  "rule",
		prompt:   "v1",
		models: map[string]provider.Model{
			routing.TierCheap:  {Name: "mock-cheap", URL: upstreamSrv.URL, Key: "mock-key"},
			routing.TierStrong: {Name: "mock-strong", URL: upstreamSrv.URL, Key: "mock-key"},
		},
	}

	gwSrv := httptest.NewServer(g.routes())
	defer gwSrv.Close()

	specs := [4]loadSpec{
		{tier: routing.TierCheap, model: "mock-cheap", task: "faq_answer", stream: false},
		{tier: routing.TierCheap, model: "mock-cheap", task: "faq_answer", stream: true},
		{tier: routing.TierStrong, model: "mock-strong", task: "ticket_extract", stream: false},
		{tier: routing.TierStrong, model: "mock-strong", task: "ticket_extract", stream: true},
	}
	for i := range specs {
		body, merr := json.Marshal(object{
			"messages": []provider.Message{{Role: "user", Content: "退款多久到账？"}},
			"stream":   specs[i].stream,
			"metadata": object{
				"scope":             scope,
				"session_id":        scope,
				"task":              specs[i].task,
				"prompt_version":    "v1",
				"max_output_tokens": 64,
			},
		})
		if merr != nil {
			t.Fatal(merr)
		}
		specs[i].body = body
	}

	var expectedSpent int64
	for i := range requests {
		s := specs[i%len(specs)]
		// Mock usage is 10 input + 5 output. Compute independently of routing.Cost.
		if s.tier == routing.TierCheap {
			expectedSpent += 2
		} else {
			expectedSpent += 20
		}
	}

	tr := &http.Transport{
		MaxIdleConns:        max(128, concurrency*2),
		MaxIdleConnsPerHost: max(64, concurrency*2),
		IdleConnTimeout:     90 * time.Second,
	}
	defer tr.CloseIdleConnections()

	client := &http.Client{
		Transport: tr,
		Timeout:   15 * time.Second,
	}

	loadTimeout := max(30*time.Second, time.Duration(requests)*100*time.Millisecond)
	if deadline, ok := t.Deadline(); ok {
		remaining := time.Until(deadline) - 2*time.Second
		if remaining <= 0 {
			t.Fatal("insufficient test deadline remaining before load start")
		}
		if remaining < loadTimeout {
			loadTimeout = remaining
		}
	}
	loadCtx, cancelLoad := context.WithTimeout(context.Background(), loadTimeout)
	defer cancelLoad()

	jobs := make(chan int, requests)
	for i := range requests {
		jobs <- i
	}
	close(jobs)

	latencies := make([]time.Duration, requests)
	var gotConn, reusedConn, freshConn, errCount atomic.Int64
	var errMu sync.Mutex
	var firstErrs []string

	recordErr := func(err error) {
		errCount.Add(1)
		errMu.Lock()
		if len(firstErrs) < 5 {
			firstErrs = append(firstErrs, err.Error())
		}
		errMu.Unlock()
	}

	trace := &httptrace.ClientTrace{
		GotConn: func(info httptrace.GotConnInfo) {
			gotConn.Add(1)
			if info.Reused {
				reusedConn.Add(1)
			} else {
				freshConn.Add(1)
			}
		},
	}

	endpoint := gwSrv.URL + "/v1/chat/completions"
	start := make(chan struct{})
	var wg sync.WaitGroup
	wg.Add(concurrency)
	for range concurrency {
		go func() {
			defer wg.Done()
			<-start
			for idx := range jobs {
				spec := specs[idx%len(specs)]
				reqStart := time.Now()
				err := executeLoadRequest(loadCtx, client, trace, endpoint, spec)
				latencies[idx] = time.Since(reqStart)
				if err != nil {
					recordErr(fmt.Errorf("req %d (stream=%v tier=%s): %w", idx, spec.stream, spec.tier, err))
				}
			}
		}()
	}

	runStart := time.Now()
	close(start)
	wg.Wait()
	elapsed := time.Since(runStart)

	tr.CloseIdleConnections()
	gwSrv.Close()
	upstreamSrv.Close()

	slices.Sort(latencies)
	p50 := percentileDuration(latencies, 50)
	p95 := percentileDuration(latencies, 95)
	p99 := percentileDuration(latencies, 99)
	throughput := float64(requests) / max(elapsed.Seconds(), 1e-9)

	totalConn := gotConn.Load()
	reused := reusedConn.Load()
	fresh := freshConn.Load()
	reuseRate := 0.0
	if totalConn > 0 {
		reuseRate = float64(reused) / float64(totalConn) * 100
	}

	verifyCtx, cancelVerify := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancelVerify()

	bal, balErr := store.Balance(verifyCtx, scope)
	totals, totErr := store.Totals(verifyCtx, []string{scope})

	t.Logf(
		"gateway load summary: requests=%d concurrency=%d elapsed=%s throughput=%.2f req/s p50=%s p95=%s p99=%s errors=%d conn_total=%d conn_reused=%d conn_fresh=%d conn_reuse_rate=%.2f%% upstream_calls=%d spent_micros=%d reserved_micros=%d limit_micros=%d",
		requests, concurrency, elapsed.Round(time.Millisecond), throughput, p50, p95, p99,
		errCount.Load(), totalConn, reused, fresh, reuseRate,
		upstreamCalls.Load(), bal.Spent, bal.Reserved, bal.Limit,
	)

	if errCount.Load() > 0 {
		t.Fatalf("load test failed with %d errors (first errors: %v)", errCount.Load(), firstErrs)
	}
	if upstreamErrors.Load() > 0 {
		t.Fatalf("upstream saw %d invalid/failed requests", upstreamErrors.Load())
	}
	if upstreamInFlight.Load() != 0 {
		t.Fatalf("leaked upstream in-flight requests: %d", upstreamInFlight.Load())
	}
	if upstreamCalls.Load() != int64(requests) {
		t.Fatalf("upstreamCalls = %d, want %d", upstreamCalls.Load(), requests)
	}
	if balErr != nil {
		t.Fatalf("Balance(): %v", balErr)
	}
	if bal.Reserved != 0 {
		t.Fatalf("leftover reservation: reserved=%d, want 0", bal.Reserved)
	}
	if bal.Spent != expectedSpent {
		t.Fatalf("spent=%d, want %d", bal.Spent, expectedSpent)
	}
	if bal.Spent+bal.Reserved > bal.Limit {
		t.Fatalf("budget invariant violated: spent(%d)+reserved(%d) > limit(%d)", bal.Spent, bal.Reserved, bal.Limit)
	}
	if totErr != nil {
		t.Fatalf("Totals(): %v", totErr)
	}
	if totals.Attempts != int64(requests) || totals.Actual != expectedSpent || totals.Overage != 0 || totals.Unknown != 0 || totals.Reserved != 0 {
		t.Fatalf("unexpected totals %+v (want attempts=%d actual=%d overage=0 unknown=0 reserved=0)", totals, requests, expectedSpent)
	}
	if totalConn != int64(requests) {
		t.Fatalf("httptrace GotConn count=%d, want %d", totalConn, requests)
	}
	if requests > concurrency && reused == 0 {
		t.Fatalf("expected HTTP keep-alive connection reuse when requests(%d) > concurrency(%d), got reused=0", requests, concurrency)
	}
}

func executeLoadRequest(parent context.Context, client *http.Client, trace *httptrace.ClientTrace, endpoint string, spec loadSpec) error {
	ctx, cancel := context.WithTimeout(parent, 10*time.Second)
	defer cancel()
	ctx = httptrace.WithClientTrace(ctx, trace)

	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(spec.body))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")

	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	defer func() {
		io.Copy(io.Discard, resp.Body)
		resp.Body.Close()
	}()

	if resp.StatusCode != http.StatusOK {
		raw, _ := io.ReadAll(io.LimitReader(resp.Body, 512))
		return fmt.Errorf("unexpected status %d: %s", resp.StatusCode, strings.TrimSpace(string(raw)))
	}

	if !spec.stream {
		return verifyNonStreamResponse(resp.Body, spec)
	}
	ct := resp.Header.Get("Content-Type")
	if !strings.HasPrefix(ct, "text/event-stream") {
		return fmt.Errorf("unexpected stream content-type %q", ct)
	}
	return verifyStreamResponse(resp.Body, spec)
}

func verifyNonStreamResponse(body io.Reader, spec loadSpec) error {
	var payload struct {
		ID      string `json:"id"`
		Model   string `json:"model"`
		Choices []struct {
			Message struct {
				Role    string `json:"role"`
				Content string `json:"content"`
			} `json:"message"`
			FinishReason string `json:"finish_reason"`
		} `json:"choices"`
		Usage struct {
			PromptTokens     int64 `json:"prompt_tokens"`
			CompletionTokens int64 `json:"completion_tokens"`
			TotalTokens      int64 `json:"total_tokens"`
		} `json:"usage"`
		Metadata struct {
			RequestID string `json:"request_id"`
			Provider  string `json:"provider"`
		} `json:"metadata"`
	}
	if err := json.NewDecoder(io.LimitReader(body, 1<<20)).Decode(&payload); err != nil {
		return fmt.Errorf("decode non-stream response: %w", err)
	}
	if !strings.HasPrefix(payload.ID, "req_") || payload.Metadata.RequestID != payload.ID {
		return fmt.Errorf("invalid request id: id=%q meta=%q", payload.ID, payload.Metadata.RequestID)
	}
	if payload.Model != spec.model || payload.Metadata.Provider != spec.tier {
		return fmt.Errorf("unexpected model/provider: model=%q provider=%q want (%q, %q)", payload.Model, payload.Metadata.Provider, spec.model, spec.tier)
	}
	if len(payload.Choices) != 1 || payload.Choices[0].Message.Content != "load ok" || payload.Choices[0].FinishReason != "stop" {
		return fmt.Errorf("unexpected choices: %+v", payload.Choices)
	}
	if payload.Usage.PromptTokens != 10 || payload.Usage.CompletionTokens != 5 || payload.Usage.TotalTokens != 15 {
		return fmt.Errorf("unexpected usage: %+v", payload.Usage)
	}
	return nil
}

func verifyStreamResponse(body io.Reader, spec loadSpec) error {
	scanner := bufio.NewScanner(body)
	scanner.Buffer(make([]byte, 4096), 1<<20)

	var (
		requestID  string
		eventType  string
		dataLines  []string
		deltaCount int
		doneCount  int
		content    strings.Builder
	)

	flushEvent := func() error {
		if eventType == "" && len(dataLines) == 0 {
			return nil
		}
		if doneCount > 0 {
			return fmt.Errorf("unexpected frame after done")
		}
		raw := strings.Join(dataLines, "\n")
		curType := eventType
		eventType = ""
		dataLines = dataLines[:0]

		switch curType {
		case "delta":
			var d struct {
				RequestID string `json:"request_id"`
				Content   string `json:"content"`
			}
			if err := json.Unmarshal([]byte(raw), &d); err != nil {
				return fmt.Errorf("decode delta event: %w", err)
			}
			if !strings.HasPrefix(d.RequestID, "req_") {
				return fmt.Errorf("delta missing valid request_id: %q", d.RequestID)
			}
			if requestID != "" && requestID != d.RequestID {
				return fmt.Errorf("request_id changed during stream")
			}
			requestID = d.RequestID
			deltaCount++
			content.WriteString(d.Content)
		case "done":
			var d struct {
				RequestID    string `json:"request_id"`
				FinishReason string `json:"finish_reason"`
				Incomplete   bool   `json:"incomplete"`
				UsageSource  string `json:"usage_source"`
				Provider     string `json:"provider"`
				Model        string `json:"model"`
				FallbackUsed bool   `json:"fallback_used"`
				Error        string `json:"error"`
				Usage        *struct {
					PromptTokens     int64 `json:"prompt_tokens"`
					CompletionTokens int64 `json:"completion_tokens"`
				} `json:"usage"`
			}
			if err := json.Unmarshal([]byte(raw), &d); err != nil {
				return fmt.Errorf("decode done event: %w", err)
			}
			doneCount++
			if d.Incomplete || d.Error != "" || d.FallbackUsed || d.FinishReason != "stop" || d.UsageSource != "provider" {
				return fmt.Errorf("unexpected done event: %+v", d)
			}
			if d.RequestID != requestID || d.Provider != spec.tier || d.Model != spec.model {
				return fmt.Errorf("unexpected done metadata: %+v (want %q/%q)", d, spec.tier, spec.model)
			}
			if d.Usage == nil || d.Usage.PromptTokens != 10 || d.Usage.CompletionTokens != 5 {
				return fmt.Errorf("unexpected done usage: %+v", d.Usage)
			}
		case "error":
			return fmt.Errorf("unexpected error SSE event: %s", raw)
		default:
			return fmt.Errorf("unexpected SSE event %q: %s", curType, raw)
		}
		return nil
	}

	for scanner.Scan() {
		line := scanner.Text()
		if line == "" {
			if err := flushEvent(); err != nil {
				return err
			}
			continue
		}
		if v, ok := strings.CutPrefix(line, "event:"); ok {
			eventType = strings.TrimSpace(v)
		} else if v, ok := strings.CutPrefix(line, "data:"); ok {
			dataLines = append(dataLines, strings.TrimSpace(v))
		}
	}
	if err := scanner.Err(); err != nil {
		return fmt.Errorf("scan SSE body: %w", err)
	}
	if err := flushEvent(); err != nil {
		return err
	}
	if doneCount != 1 {
		return fmt.Errorf("doneCount = %d, want 1", doneCount)
	}
	if deltaCount == 0 || content.String() != "load ok" {
		return fmt.Errorf("unexpected stream deltas: count=%d content=%q", deltaCount, content.String())
	}
	return nil
}

func percentileDuration(sorted []time.Duration, pct int) time.Duration {
	if len(sorted) == 0 {
		return 0
	}
	idx := (pct*(len(sorted)-1) + 50) / 100
	if idx < 0 {
		idx = 0
	}
	if idx >= len(sorted) {
		idx = len(sorted) - 1
	}
	return sorted[idx]
}
