"""Shared Redis admission controls for model provider calls."""

from __future__ import annotations

import hashlib
import os
import time
from dataclasses import dataclass
from typing import Protocol

from redis.asyncio import Redis

from app.enums import TraceStatus


class OutboundDenied(Exception):
    def __init__(self, code: str, retry_after_ms: int):
        super().__init__(code)
        self.code = code
        self.retry_after_ms = max(1, retry_after_ms)


class OutboundControlUnavailable(Exception):
    pass


class Permit(Protocol):
    async def finish(self, success: bool | None) -> None: ...


class Resilience(Protocol):
    async def acquire(self, task: str, provider: str, model: str, *, workload: str) -> Permit: ...
    async def close(self) -> None: ...


@dataclass
class NoopPermit:
    async def finish(self, success: bool | None) -> None:
        return


class LocalResilience:
    """Explicit offline mode for local FakeProvider development."""

    async def acquire(self, task: str, provider: str, model: str, *, workload: str) -> Permit:
        return NoopPermit()

    async def close(self) -> None:
        return


TOKEN_BUCKET = """
local capacity = tonumber(ARGV[1]) * 1000
local rate = tonumber(ARGV[2]) / 60
local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
local tokens = tonumber(redis.call('HGET', KEYS[1], 'tokens')) or capacity
local last = tonumber(redis.call('HGET', KEYS[1], 'at')) or now
tokens = math.min(capacity, tokens + math.max(0, now-last) * rate)
local allowed = 0
local retry = 0
if tokens >= 1000 then
  tokens = tokens - 1000
  allowed = 1
else
  retry = math.ceil((1000-tokens) / rate)
end
redis.call('HSET', KEYS[1], 'tokens', tokens, 'at', now)
redis.call('PEXPIRE', KEYS[1], math.ceil(capacity/rate*2000))
return {allowed, retry}
"""

BREAKER_PERMIT = """
local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
local state = redis.call('HGET', KEYS[1], 'state') or 'CLOSED'
local generation = tonumber(redis.call('HGET', KEYS[1], 'generation')) or 0
if state == 'OPEN' then
  local until_ms = tonumber(redis.call('HGET', KEYS[1], 'until')) or 0
  if now < until_ms then return {0, until_ms-now, state, generation, ''} end
  state = 'HALF_OPEN'
  generation = generation + 1
  redis.call('HSET', KEYS[1], 'state', state, 'generation', generation)
end
if state == 'HALF_OPEN' then
  local probe_until = tonumber(redis.call('HGET', KEYS[1], 'probe_until')) or 0
  if probe_until > now then return {0, probe_until-now, state, generation, ''} end
  local token = ARGV[1]
  redis.call('HSET', KEYS[1], 'probe_token', token, 'probe_until', now+ARGV[2])
  redis.call('PEXPIRE', KEYS[1], ARGV[3])
  return {1, 0, state, generation, token}
end
redis.call('PEXPIRE', KEYS[1], ARGV[3])
return {1, 0, state, generation, ''}
"""

BREAKER_RESULT = """
local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
local state = redis.call('HGET', KEYS[1], 'state') or 'CLOSED'
local generation = tonumber(redis.call('HGET', KEYS[1], 'generation')) or 0
if tonumber(ARGV[1]) ~= generation then return 0 end
if state == 'HALF_OPEN' then
  if tonumber(redis.call('HGET', KEYS[1], 'probe_until') or 0) <= now then return 0 end
  if redis.call('HGET', KEYS[1], 'probe_token') ~= ARGV[2] then return 0 end
  if ARGV[3] == 'neutral' then
    redis.call('HDEL', KEYS[1], 'probe_token', 'probe_until')
    return 1
  end
  generation = generation + 1
  if ARGV[3] == 'success' then
    redis.call('HSET', KEYS[1], 'state', 'CLOSED', 'generation', generation)
    redis.call('DEL', KEYS[2], KEYS[3])
  else
    redis.call('HSET', KEYS[1], 'state', 'OPEN', 'generation', generation,
      'until', now+ARGV[4])
  end
  redis.call('HDEL', KEYS[1], 'probe_token', 'probe_until')
  return 1
end
if state ~= 'CLOSED' or ARGV[3] == 'neutral' then return 0 end
redis.call('ZADD', KEYS[2], now, ARGV[5])
if ARGV[3] == 'failure' then
  redis.call('ZADD', KEYS[3], now, ARGV[5])
end
redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', now-ARGV[6])
redis.call('ZREMRANGEBYSCORE', KEYS[3], '-inf', now-ARGV[6])
local failures = redis.call('ZCARD', KEYS[3])
local calls = redis.call('ZCARD', KEYS[2])
redis.call('PEXPIRE', KEYS[1], ARGV[7])
redis.call('PEXPIRE', KEYS[2], ARGV[7])
redis.call('PEXPIRE', KEYS[3], ARGV[7])
if calls >= tonumber(ARGV[8]) and failures/calls >= tonumber(ARGV[9]) then
  generation = generation + 1
  redis.call('HSET', KEYS[1], 'state', 'OPEN', 'generation', generation,
    'until', now+ARGV[4])
end
return 1
"""


