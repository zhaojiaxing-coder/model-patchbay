// Package provider adapts FakeProvider and OpenAI-compatible HTTP/SSE upstreams.
package provider

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strings"
	"time"
	"unicode/utf8"
)

const (
	defaultIdleTimeout = 30 * time.Second
	maxBodyBytes       = 8 << 20
	maxTokenCount      = 1 << 40
)

var (
	// ErrProvider indicates an upstream 5xx, malformed payload, or protocol violation.
	ErrProvider = errors.New("upstream provider error")
	// ErrRejected indicates the upstream returned a 3xx/4xx status code.
	ErrRejected = errors.New("provider rejected request")
)

// Share the transport and apply an idle timeout per upstream read.
var defaultHTTPClient = &http.Client{
	CheckRedirect: func(*http.Request, []*http.Request) error {
		return http.ErrUseLastResponse
	},
}

// Message is one chat message in OpenAI-compatible role/content shape.
type Message struct {
	Role    string `json:"role"`
	Content string `json:"content"`
}

// RuneLength returns the total Unicode rune count across all messages.
func RuneLength(messages []Message) int64 {
	var total int64
	for _, m := range messages {
		total += int64(utf8.RuneCountInString(m.Content))
	}
	return total
}

// Request carries the minimal parameters required to invoke a model.
type Request struct {
	Tier      string
	Messages  []Message
	MaxTokens int
	Stream    bool
}

// Delta holds one streamed assistant update.
type Delta struct {
	Content string           `json:"content"`
	Tools   []map[string]any `json:"tool_calls"`
}

// Visible reports whether the delta emits visible text or tool-call arguments.
func (d Delta) Visible() bool {
	if d.Content != "" {
		return true
	}
	for _, tool := range d.Tools {
		fn, _ := tool["function"].(map[string]any)
		arg, _ := fn["arguments"].(string)
		if arg != "" {
			return true
		}
	}
	return false
}

// EmitFunc consumes one streamed delta; returning a non-nil error aborts the call.
type EmitFunc func(Delta) error

// Result is the normalized outcome of a completed or interrupted provider call.
type Result struct {
	Content      string
	FinishReason string
	Model        string
	InputTokens  int64
	OutputTokens int64
	UsageKnown   bool
	Incomplete   bool
}

type upstreamReply struct {
	Model   string          `json:"model"`
	Usage   json.RawMessage `json:"usage"`
	Choices []struct {
		Message struct {
			Content *string `json:"content"`
		} `json:"message"`
		Delta  Delta  `json:"delta"`
		Finish string `json:"finish_reason"`
	} `json:"choices"`
}

func (r *Result) parseUsage(raw json.RawMessage) {
	trimmed := bytes.TrimSpace(raw)
	if len(trimmed) == 0 || bytes.Equal(trimmed, []byte("null")) {
		return
	}
	var u struct {
		In  *int64 `json:"prompt_tokens"`
		Out *int64 `json:"completion_tokens"`
	}
	r.UsageKnown = json.Unmarshal(trimmed, &u) == nil &&
		u.In != nil && u.Out != nil &&
		*u.In >= 0 && *u.Out >= 0 &&
		*u.In <= maxTokenCount && *u.Out <= maxTokenCount
	if r.UsageKnown {
		r.InputTokens, r.OutputTokens = *u.In, *u.Out
	} else {
		r.InputTokens, r.OutputTokens = 0, 0
	}
}

// Model configures a FakeProvider (empty URL) or an OpenAI-compatible HTTP endpoint.
type Model struct {
	Name        string
	URL         string
	Key         string
	IdleTimeout time.Duration
}

// Kind returns the provider implementation name for evaluation metadata.
func (m Model) Kind() string {
	if m.URL == "" {
		return "FakeProvider"
	}
	return "OpenAICompatibleProvider"
}

