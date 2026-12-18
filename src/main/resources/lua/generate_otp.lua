-- KEYS: 1 otp, 2 attempts, 3 cooldown, 4 id-rate, 5 lock, 6 ip-rate
-- ARGV: 1 otpHash, 2 refId, 3 createdAt, 4 maxAttempts, 5 ttlMs, 6 cooldownMs,
--       7 idLimit, 8 idWindowMs, 9 ipLimit, 10 ipWindowMs
-- Returns {status, retryAfterMs} as strings
local lockTtl = redis.call('PTTL', KEYS[5])
if lockTtl > 0 then return {'LOCKED', tostring(lockTtl)} end

local coolTtl = redis.call('PTTL', KEYS[3])
if coolTtl > 0 then return {'COOLDOWN', tostring(coolTtl)} end

local function exhausted(key, limit)
  return tonumber(redis.call('GET', key) or '0') >= tonumber(limit)
end
if exhausted(KEYS[4], ARGV[7]) then
  return {'RATE_LIMITED', tostring(math.max(redis.call('PTTL', KEYS[4]), 1))}
end
if exhausted(KEYS[6], ARGV[9]) then
  return {'RATE_LIMITED', tostring(math.max(redis.call('PTTL', KEYS[6]), 1))}
end

local function count(key, windowMs)
  redis.call('INCR', key)
  if redis.call('PTTL', key) < 0 then redis.call('PEXPIRE', key, windowMs) end
end
count(KEYS[4], ARGV[8])
count(KEYS[6], ARGV[10])

redis.call('DEL', KEYS[1])
redis.call('HSET', KEYS[1], 'hash', ARGV[1], 'refId', ARGV[2], 'createdAt', ARGV[3], 'maxAttempts', ARGV[4])
redis.call('PEXPIRE', KEYS[1], ARGV[5])
redis.call('SET', KEYS[2], '0', 'PX', ARGV[5])
redis.call('SET', KEYS[3], '1', 'NX', 'PX', ARGV[6])
return {'OK', '0'}