@dataclass
class RedisPermit:
    redis: Redis
    breaker_key: str
    failures_key: str
    calls_key: str
    generation: int
    token: str
    cooldown_ms: int
    window_ms: int
    ttl_ms: int
    minimum_calls: int
    failure_ratio: float
    _finished: bool = False

    async def finish(self, success: bool | None) -> None:
        if self._finished:
            return
        self._finished = True
        result = "neutral" if success is None else "success" if success else "failure"
        nonce = f"{time.time_ns()}"
        await self.redis.register_script(BREAKER_RESULT)(
            keys=[self.breaker_key, self.calls_key, self.failures_key],
            args=[self.generation, self.token, result, self.cooldown_ms, nonce,
                  self.window_ms, self.ttl_ms, self.minimum_calls, self.failure_ratio],
        )


class RedisResilience:
    def __init__(self, redis: Redis):
        self.redis = redis
        self._token_bucket = redis.register_script(TOKEN_BUCKET)
        self._breaker_permit = redis.register_script(BREAKER_PERMIT)
        self._breaker_result = redis.register_script(BREAKER_RESULT)
        self.capacity = int(os.getenv("OUTBOUND_BUCKET_CAPACITY", "60"))
        self.per_minute = float(os.getenv("OUTBOUND_BUCKET_PER_MINUTE", "60"))
        self.minimum_calls = int(os.getenv("BREAKER_MINIMUM_CALLS", "10"))
        self.failure_ratio = float(os.getenv("BREAKER_FAILURE_RATIO", "0.5"))
        self.window_ms = int(os.getenv("BREAKER_WINDOW_SECONDS", "30")) * 1000
        self.cooldown_ms = int(os.getenv("BREAKER_COOLDOWN_SECONDS", "30")) * 1000
        self.ttl_ms = max(self.window_ms, self.cooldown_ms) * 4
        if (self.capacity < 1 or self.per_minute <= 0 or self.minimum_calls < 1
                or not 0 < self.failure_ratio <= 1 or self.window_ms < 1 or self.cooldown_ms < 1):
            raise ValueError("invalid outbound resilience configuration")

    @classmethod
    def from_url(cls, url: str) -> RedisResilience:
        return cls(Redis.from_url(url, socket_connect_timeout=0.5, socket_timeout=0.5))

    @staticmethod
    def _keys(task: str, provider: str, model: str, workload: str) -> tuple[str, str, str, str]:
        breaker_id = hashlib.sha256(f"{provider}:{model}".encode()).hexdigest()
        bucket_id = hashlib.sha256(f"{workload}:{task}:{provider}:{model}".encode()).hexdigest()
        prefix = f"patchbay:outbound:{breaker_id}"
        return (f"{prefix}:breaker", f"{prefix}:failures", f"patchbay:outbound:{bucket_id}:bucket",
                f"{prefix}:calls")

    async def acquire(self, task: str, provider: str, model: str, *, workload: str) -> Permit:
        breaker, failures, bucket, calls = self._keys(task, provider, model, workload)
        token = hashlib.sha256(os.urandom(32)).hexdigest()
        state = await self._breaker_permit(
            keys=[breaker], args=[token, 10_000, self.ttl_ms]
        )
        if int(state[0]) == 0:
            raise OutboundDenied(TraceStatus.CIRCUIT_OPEN, int(state[1]))
        permit = RedisPermit(self.redis, breaker, failures, calls, int(state[3]),
                             state[4].decode() if isinstance(state[4], bytes) else str(state[4]),
                             self.cooldown_ms, self.window_ms, self.ttl_ms,
                             self.minimum_calls, self.failure_ratio)
        rate = await self._token_bucket(
            keys=[bucket], args=[self.capacity, self.per_minute]
        )
        if int(rate[0]) == 0:
            await permit.finish(None)
            raise OutboundDenied(TraceStatus.RATE_LIMITED, int(rate[1]))
        return permit

    async def close(self) -> None:
        await self.redis.aclose()
