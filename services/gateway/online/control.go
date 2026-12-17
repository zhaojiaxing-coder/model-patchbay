package main

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	_ "embed"
	"fmt"
	"log"
	"strconv"
	"strings"
	"time"

	"github.com/redis/go-redis/v9"
	"modelpatchbay/gateway/internal/ledger"
)

//go:embed breaker_permit.lua
var breakerPermit string

//go:embed breaker_result.lua
var breakerResult string

//go:embed token_bucket.lua
var tokenBucket string

type control struct {
	db                                       *redis.Client
	capacity, minimum, window, cooldown, ttl int
	rate, ratio                              float64
}

func newControl(url string) (*control, error) {
	opt, e := redis.ParseURL(url)
	if e != nil {
		return nil, e
	}
	opt.DialTimeout = 500 * time.Millisecond
	opt.ReadTimeout = opt.DialTimeout
	opt.WriteTimeout = opt.DialTimeout
	opt.MaxRetries = -1
	c := &control{}
	c.capacity, _ = strconv.Atoi(env("OUTBOUND_BUCKET_CAPACITY", "60"))
	c.minimum, _ = strconv.Atoi(env("BREAKER_MINIMUM_CALLS", "10"))
	c.rate, _ = strconv.ParseFloat(env("OUTBOUND_BUCKET_PER_MINUTE", "60"), 64)
	c.ratio, _ = strconv.ParseFloat(env("BREAKER_FAILURE_RATIO", "0.5"), 64)
	c.window, _ = strconv.Atoi(env("BREAKER_WINDOW_SECONDS", "30"))
	c.window *= 1000
	c.cooldown, _ = strconv.Atoi(env("BREAKER_COOLDOWN_SECONDS", "30"))
	c.cooldown *= 1000
	if c.capacity < 1 || c.minimum < 1 || !(c.rate > 0 && c.rate < 1e15) || !(c.ratio > 0 && c.ratio <= 1) || c.window < 1 || c.cooldown < 1 {
		return nil, fmt.Errorf("invalid outbound configuration")
	}
	c.ttl = max(c.window, c.cooldown) * 4
	c.db = redis.NewClient(opt)
	return c, nil
}
func hash(s string) string { return fmt.Sprintf("%x", sha256.Sum256([]byte(s))) }

type permit func(string)

func (c *control) acquire(ctx context.Context, p ledger.Attempt) (permit, string, int64) {
	if c == nil {
		return func(string) {}, "", 0
	}
	workload := "interactive"
	if strings.HasPrefix(p.Scope, "eval_") {
		workload = "evaluation"
	}
	pair := p.Provider + ":" + p.Model
	prefix := "patchbay:outbound:" + hash(pair)
	bucket := "patchbay:outbound:" + hash(workload+":"+p.Task+":"+pair) + ":bucket"
	key := prefix + ":breaker"
	state, e := c.db.Eval(ctx, breakerPermit, []string{key}, rand.Text(), 10000, c.ttl).Slice()
	if e != nil || len(state) < 2 {
		return nil, "outbound_control_unavailable", 0
	}
	if state[0] == int64(0) {
		return nil, "provider_circuit_open", state[1].(int64)
	}
	finish := func(outcome string) {
		ctx, cancel := context.WithTimeout(context.Background(), time.Second)
		defer cancel()
		e := c.db.Eval(ctx, breakerResult, []string{key, prefix + ":calls", prefix + ":failures"}, state[3], state[4], outcome, c.cooldown, rand.Text(), c.window, c.ttl, c.minimum, c.ratio).Err()
		if e != nil {
			log.Print("breaker result unavailable")
		}
	}
	rate, e := c.db.Eval(ctx, tokenBucket, []string{bucket}, c.capacity, c.rate).Slice()
	if e != nil {
		finish("neutral")
		return nil, "outbound_control_unavailable", 0
	}
	if rate[0] == int64(0) {
		finish("neutral")
		return nil, "provider_rate_limited", rate[1].(int64)
	}
	return finish, "", 0
}