// Call executes either the in-process fake provider or an OpenAI-compatible HTTP/SSE call.
func (m Model) Call(ctx context.Context, req Request, emit EmitFunc) (Result, error) {
	if m.URL == "" {
		return callFake(req, m.Name, emit)
	}
	res := Result{Model: m.Name}
	payload := map[string]any{
		"model":      m.Name,
		"messages":   req.Messages,
		"max_tokens": req.MaxTokens,
	}
	if req.Stream {
		payload["stream"] = true
		payload["stream_options"] = map[string]any{"include_usage": true}
	}
	bodyBytes, err := json.Marshal(payload)
	if err != nil {
		return res, err
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()

	httpReq, err := http.NewRequestWithContext(ctx, http.MethodPost, strings.TrimRight(m.URL, "/")+"/chat/completions", bytes.NewReader(bodyBytes))
	if err != nil {
		return res, err
	}
	httpReq.Header.Set("Authorization", "Bearer "+m.Key)
	httpReq.Header.Set("Content-Type", "application/json")

	idle := m.IdleTimeout
	if idle <= 0 {
		idle = defaultIdleTimeout
	}
	timer := time.AfterFunc(idle, cancel)
	defer timer.Stop()

	resp, err := defaultHTTPClient.Do(httpReq)
	if err != nil {
		return res, err
	}
	defer resp.Body.Close()

	if resp.StatusCode >= 500 {
		return res, ErrProvider
	}
	if resp.StatusCode >= 300 {
		return res, ErrRejected
	}
	if !req.Stream {
		return readJSONResponse(resp.Body, res)
	}
	return readSSEResponse(resp.Body, res, emit, func() { timer.Reset(idle) })
}

func callFake(req Request, modelName string, emit EmitFunc) (Result, error) {
	last := ""
	if n := len(req.Messages); n > 0 {
		last = req.Messages[n-1].Content
	}
	text := []rune("[" + req.Tier + "] " + last)
	res := Result{
		Content:      string(text),
		FinishReason: "stop",
		Model:        modelName,
		InputTokens:  max(1, RuneLength(req.Messages)/4),
		OutputTokens: max(1, int64(len(text))/4),
		UsageKnown:   true,
	}
	if req.Stream && emit != nil {
		for len(text) > 0 {
			n := min(4, len(text))
			if err := emit(Delta{Content: string(text[:n])}); err != nil {
				return res, err
			}
			text = text[n:]
		}
	}
	return res, nil
}

func readJSONResponse(body io.Reader, res Result) (Result, error) {
	raw, err := io.ReadAll(io.LimitReader(body, maxBodyBytes+1))
	var data upstreamReply
	if err != nil || len(raw) > maxBodyBytes || json.Unmarshal(raw, &data) != nil || len(data.Choices) == 0 || data.Choices[0].Message.Content == nil {
		return res, ErrProvider
	}
	res.Content = *data.Choices[0].Message.Content
	res.FinishReason = "stop"
	if data.Model != "" {
		res.Model = data.Model
	}
	res.parseUsage(data.Usage)
	return res, nil
}

func readSSEResponse(body io.Reader, res Result, emit EmitFunc, resetIdle func()) (Result, error) {
	scanner := bufio.NewScanner(body)
	scanner.Buffer(make([]byte, 4096), 1<<20)
	for scanner.Scan() {
		resetIdle()
		line, ok := bytes.CutPrefix(bytes.TrimSpace(scanner.Bytes()), []byte("data:"))
		if !ok {
			continue
		}
		line = bytes.TrimSpace(line)
		if bytes.Equal(line, []byte("[DONE]")) {
			return res, nil
		}
		var data upstreamReply
		if json.Unmarshal(line, &data) != nil {
			return res, ErrProvider
		}
		res.parseUsage(data.Usage)
		if len(data.Choices) == 0 {
			continue
		}
		c := data.Choices[0]
		if c.Finish != "" {
			res.FinishReason = c.Finish
		}
		if (c.Delta.Content != "" || len(c.Delta.Tools) > 0) && emit != nil {
			if err := emit(c.Delta); err != nil {
				return res, err
			}
		}
	}
	if err := scanner.Err(); err != nil {
		return res, err
	}
	res.Incomplete = true
	return res, nil
}
