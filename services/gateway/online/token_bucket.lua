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
