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
