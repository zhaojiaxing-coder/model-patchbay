package main

import (
	"errors"
	"fmt"
	"math/big"
	"os"
	"strings"

	"modelpatchbay/gateway/internal/provider"
	"modelpatchbay/gateway/internal/routing"
)

const defaultPriceVersion = "v1"

// Config holds gateway startup configuration loaded from environment variables.
type Config struct {
	Addr           string
	DatabaseURL    string
	RedisURL       string
	OTLPEndpoint   string
	DefaultScope   string
	Currency       string
	PromptVersion  string
	PriceVersion   string
	RoutingProfile string
	EvalMode       bool
	EvalToken      string
	Models         map[string]provider.Model
	Budgets        map[string]int64
}

func loadConfig() (Config, error) {
	cfg := Config{
		Addr:           env("GATEWAY_ADDR", "127.0.0.1:8000"),
		DatabaseURL:    env("GATEWAY_DATABASE_URL", "postgresql://zhao@127.0.0.1:55432/model_patchbay"),
		RedisURL:       os.Getenv("OUTBOUND_REDIS_URL"),
		DefaultScope:   env("GATEWAY_DEFAULT_SCOPE", "default"),
		Currency:       env("GATEWAY_CURRENCY", "CNY"),
		PromptVersion:  env("GATEWAY_PROMPT_VERSION", "v1"),
		PriceVersion:   env("GATEWAY_PRICE_VERSION", defaultPriceVersion),
		RoutingProfile: env("ROUTING_PROFILE", "rule"),
		EvalMode:       os.Getenv("GATEWAY_EVAL_MODE") == "true",
		Models:         make(map[string]provider.Model),
		Budgets:        make(map[string]int64),
	}

	if cfg.EvalMode {
		cfg.EvalToken = os.Getenv("GATEWAY_EVAL_TOKEN")
		if strings.TrimSpace(cfg.EvalToken) == "" {
			return Config{}, errors.New("evaluation token required")
		}
	}
	if !routing.ValidProfile(cfg.RoutingProfile) {
		return Config{}, fmt.Errorf("invalid routing profile %q", cfg.RoutingProfile)
	}

	tiers := map[string]string{
		routing.TierCheap:  "GATEWAY_CHEAP_",
		routing.TierStrong: "GATEWAY_STRONG_",
	}
	for tier, prefix := range tiers {
		m := provider.Model{
			Name: env(prefix+"MODEL", "fake-"+tier),
			URL:  os.Getenv(prefix + "BASE_URL"),
			Key:  os.Getenv(prefix + "API_KEY"),
		}
		if (m.URL == "") != (m.Key == "") {
			return Config{}, fmt.Errorf("incomplete provider configuration for tier %s", tier)
		}
		cfg.Models[tier] = m
	}

	budgetSpecs := map[string]string{
		cfg.DefaultScope:                         env("GATEWAY_DEFAULT_BUDGET", "1.00"),
		env("GATEWAY_BUSINESS_SCOPE", "business"): env("GATEWAY_BUSINESS_BUDGET", "5.00"),
	}
	for scope, raw := range budgetSpecs {
		limit, err := parseMicros(raw)
		if err != nil {
			return Config{}, fmt.Errorf("invalid budget for scope %q: %w", scope, err)
		}
		cfg.Budgets[scope] = limit
	}

	cfg.OTLPEndpoint = os.Getenv("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT")
	if cfg.OTLPEndpoint == "" {
		if root := strings.TrimRight(os.Getenv("OTEL_EXPORTER_OTLP_ENDPOINT"), "/"); root != "" {
			cfg.OTLPEndpoint = strings.TrimSuffix(root, "/v1/traces") + "/v1/traces"
		}
	}
	return cfg, nil
}

func env(k, d string) string {
	if s := os.Getenv(k); s != "" {
		return s
	}
	return d
}

func parseMicros(s string) (int64, error) {
	x, ok := new(big.Rat).SetString(s)
	if ok && x.Sign() >= 0 {
		x.Mul(x, big.NewRat(1000000, 1))
		if x.IsInt() && x.Num().IsInt64() {
			return x.Num().Int64(), nil
		}
	}
	return 0, errors.New("invalid budget")
}
