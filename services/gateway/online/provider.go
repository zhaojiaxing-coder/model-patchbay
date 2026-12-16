package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"modelpatchbay/gateway/internal/ledger"
	"net/http"
	"strings"
	"time"
)

type result struct {
	content           string
	finish            string
	model             string
	input, output     int64
	known, incomplete bool
}
type delta struct {
	Content string   `json:"content"`
	Tools   []object `json:"tool_calls"`
}

func (d delta) visible() bool {
	if d.Content != "" {
		return true
	}
	for _, tool := range d.Tools {
		fn, _ := tool["function"].(object)
		arg, _ := fn["arguments"].(string)
		if arg != "" {
			return true
		}
	}
	return false
}

type emitFunc func(delta) error
type upstreamReply struct {
	Model   string
	Usage   json.RawMessage
	Choices []struct {
		Message struct{ Content *string }
		Delta   delta
		Finish  string `json:"finish_reason"`
	}
}

func (r *result) usage(raw json.RawMessage) {
	if len(raw) == 0 || string(raw) == "null" {
		return
	}
	var u struct {
		In  *int64 `json:"prompt_tokens"`
		Out *int64 `json:"completion_tokens"`
	}
	r.known = json.Unmarshal(raw, &u) == nil && u.In != nil && u.Out != nil && *u.In >= 0 && *u.Out >= 0 && *u.In <= 1<<40 && *u.Out <= 1<<40
	if r.known {
		r.input, r.output = *u.In, *u.Out
	} else {
		r.input, r.output = 0, 0
	}
}

func fake(q request, p ledger.Attempt, emit emitFunc) (result, error) {
	last := ""
	if n := len(q.Messages); n > 0 {
		last = q.Messages[n-1].Content
	}
	text := []rune("[" + p.Provider + "] " + last)
	r := result{string(text), "stop", p.Model, max(1, q.length()/4), max(1, int64(len(text))/4), true, false}
	if q.Stream {
		for len(text) > 0 {
			n := min(4, len(text))
			if err := emit(delta{Content: string(text[:n])}); err != nil {
				return r, err
			}
			text = text[n:]
		}
	}
	return r, nil
}

var errProvider = errors.New("upstream provider error")
var errRejected = errors.New("provider rejected request")
var errClient = errors.New("downstream closed")

// Share the transport and apply an idle timeout per upstream read.
var client = &http.Client{CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}

func (m model) call(ctx context.Context, q request, p ledger.Attempt, emit emitFunc) (result, error) {
	if m.URL == "" {
		return fake(q, p, emit)
	}
	r := result{model: m.Name}
	payload := object{"model": m.Name, "messages": q.Messages, "max_tokens": q.Meta.Max}
	if q.Stream {
		payload["stream"] = true
		payload["stream_options"] = object{"include_usage": true}
	}
	b, e := json.Marshal(payload)
	if e != nil {
		return r, e
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	req, e := http.NewRequestWithContext(ctx, "POST", strings.TrimRight(m.URL, "/")+"/chat/completions", bytes.NewReader(b))
	if e != nil {
		return r, e
	}
	req.Header.Set("Authorization", "Bearer "+m.Key)
	req.Header.Set("Content-Type", "application/json")
	timer := time.AfterFunc(30*time.Second, cancel)
	defer timer.Stop()
	resp, e := client.Do(req)
	if e != nil {
		return r, e
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 500 {
		return r, errProvider
	}
	if resp.StatusCode >= 300 {
		return r, errRejected
	}
	if !q.Stream {
		var data upstreamReply
		body, e := io.ReadAll(io.LimitReader(resp.Body, 8<<20+1))
		if e != nil || len(body) > 8<<20 || json.Unmarshal(body, &data) != nil || len(data.Choices) == 0 || data.Choices[0].Message.Content == nil {
			return r, errProvider
		}
		r.content = *data.Choices[0].Message.Content
		r.finish = "stop"
		if data.Model != "" {
			r.model = data.Model
		}
		r.usage(data.Usage)
		return r, nil
	}
	scanner := bufio.NewScanner(resp.Body)
	scanner.Buffer(make([]byte, 4096), 1<<20)
	for scanner.Scan() {
		timer.Reset(30 * time.Second)
		line, ok := strings.CutPrefix(strings.TrimSpace(scanner.Text()), "data:")
		if !ok {
			continue
		}
		line = strings.TrimSpace(line)
		if line == "[DONE]" {
			return r, nil
		}
		var data upstreamReply
		if json.Unmarshal([]byte(line), &data) != nil {
			return r, errProvider
		}
		r.usage(data.Usage)
		if len(data.Choices) == 0 {
			continue
		}
		c := data.Choices[0]
		if c.Finish != "" {
			r.finish = c.Finish
		}
		if c.Delta.Content != "" || len(c.Delta.Tools) > 0 {
			if e = emit(c.Delta); e != nil {
				return r, e
			}
		}
	}
	if e = scanner.Err(); e != nil {
		return r, e
	}
	r.incomplete = true
	return r, nil
}
