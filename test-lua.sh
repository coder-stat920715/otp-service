#!/usr/bin/env bash
# Smoke-tests both Lua scripts against a disposable Redis (FLUSHALLs it).
set -u
PORT=${PORT:-6399}; R="redis-cli -p $PORT"; L=src/main/resources/lua; fail=0
redis-server --port $PORT --save '' --daemonize yes >/dev/null; sleep 1
K="otp:L:x otp:attempts:L:x otp:cooldown:L:x otp:rl:id:L:x otp:lock:L:x otp:rl:ip:1"
gen(){ $R --eval $L/generate_otp.lua $K , "$1" ref now 3 2000 300 ${2:-100} 3600000 100 900000 | head -1; }
ver(){ $R --eval $L/verify_otp.lua otp:L:x otp:attempts:L:x otp:lock:L:x , "$1" 1000 | head -1; }
is(){ if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1: got $2 want $3"; fail=1; fi; }
$R flushall >/dev/null
is generate "$(gen aaaa)" OK
is cooldown "$(gen aaaa)" COOLDOWN
is all-keys-have-ttl "$(for k in $($R keys '*'); do $R pttl $k; done | grep -c '^-')" 0
is wrong "$(ver bbbb)" INVALID
is correct "$(ver aaaa)" VERIFIED
is replay "$(ver aaaa)" EXPIRED
sleep 0.4; gen cccc >/dev/null
n=$(seq 200 | xargs -P 50 -I{} redis-cli -p $PORT --eval $L/verify_otp.lua otp:L:x otp:attempts:L:x otp:lock:L:x , cccc 1000 | grep -c VERIFIED)
is concurrent-single-winner "$n" 1
sleep 0.4; gen dddd >/dev/null; ver x >/dev/null; ver y >/dev/null
is third-wrong "$(ver z)" TOO_MANY_ATTEMPTS
is locked-verify "$(ver dddd)" LOCKED
is locked-generate "$(gen eeee)" LOCKED
sleep 1.2; is unlocked "$(gen eeee)" OK
sleep 2.2; is ttl-expiry "$(ver eeee)" EXPIRED
is hourly-cap "$(gen ffff 1)" RATE_LIMITED
$R shutdown nosave >/dev/null 2>&1
exit $fail
