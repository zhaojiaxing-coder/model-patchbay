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
