package provider

import (
	"bytes"
	"context"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
)

var benchProviderResult Result

func BenchmarkReadSSEResponse(b *testing.B) {
	payload := []byte(
		": keepalive\n\n" +
			"data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"lookup_faq\"}}]}}]}\n\n" +
			"data: {\"choices\":[{\"delta\":{\"content\":\"您好，\"}}]}\n\n" +
			"data: {\"choices\":[{\"delta\":{\"content\":\"电子发票可以在\"}}]}\n\n" +
			"data: {\"choices\":[{\"delta\":{\"content\":\"订单详情页下载。\"}}]}\n\n" +
			"data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
			"data: {\"choices\":[],\"usage\":{\"prompt_tokens\":24,\"completion_tokens\":16}}\n\n" +
			"data: [DONE]\n\n",
	)
	reader := bytes.NewReader(payload)
	noopIdle := func() {}
	emit := func(Delta) error { return nil }

	b.ReportAllocs()
	b.ResetTimer()
	for range b.N {
		reader.Reset(payload)
		res, err := readSSEResponse(reader, Result{Model: "bench-model"}, emit, noopIdle)
		if err != nil {
			b.Fatal(err)
		}
		if res.Incomplete || !res.UsageKnown {
			b.Fatalf("unexpected SSE result: %+v", res)
		}
		benchProviderResult = res
	}
}

func BenchmarkOpenAICompatibleHTTPReuse(b *testing.B) {
	jsonBody := []byte(`{"model":"bench-model","choices":[{"message":{"content":"电子发票可在订单详情页申请下载。"}}],"usage":{"prompt_tokens":18,"completion_tokens":14}}`)
	sseBody := []byte(
		"data: {\"choices\":[{\"delta\":{\"content\":\"电子发票\"}}]}\n\n" +
			"data: {\"choices\":[{\"delta\":{\"content\":\"可在订单详情页\"}}]}\n\n" +
			"data: {\"choices\":[{\"delta\":{\"content\":\"申请下载。\"},\"finish_reason\":\"stop\"}]}\n\n" +
			"data: {\"choices\":[],\"usage\":{\"prompt_tokens\":18,\"completion_tokens\":14}}\n\n" +
			"data: [DONE]\n\n",
	)

	var newConns atomic.Int64
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var reqBody [512]byte
		n, _ := io.ReadFull(r.Body, reqBody[:])
		io.Copy(io.Discard, r.Body)
		if bytes.Contains(reqBody[:n], []byte(`"stream":true`)) {
			w.Header().Set("Content-Type", "text/event-stream")
			w.Write(sseBody)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		w.Write(jsonBody)
	}))
	srv.Config.ConnState = func(_ net.Conn, state http.ConnState) {
		if state == http.StateNew {
			newConns.Add(1)
		}
	}
	srv.Start()
	defer func() {
		defaultHTTPClient.CloseIdleConnections()
		srv.Close()
	}()

	m := Model{Name: "bench-model", URL: srv.URL, Key: "bench-key"}
	req := Request{
		Tier:      "cheap",
		Messages:  []Message{{Role: "user", Content: "电子发票怎么下载？"}},
		MaxTokens: 64,
	}

	b.Run("NonStream", func(b *testing.B) {
		defaultHTTPClient.CloseIdleConnections()
		newConns.Store(0)
		ctx := context.Background()
		b.ReportAllocs()
		b.ResetTimer()
		for range b.N {
			res, err := m.Call(ctx, req, nil)
			if err != nil {
				b.Fatal(err)
			}
			benchProviderResult = res
		}
		b.StopTimer()
		b.ReportMetric(float64(newConns.Load())/float64(b.N), "new-conns/op")
	})

	streamReq := req
	streamReq.Stream = true
	emit := func(Delta) error { return nil }

	b.Run("Stream", func(b *testing.B) {
		defaultHTTPClient.CloseIdleConnections()
		newConns.Store(0)
		ctx := context.Background()
		b.ReportAllocs()
		b.ResetTimer()
		for range b.N {
			res, err := m.Call(ctx, streamReq, emit)
			if err != nil {
				b.Fatal(err)
			}
			if res.Incomplete || !res.UsageKnown {
				b.Fatalf("unexpected stream result: %+v", res)
			}
			benchProviderResult = res
		}
		b.StopTimer()
		b.ReportMetric(float64(newConns.Load())/float64(b.N), "new-conns/op")
	})

	b.Run("ParallelStream", func(b *testing.B) {
		defaultHTTPClient.CloseIdleConnections()
		newConns.Store(0)
		ctx := context.Background()
		b.ReportAllocs()
		b.ResetTimer()
		b.RunParallel(func(pb *testing.PB) {
			for pb.Next() {
				res, err := m.Call(ctx, streamReq, emit)
				if err != nil {
					b.Error(fmt.Errorf("parallel Call: %w", err))
					return
				}
				if res.Incomplete || !res.UsageKnown {
					b.Errorf("unexpected stream result: %+v", res)
					return
				}
			}
		})
		b.StopTimer()
		b.ReportMetric(float64(newConns.Load())/float64(b.N), "new-conns/op")
	})
}
