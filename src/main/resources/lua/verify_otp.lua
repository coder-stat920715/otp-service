-- KEYS: 1 otp, 2 attempts, 3 lock
-- ARGV: 1 submittedHash, 2 lockMs
-- Returns {status, value, refId}; value = retryAfterMs or attempts remaining
local lockTtl = redis.call('PTTL', KEYS[3])
if lockTtl > 0 then return {'LOCKED', tostring(lockTtl), ''} end

local rec = redis.call('HMGET', KEYS[1], 'hash', 'maxAttempts', 'refId')
local stored = rec[1]
if not stored then return {'EXPIRED', '0', ''} end

-- constant-time comparison of the two HMAC hex strings
local submitted = ARGV[1]
local diff = bit.bxor(#stored, #submitted)
for i = 1, #stored do
  diff = bit.bor(diff, bit.bxor(string.byte(stored, i), string.byte(submitted, i) or 0))
end

if diff == 0 then
  redis.call('DEL', KEYS[1], KEYS[2])
  return {'VERIFIED', '0', rec[3]}
end

local attempts = redis.call('INCR', KEYS[2])
redis.call('PEXPIRE', KEYS[2], math.max(redis.call('PTTL', KEYS[1]), 1))
local max = tonumber(rec[2])
if attempts >= max then
  redis.call('DEL', KEYS[1], KEYS[2])
  redis.call('SET', KEYS[3], '1', 'PX', ARGV[2])
  return {'TOO_MANY_ATTEMPTS', ARGV[2], rec[3]}
end
return {'INVALID', tostring(max - attempts), rec[3]}
