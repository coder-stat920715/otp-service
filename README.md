# OTP Service (Spring Boot 4.2, Java 21, Redis)

## Architecture
`api` → `service` → Redis Lua (atomic state) → `delivery` (virtual threads, retried) and `events` (Pub/Sub → SSE).

```mermaid
sequenceDiagram
    participant C as Client
    participant A as API
    participant R as Redis
    participant D as Delivery
    C->>A: POST /generate
    A->>R: generate_otp.lua (lock, cooldown, caps, store HMAC)
    R-->>A: OK / COOLDOWN / RATE_LIMITED / LOCKED
    A--)D: send OTP asynchronously
    A-->>C: 202
    C->>A: POST /verify
    A->>R: verify_otp.lua
    alt match
        R-->>A: VERIFIED (keys deleted)
    else wrong
        R-->>A: INVALID (attempts++)
    else max attempts
        R-->>A: TOO_MANY_ATTEMPTS (lock set)
    else TTL elapsed
        R-->>A: EXPIRED
    end
```

## Run
```bash
docker compose up -d redis
REDIS_PASSWORD=local-redis SPRING_PROFILES_ACTIVE=local ./mvnw spring-boot:run
# or everything in containers: docker compose --profile app up --build
./mvnw test          # needs Docker for Testcontainers
./test-lua.sh        # needs only redis-server and redis-cli
```
Production needs `OTP_HMAC_PEPPER` (32+ chars), `OPS_PASSWORD`, `REDIS_*`, and `SMS_WEBHOOK_URL` / `EMAIL_WEBHOOK_URL`. Do not use the `local` profile there.

## Walkthrough
```bash
B=http://localhost:8080/api/otp; J='Content-Type: application/json'; V='X-API-VERSION: 1'
REQ='{"identifier":"user@example.com","channel":"EMAIL","purpose":"LOGIN"}'

# 1. Happy path: read the code from the app log
curl -i $B/generate -H "$J" -H "$V" -H 'Idempotency-Key: req-1' -d "$REQ"
curl -i $B/verify -H "$J" -H "$V" -d '{"identifier":"user@example.com","purpose":"LOGIN","otp":"PUT_CODE_HERE"}'

# 2. Resend cooldown: wait 60s after step 1; the first call returns 202, the second 429 with Retry-After
curl -i $B/resend -H "$J" -H "$V" -d "$REQ"
curl -i $B/resend -H "$J" -H "$V" -d "$REQ"

# 3. Status polling
curl -s "$B/status?identifier=user@example.com&purpose=LOGIN" -H "$V"

# 4. Wrong-code lockout: 4x 400, then 429, then 423
for i in 1 2 3 4 5 6; do curl -s -o /dev/null -w '%{http_code}\n' $B/verify -H "$J" -H "$V" \
  -d '{"identifier":"user@example.com","purpose":"LOGIN","otp":"000000"}'; done

# 5. TTL expiry (different purpose, so not locked): wait, then expect EXPIRED
curl -s $B/generate -H "$J" -H "$V" -d '{"identifier":"user@example.com","channel":"EMAIL","purpose":"SIGNUP"}'
sleep 301
curl -i $B/verify -H "$J" -H "$V" -d '{"identifier":"user@example.com","purpose":"SIGNUP","otp":"000000"}'

# 6. Lifecycle events (ops only)
curl -N -u ops:local-ops $B/events -H "$V"
```

## Design decisions and limits
- Identifiers in key names are **HMAC**ed, not plain SHA-256, because phone numbers are easy to brute-force.
- The IP cap is checked inside `generate_otp.lua`. Keys span hash slots, so this supports standalone or Sentinel Redis, **not Redis Cluster**.
- The IP cap covers generate and resend only. Add a gateway limit for `verify` to slow spraying across many accounts.
- Anyone who knows an identifier can trigger a lockout for it. `/status` also shows whether a code is active. Front these with CAPTCHA or caller authentication if that matters, and keep query strings out of access logs.
- A resend resets attempts, as specified. The hourly cap bounds total guesses.
- Delivery is at-most-once across restarts. A failed send still consumes the cooldown and quota. Retries can duplicate a message if the provider accepted it but the response was lost.
- `EXPIRED` events rely on Redis keyspace notifications (database 0) and are best effort.
- TOTP mode is not included.
