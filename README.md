# OTP Service

A production-oriented **real-time One-Time Password (OTP) generation and verification microservice** built with **Spring Boot 4.2 / Spring Framework 7 / Java 21** and **Redis**. Every piece of OTP state lives in Redis with a TTL, and every state transition (generate, verify, lock) is a single **atomic Lua script**, so concurrent requests cannot create race conditions.

> **How to read this document.** Sections 3 to 6 follow the **C4 model** (Context, Containers, Components, Code). Sections 1 to 4 are the **High-Level Design (HLD)**; sections 5 to 9 are the **Low-Level Design (LLD)**. Section 7 documents every component against the six requested parameters. Section 11 lists design patterns, and section 10 is the end-to-end workflow.
>
> **Honesty note.** Targets for KPIs, latency and capacity in this document are **design targets and back-of-envelope estimates**. They have not been load-tested. Items that are not implemented are labelled as such (see section 15).

---

## Table of Contents

1. [Overview and Quick Start](#1-overview-and-quick-start)
2. [Requirements and Constraints (HLD)](#2-requirements-and-constraints-hld)
3. [C4 Level 1: System Context (HLD)](#3-c4-level-1-system-context-hld)
4. [C4 Level 2: Containers (HLD)](#4-c4-level-2-containers-hld)
5. [C4 Level 3: Components (LLD)](#5-c4-level-3-components-lld)
6. [C4 Level 4: Code (LLD)](#6-c4-level-4-code-lld)
7. [Component Deep Dive: the Six Parameters](#7-component-deep-dive-the-six-parameters)
8. [Redis Data Model](#8-redis-data-model)
9. [API Reference](#9-api-reference)
10. [End-to-End Workflow](#10-end-to-end-workflow)
11. [Design Patterns Used](#11-design-patterns-used)
12. [Security, Reliability and Compliance (Cross-Cutting)](#12-security-reliability-and-compliance-cross-cutting)
13. [Configuration, Deployment and Operations](#13-configuration-deployment-and-operations)
14. [Testing Strategy](#14-testing-strategy)
15. [Known Limitations and Roadmap](#15-known-limitations-and-roadmap)
16. [Repository Layout](#16-repository-layout)

---

## 1. Overview and Quick Start

### 1.1 What it does

| Capability | Behaviour |
|---|---|
| Generate | Creates a 6-digit code with `SecureRandom`, stores only its **HMAC-SHA256**, sends it by SMS or email asynchronously. |
| Verify | Compares in constant time, **consumes the code on success** (single use), counts failures, locks out after too many. |
| Resend | Rotates the code (the old one dies at once), enforcing a 60 s cooldown and an hourly cap. |
| Status | Returns non-sensitive metadata: active, seconds left, cooldown left, attempts left, locked. |
| Events | Server-Sent Events stream of `GENERATED`, `VERIFIED`, `EXPIRED`, `LOCKED` for operators. |
| Protection | Per-identifier hourly cap, per-IP window cap, resend cooldown, brute-force lockout, idempotency keys. |

### 1.2 Run it

```bash
docker compose up -d redis
REDIS_PASSWORD=local-redis SPRING_PROFILES_ACTIVE=local ./mvnw spring-boot:run
# Everything in containers:
docker compose --profile app up --build
./mvnw test        # needs Docker (Testcontainers)
./test-lua.sh      # needs only redis-server and redis-cli; smoke-tests both Lua scripts
```

In the `local` profile OTPs are printed to the console (`[LOCAL ONLY] OTP for u***@example.com (LOGIN): 482917`). **Never use `local` outside your laptop.**

### 1.3 Ten-second curl tour

```bash
B=http://localhost:8080/api/otp; J='Content-Type: application/json'; V='X-API-VERSION: 1'
REQ='{"identifier":"user@example.com","channel":"EMAIL","purpose":"LOGIN"}'

curl -i $B/generate -H "$J" -H "$V" -H 'Idempotency-Key: req-1' -d "$REQ"
curl -i $B/verify   -H "$J" -H "$V" -d '{"identifier":"user@example.com","purpose":"LOGIN","otp":"PUT_CODE_HERE"}'
curl -s "$B/status?identifier=user@example.com&purpose=LOGIN" -H "$V"
curl -N -u ops:local-ops $B/events -H "$V"      # ops-only live event stream
```

More scenarios (cooldown, lockout, TTL expiry) are in [section 10.7](#107-curl-scenarios).

---

## 2. Requirements and Constraints (HLD)

### 2.1 Functional requirements

| ID | Requirement |
|---|---|
| FR-1 | Generate an OTP per `(purpose, identifier)`; purposes: `LOGIN`, `SIGNUP`, `PASSWORD_RESET`, `TRANSACTION`. |
| FR-2 | Deliver through `EMAIL` or `SMS` without blocking the API response. |
| FR-3 | Verify exactly once; a used code can never verify again. |
| FR-4 | Expire codes automatically (default 5 min). |
| FR-5 | Throttle: resend cooldown, hourly cap per identifier, window cap per IP. |
| FR-6 | Lock an identifier for a period after too many wrong codes. |
| FR-7 | Idempotent generate via an `Idempotency-Key` header. |
| FR-8 | Publish lifecycle events without exposing OTPs or raw PII. |

### 2.2 Non-functional requirements (design targets)

| Quality | Target |
|---|---|
| Correctness | Under any concurrency, **at most one** verification of a code succeeds. |
| Latency | Verify API p95 under 20 ms and generate API p95 under 30 ms (excluding provider delivery), with the app and Redis in the same availability zone. |
| Availability | Stateless app tier, horizontally scalable; availability is bounded by Redis availability. |
| Security | No plaintext OTP at rest or in logs; no raw PII in Redis keys; constant-time comparison. |
| Observability | Metrics for every outcome, liveness and readiness probes. |
| Operability | All limits come from configuration; one Redis, no other infrastructure. |

### 2.3 Constraints and key decisions

| Decision | Reason |
|---|---|
| Redis as the only datastore | OTP state is short-lived; TTL is a native feature, and Lua gives atomicity. |
| Lua scripts for state transitions | Check-then-act in application code would race (TOCTOU). |
| Keyed HMAC for identifier hashes | A plain SHA-256 of a phone number can be brute-forced from a key dump. |
| Spring Boot 4 / Framework 7 native features | Native API versioning and `@Retryable` remove extra libraries. |
| Java 21 virtual threads | Blocking Redis and HTTP calls stay cheap without reactive code. |

---

## 3. C4 Level 1: System Context (HLD)

*Who uses the system and what it talks to.*

```mermaid
flowchart LR
    user["End User<br/>receives and types the code"]
    app["Client Application<br/>web, mobile or backend that needs verification"]
    ops["Operations Engineer<br/>monitors events and metrics"]
    otp["OTP Service<br/>generates, delivers and verifies one-time codes"]
    prov["SMS and Email Provider<br/>external webhook gateway"]
    mon["Monitoring Stack<br/>for example Prometheus and Grafana"]

    app -->|"HTTPS JSON: generate, verify, resend, status"| otp
    otp -->|"HTTPS webhook: deliver code"| prov
    prov -->|"SMS or email"| user
    user -->|"types the code into"| app
    ops -->|"SSE events, actuator, HTTP Basic"| otp
    mon -->|"scrapes health and metrics"| otp
```

| Element | Role |
|---|---|
| Client Application | The only caller of the public endpoints. It owns the user session and decides what a successful verification unlocks. |
| End User | Never talks to the OTP service directly. |
| SMS and Email Provider | External system the service pushes a message to. It sees the plaintext code, so choose it carefully. |
| Operations Engineer | Uses the protected `/api/otp/events` stream and `/actuator/**`. |
| Monitoring Stack | Out of scope of this repo. The service exposes Micrometer metrics for it. |

---

## 4. C4 Level 2: Containers (HLD)

*The deployable and runnable units.*

```mermaid
flowchart TB
    client["Client Application"]
    ops["Ops Engineer"]
    subgraph svc["OTP Service deployment"]
        lb["Load Balancer or Ingress<br/>TLS termination"]
        subgraph pods["OTP Service instances, stateless, 1..N"]
            a1["Spring Boot app<br/>Tomcat 11 + virtual threads"]
            a2["Spring Boot app"]
        end
        redis[("Redis 7<br/>AOF on, noeviction, keyspace events Ex")]
    end
    prov["SMS and Email webhook provider"]

    client -->|"HTTPS"| lb
    ops -->|"HTTPS + Basic auth"| lb
    lb --> a1
    lb --> a2
    a1 -->|"RESP, Lettuce: EVALSHA, GET, PUBLISH"| redis
    a2 --> redis
    redis -.->|"Pub/Sub: otp-events and key expiry"| a1
    redis -.-> a2
    a1 -->|"HTTPS webhook with retry"| prov
```

| Container | Technology | Responsibility |
|---|---|---|
| OTP Service app | Spring Boot 4.2, Java 21, Tomcat 11 | All business logic, API, security, delivery, events. Holds **no state**. |
| Redis | Redis 7 (scripts use only long-standing commands, so older versions likely work but are untested) | Source of truth for OTPs, counters, locks, idempotency, plus a Pub/Sub bus. |
| Load balancer | Any (NGINX, ALB, Ingress) | TLS, routing, optional extra rate limiting. Must set `X-Forwarded-For` and be listed in `otp.trusted-proxies`. |
| Webhook provider | External HTTP API | Actually sends the SMS or email. |

**Deployment notes.** Because instances share nothing but Redis, you can run any number of them. Every instance receives every Pub/Sub message, so each SSE client sees events regardless of which instance it is connected to.

---

## 5. C4 Level 3: Components (LLD)

*The building blocks inside the OTP Service container.*

```mermaid
flowchart TB
    subgraph security["Security layer"]
        sec["SecurityConfig<br/>SecurityFilterChain"]
        ip["ClientIpResolver"]
    end
    subgraph api["API layer"]
        ctl["OtpController<br/>version = 1"]
        adv["GlobalExceptionHandler<br/>ProblemDetail"]
    end
    subgraph core["Core service layer"]
        svc["OtpService<br/>orchestrator"]
        gen["OtpGenerator<br/>SecureRandom"]
        hash["OtpHasher<br/>HMAC-SHA256"]
        idem["IdempotencyStore"]
        lua["OtpLuaScripts<br/>generate_otp.lua, verify_otp.lua"]
    end
    subgraph deliv["Delivery layer"]
        disp["OtpDeliveryDispatcher<br/>virtual-thread executor"]
        sms["WebhookSmsOtpSender<br/>Retryable"]
        mail["WebhookEmailOtpSender<br/>Retryable"]
        con["ConsoleLogOtpSender<br/>local profile only"]
    end
    subgraph evt["Events layer"]
        pub["OtpEventPublisher"]
        stream["OtpEventStream<br/>SSE + RedisListener"]
    end
    subgraph obs["Observability"]
        met["OtpMetrics<br/>Micrometer"]
    end
    cfg["OtpProperties, AppConfig, RedisConfig, ResilienceConfig"]
    redis[("Redis")]
    prov["Webhook provider"]

    sec --> ctl
    ctl --> ip
    ctl --> svc
    ctl --> stream
    adv -.handles errors of.-> ctl
    svc --> gen
    svc --> hash
    svc --> idem
    svc --> lua
    svc --> disp
    svc --> pub
    svc --> met
    lua --> redis
    idem --> redis
    pub --> redis
    redis -.-> stream
    disp --> sms
    disp --> mail
    disp --> con
    sms --> prov
    mail --> prov
    disp --> met
    cfg -.configures.-> svc
```

**Dependency rule.** Arrows point downward: the API depends on the core, the core depends on delivery, events and observability. The `domain` package (`Identifier`, `Purpose`, `Channel`, `ErrorCode`, `OtpException`) has no Spring dependencies and is used by every layer.

---

## 6. C4 Level 4: Code (LLD)

### 6.1 Class diagram of the core

```mermaid
classDiagram
    class OtpController {
        +generate(GenerateRequest, key, request) Issued
        +resend(GenerateRequest, request) Issued
        +verify(VerifyRequest) VerifyResponse
        +status(identifier, purpose) Status
        +events() SseEmitter
    }
    class OtpService {
        +issue(identifier, channel, purpose, ip, idemKey) Issued
        +verify(identifier, purpose, otp) Verified
        +status(identifier, purpose) Status
        -doIssue(Identifier, Purpose, ip) Issued
    }
    class OtpGenerator { +generate() String }
    class OtpHasher {
        +hashOtp(purpose, identifier, otp) String
        +hashIdentifier(identifier) String
        +matches(a, b) boolean
    }
    class OtpLuaScripts {
        +generate(keys, ip, otpHash, refId, createdAt) GenerateReply
        +verify(keys, submittedHash) VerifyReply
    }
    class OtpKeys { +of(purpose, idHash) OtpKeys }
    class IdempotencyStore { +execute(keyHash, type, action) T }
    class OtpDeliveryChannel {
        <<interface>>
        +supports(Channel) boolean
        +send(Identifier, Purpose, otp)
    }
    class OtpDeliveryDispatcher {
        +supports(Channel) boolean
        +dispatch(Identifier, Purpose, otp)
    }
    class Identifier {
        <<record>>
        +parse(raw)$ Identifier
        +masked() String
    }
    class OtpException {
        +code() ErrorCode
        +retryAfterSeconds() Long
        +attemptsRemaining() Integer
    }
    OtpController --> OtpService
    OtpService --> OtpGenerator
    OtpService --> OtpHasher
    OtpService --> OtpLuaScripts
    OtpService --> IdempotencyStore
    OtpService --> OtpDeliveryDispatcher
    OtpLuaScripts --> OtpKeys
    OtpDeliveryDispatcher o-- OtpDeliveryChannel
    OtpDeliveryChannel <|.. WebhookSmsOtpSender
    OtpDeliveryChannel <|.. WebhookEmailOtpSender
    OtpDeliveryChannel <|.. ConsoleLogOtpSender
    OtpService ..> Identifier
    OtpService ..> OtpException
```

### 6.2 The most important code: the atomic scripts

**`generate_otp.lua`** (inputs: six keys, ten arguments; returns `{status, retryAfterMs}`):

```text
1  if lock key has TTL            -> LOCKED, remaining ms
2  if cooldown key has TTL        -> COOLDOWN, remaining ms
3  if id counter  >= idLimit      -> RATE_LIMITED, remaining ms of window
4  if ip counter  >= ipLimit      -> RATE_LIMITED, remaining ms of window
5  INCR both counters (set window TTL on first increment)
6  DEL old OTP, HSET {hash, refId, createdAt, maxAttempts}, PEXPIRE ttl
7  SET attempts = 0 with TTL      (attempts reset on every new code)
8  SET cooldown NX PX cooldownMs
9  return OK
```

**`verify_otp.lua`** (inputs: three keys, two arguments; returns `{status, value, refId}`):

```text
1  if lock key has TTL            -> LOCKED
2  if OTP hash missing            -> EXPIRED   (also covers "already used")
3  compare submitted vs stored HMAC with a constant-time XOR loop
4  match    -> DEL otp + attempts                      -> VERIFIED   (single use)
5  mismatch -> INCR attempts, align its TTL to the OTP's remaining TTL
6  attempts >= maxAttempts -> DEL otp + attempts, SET lock PX lockout -> TOO_MANY_ATTEMPTS
7  otherwise                                          -> INVALID, attempts remaining
```

Redis runs a script **to completion before any other command**, so there is no window between "check" and "act". That is what makes the single-use guarantee hold under 32 or 3,200 concurrent verifiers.

### 6.3 Key value objects

| Type | Shape | Notes |
|---|---|---|
| `Identifier` | `record(String value, Channel channel)` | `parse()` trims, lowercases emails, strips phone punctuation, validates E.164; `toString()` returns the masked form so accidental logging never leaks PII. |
| `OtpKeys` | `record(otp, attempts, cooldown, idRate, lock)` | Built once per request by `OtpKeys.of(purpose, identifierHash)`. |
| `OtpService.Issued` | `record(otpRefId, expiresInSeconds, resendAfterSeconds, maskedDestination)` | Also the cached idempotent response. |
| `OtpProperties` | validated `@ConfigurationProperties` record | Fails startup if the pepper is shorter than 32 characters; `toString()` is redacted. |
| `ErrorCode` | enum | Maps one-to-one to RFC 9457 problem `code` and an HTTP status in `GlobalExceptionHandler`. |

---

## 7. Component Deep Dive: the Six Parameters

Each component below is described by the same six parameters:

1. Primary purpose and key responsibilities
2. Measuring success (KPIs)
3. Data flow, response times and failure impact
4. Technologies, advantages and limitations
5. Scalability and performance targets
6. Security, reliability and compliance

All numbers are **targets**, not measurements. "Metric" names refer to Micrometer meters or Actuator endpoints that exist in the code; where a KPI needs a meter that does not exist yet, it is marked *(proposed)*.

---

### 7.1 API Layer (`OtpController`, request/response records)

**1. Purpose and responsibilities**
- Exposes five endpoints under `/api/otp` (`generate`, `resend`, `verify`, `status`, `events`), each bound to native API version `"1"` via `X-API-VERSION` (default `1`, supported `1`).
- Validates input with Jakarta Bean Validation on immutable `record` DTOs (`GenerateRequest`, `VerifyRequest`): identifier length, non-null channel and purpose, OTP matching `\d{4,10}`.
- Stays thin: extracts the client IP, forwards to `OtpService`, sets `202 Accepted` for generate and resend.
- Never returns the OTP; only a reference ID, TTLs and a masked destination.

**2. KPIs**
- Share of requests rejected by validation (healthy: below 2%; a spike signals a broken client).
- HTTP success rate for valid requests: at least 99.9% excluding deliberate 4xx outcomes.
- Server-side latency: `http.server.requests` p95 under 20 ms (verify) and 30 ms (generate).
- Unsupported-version rate: ideally 0 after a client migration.

**3. Data flow, response time, failure impact**
- Flow: `HTTP JSON -> Spring Security filters -> DispatcherServlet -> version check -> validation -> OtpController -> OtpService`.
- Response time: 1 to 3 ms of framework work plus the service call (one Redis round trip, around 1 ms in-zone).
- Failure impact: a controller bug affects every client call; because the layer is stateless, a crash loses nothing and the load balancer routes around the instance. Malformed JSON returns `400` through Spring's default handlers, rendered as `ProblemDetail`.

**4. Technologies, advantages, limitations**
- Spring MVC 7 on Tomcat 11 with virtual threads, native `version` attribute, Jakarta Validation 3.1, Jackson 3.
- Advantages: blocking code is simple to read and debug; versioning needs no URL changes; records give immutable DTOs.
- Limitations: only version `1` exists, so there is no real migration path exercised yet; SSE holds a connection per ops subscriber; validation does not check that the identifier format matches the channel (the service does).

**5. Scalability and performance targets**
- Stateless, so scale linearly by adding instances. Target: 1,000 requests/s per 2-vCPU instance (generate and verify mix), limited by Redis round trips rather than CPU.
- Virtual threads remove the need to size a request thread pool; the practical limit is the Lettuce connection and Redis capacity.

**6. Security, reliability, compliance**
- Validation errors list **field names only**, never submitted values (an OTP or PII could otherwise leak into responses or logs).
- `Idempotency-Key` is optional on generate and not accepted on resend (a resend is meant to rotate).
- Reliability: every handler is idempotent-safe or protected by the Lua script; compliance relevance is limited to data minimization (no raw OTP in any response).

---

### 7.2 Error Translation (`GlobalExceptionHandler`)

**1. Purpose and responsibilities**
- Converts every failure into an **RFC 9457 `ProblemDetail`** with a stable machine-readable `code` and a `type` of `urn:otp:error:<code>`.
- Maps `ErrorCode` to HTTP status: `INVALID`, `EXPIRED`, `INVALID_IDENTIFIER`, `CHANNEL_UNAVAILABLE` to 400; `COOLDOWN`, `RATE_LIMITED`, `TOO_MANY_ATTEMPTS` to 429; `LOCKED` to 423; `REQUEST_IN_PROGRESS` to 409; any Redis `DataAccessException` to 503.
- Adds `Retry-After` (and a `retryAfterSeconds` property) whenever a wait applies, and `attemptsRemaining` on a wrong code.

**2. KPIs**
- 100% of non-2xx responses are `application/problem+json` with a `code`.
- 5xx ratio under 0.1% when Redis is healthy; `503` count is the direct Redis-health indicator.
- Ratio of 429 to total generate calls (abuse and client-bug signal).

**3. Data flow, response time, failure impact**
- Flow: exception thrown in service or controller, caught by `@RestControllerAdvice`, serialized by Jackson 3. Overhead is well under 1 ms.
- Failure impact: if the handler itself failed, clients would receive Spring's default error body (still safe, just inconsistent). Redis outages are logged by exception **class name only**, because connection exception messages can contain host details.

**4. Technologies, advantages, limitations**
- Spring's `ResponseEntityExceptionHandler`, `ProblemDetail`, Java `switch` expressions that must cover every `ErrorCode` (the compiler flags a new, unmapped code).
- Advantage: one consistent error contract for all clients. Limitation: `TOO_MANY_ATTEMPTS` returns 429 while the follow-up `LOCKED` returns 423, which clients must handle as two codes.

**5. Scalability and performance targets**
- Pure CPU, negligible cost; no shared state. Target: adds under 0.2 ms to an error response.

**6. Security, reliability, compliance**
- Responses are deliberately non-enumerating: they say nothing about whether an account exists, since the service has no user directory.
- Messages are fixed strings from `ErrorCode`, so no stack trace or input is echoed.

---

### 7.3 Security Layer (`SecurityConfig`, `ClientIpResolver`)

**1. Purpose and responsibilities**
- One explicit `SecurityFilterChain`: stateless sessions, CSRF disabled (safe because there are no cookies or sessions), HTTP Basic for operators.
- Authorization table: `generate`, `verify`, `resend`, `status` and `/actuator/health/**` are public; `/api/otp/events` and the rest of `/actuator/**` need role `OPS`; everything else is `denyAll`.
- `ClientIpResolver` derives the IP used for the per-IP cap: it trusts `X-Forwarded-For` **only** when the direct peer is listed in `otp.trusted-proxies`, then picks the right-most untrusted hop.

**2. KPIs**
- Zero successful unauthenticated calls to ops endpoints (audit via 401/403 counts).
- Accuracy of IP attribution: requests per resolved IP should not collapse onto the load balancer's address (alert if one IP exceeds 50% of traffic) *(proposed)*.
- Failed Basic-auth attempts per minute (credential stuffing signal) *(proposed)*.

**3. Data flow, response time, failure impact**
- Flow: request enters the filter chain before the controller; IP resolution happens inside the controller call. Cost: under 1 ms (a hash lookup and a string split).
- Failure impact: a misconfigured trusted-proxy list either lets attackers spoof IPs (too wide) or merges all users into one IP bucket and throttles legitimate traffic (too narrow). Missing `OPS_PASSWORD` fails startup, which is the safe failure mode.

**4. Technologies, advantages, limitations**
- Spring Security 7 with the lambda DSL, `dispatcherTypeMatchers` for async SSE dispatch.
- Advantages: default-deny; the policy fits on one screen. Limitations: a single shared ops credential via HTTP Basic (no per-user identity, no SSO, no rotation workflow); the public endpoints have no caller authentication, so a gateway or API key is advisable in production.

**5. Scalability and performance targets**
- Stateless filter chain; scales with instances. HTTP Basic costs a password hash check per ops request, which is fine for a handful of operators but should not be used for high-volume machine clients.

**6. Security, reliability, compliance**
- Supports OWASP ASVS access-control and anti-automation goals; aligns with OWASP guidance on default deny.
- Residual risk: IP-based limits are weak against distributed attackers; see section 12.

---

### 7.4 OTP Service (`OtpService`, the orchestrator)

**1. Purpose and responsibilities**
- The business facade: `issue`, `verify`, `status`.
- `issue`: parse and normalize the identifier, check that the channel matches and is configured, optionally run through the idempotency store, generate and hash the code, run `generate_otp.lua`, publish `GENERATED`, then hand the plaintext to the dispatcher.
- `verify`: hash the submitted code, run `verify_otp.lua`, translate the script status into metrics, events and `OtpException`s.
- `status`: read TTLs and counters (non-atomic by design, informational only).

**2. KPIs**
- **Verification success rate** = `otp.verified` / (`otp.verified` + `otp.failed{reason=invalid}`); watch for sudden drops (delivery delays or client bugs).
- **Generate-to-verify conversion** = `otp.verified` / `otp.generated`.
- `otp.rate_limited` and `otp.locked` rates (abuse signals).
- Zero double-verification incidents (guaranteed by design, asserted by the concurrency test).

**3. Data flow, response time, failure impact**
- Flow, generate: `controller -> parse -> (idempotency) -> CSPRNG -> HMAC -> Lua -> event -> async delivery -> 202`. One Redis EVAL plus one PUBLISH; around 2 to 4 ms in-zone.
- Flow, verify: `controller -> parse -> HMAC -> Lua -> metrics/event -> 200 or problem`. One EVAL; around 1 to 3 ms.
- Failure impact: Redis unreachable gives `503` for all OTP operations (fail closed: nobody is verified without Redis). A crash between the Lua call and dispatch leaves a valid code that was never sent; the user resends after the cooldown.

**4. Technologies, advantages, limitations**
- Plain Spring `@Service` with constructor injection; no framework magic in the logic.
- Advantages: the whole use case reads top to bottom in one class; all races are pushed into Redis. Limitations: `status` can show a slightly stale picture; `rate_limited` metric counts only `RATE_LIMITED`, not cooldown rejections.

**5. Scalability and performance targets**
- No local state, so linear scale-out. Target per instance: 1,000 generate or 2,500 verify operations per second on 2 vCPUs, bounded by Redis.

**6. Security, reliability, compliance**
- The plaintext OTP exists only in a local variable between generation and dispatch; it is never stored, logged or returned.
- Exceptions carry no identifier or OTP. Identifier objects print masked.
- Supports data minimization (GDPR Art. 5(1)(c)) by keeping only hashes at rest.

---

### 7.5 Crypto Core (`OtpGenerator`, `OtpHasher`)

**1. Purpose and responsibilities**
- `OtpGenerator`: produces a zero-padded numeric code (default 6 digits) with `java.security.SecureRandom.nextLong(bound)`, which is uniform with no modulo bias.
- `OtpHasher`: computes `HMAC-SHA256(pepper, purpose + ":" + identifier + ":" + otp)` for the code and `HMAC-SHA256(pepper, "identifier:" + identifier)` for key names; offers a constant-time `matches` using `MessageDigest.isEqual`.
- Binding the purpose and identifier into the HMAC means a code issued for `LOGIN` can never validate under `PASSWORD_RESET`, and a hash cannot be replayed for another user.

**2. KPIs**
- Uniformity of generated codes: first-digit distribution within statistical bounds (unit test asserts this).
- Zero collisions between distinct `(purpose, identifier)` key hashes (practically guaranteed at 256 bits).
- Hash time per call under 0.05 ms.

**3. Data flow, response time, failure impact**
- Flow: pure in-memory computation. Cost: microseconds per call.
- Failure impact: a missing or short pepper fails startup (`@Size(min = 32)`), so the service never runs weakly configured. **Changing the pepper invalidates every outstanding OTP and every key name**, so the old keys simply expire; do it at a quiet time.

**4. Technologies, advantages, limitations**
- JDK `SecureRandom`, `javax.crypto.Mac`, `HexFormat`.
- Advantages: no third-party crypto, auditable in 60 lines. Limitations: a 6-digit code has only 1,000,000 values, so **security rests on attempt limiting, not on hash strength**; the pepper is a single static secret (no key versioning or rotation scheme).

**5. Scalability and performance targets**
- CPU-bound and trivial: tens of thousands of hashes per second per core. `SecureRandom` can block on some entropy-starved VMs; the default Linux provider does not.

**6. Security, reliability, compliance**
- Never uses `Random` or `Math.random`. The pepper comes from `OTP_HMAC_PEPPER` and is redacted from `OtpProperties.toString()`.
- Consistent with NIST SP 800-63B expectations for out-of-band secrets (random, short-lived, single-use) but **not a certification**.

---

### 7.6 Atomic Lua Engine (`OtpLuaScripts`, `generate_otp.lua`, `verify_otp.lua`)

**1. Purpose and responsibilities**
- Owns **every state transition** as one server-side transaction: lockout check, cooldown, both rate limits, storing the hash with TTL, resetting attempts, setting cooldown; and on verify: lock check, existence check, constant-time compare, consume on success, count and lock on failure.
- `OtpLuaScripts` loads the scripts once and runs them through `StringRedisTemplate`, parsing the string-array reply into `GenerateReply` and `VerifyReply` records.

**2. KPIs**
- **Zero** code that verifies more than once (concurrency IT and `test-lua.sh` both assert exactly one winner out of many).
- Script execution time under 1 ms at the Redis server (check with `SLOWLOG` and `INFO commandstats`).
- Zero keys without a TTL (`SCAN` audit; both tests assert this).

**3. Data flow, response time, failure impact**
- Flow: app sends `EVALSHA` with keys and arguments; Redis runs the script with no interleaving; the app receives `{status, value}`.
- Response time: 0.1 to 0.5 ms server-side, plus network.
- Failure impact: a script bug affects every request, so scripts are covered by tests and by `test-lua.sh`. Redis restart loses the script cache; Spring Data Redis transparently falls back from `EVALSHA` to `EVAL`.

**4. Technologies, advantages, limitations**
- Redis Lua (5.1 with the `bit` library) and Spring Data Redis `DefaultRedisScript`.
- Advantages: removes the TOCTOU race class entirely; one round trip per operation. Limitations: the generate script touches keys in different hash slots (the IP key), so it **does not work on Redis Cluster** without restructuring; Lua is harder to unit-test than Java; scripts block Redis while running, so they must stay tiny (they do).

**5. Scalability and performance targets**
- A Redis primary executes scripts on one thread. Design target: 5,000 verify and 2,000 generate scripts per second per primary, with large headroom since each runs in microseconds. Beyond that, shard by identifier hash with hash-tagged keys and move the IP cap to its own script.

**6. Security, reliability, compliance**
- Constant-time XOR compare inside Lua avoids a timing side channel at the comparison step (the stored value is already an HMAC the attacker cannot predict).
- Replay-proof: success deletes the OTP and the attempts counter in the same transaction as the comparison.

---

### 7.7 Redis (data store and message bus)

**1. Purpose and responsibilities**
- Sole datastore: OTP hash, attempts, cooldown, hourly counters, IP counters, lockouts, idempotency markers.
- Also the **Pub/Sub bus** for lifecycle events (`otp-events`) and the source of key-expiry notifications (`__keyevent@0__:expired`).

**2. KPIs**
- Availability of Redis (target 99.95% with a managed replica set).
- Memory used versus `maxmemory` (alert at 70%); `evicted_keys` must be 0.
- Command latency p99 under 2 ms; connected clients versus limit.
- `keys without TTL` = 0.

**3. Data flow, response time, failure impact**
- Flow: all app instances connect with Lettuce (command timeout 2 s, connect timeout 1 s).
- Failure impact: **Redis down means OTP down** (generate, verify, status return 503; fail closed). Restart without persistence would forget lockouts, letting an attacker reset a locked account; therefore `appendonly yes` is set in `docker-compose.yml`. With `volatile-ttl` or any eviction policy, Redis could drop lock keys under memory pressure; hence `noeviction`.

**4. Technologies, advantages, limitations**
- Redis 7, AOF persistence, keyspace notifications `Ex`.
- Advantages: native TTL gives expiry for free; very low latency; scripts give atomicity. Limitations: a single primary is a single point of failure unless you add replication and failover (not included in the compose file); Pub/Sub is fire-and-forget (offline subscribers miss events); expiry notifications can lag the true expiry and some managed Redis services disable them.

**5. Scalability and performance targets**
- Memory estimate: about 0.8 to 1 KB per identifier with an active code (OTP hash, attempts, cooldown and rate keys, key-name overhead). 1,000,000 simultaneously active identifiers is roughly 1 GB. Hourly counters live up to an hour, so size for unique identifiers per hour as well.
- Vertical scaling first; read replicas do not help because every path writes.

**6. Security, reliability, compliance**
- Requires a password (`requirepass`) and should use TLS in production (`REDIS_SSL=true`); bind to private networks only.
- No raw PII or plaintext OTP in keys or values. A full Redis dump reveals only HMACs, which are useless without the pepper.
- Every key has a TTL, so data retention is bounded by configuration (5 min OTPs, 1 h counters, 15 min locks), which helps with storage-limitation obligations.

---

### 7.8 Idempotency Store (`IdempotencyStore`)

**1. Purpose and responsibilities**
- Makes `POST /generate` safe to retry. The client sends an `Idempotency-Key`; the first call claims `otp:idempotency:<hash>` with `SET NX` (value `PENDING`, TTL 10 min), runs the action, then stores the JSON response.
- A retry with the same key returns the **cached response** and sends **no second SMS**; a retry while the first is still running gets `409 REQUEST_IN_PROGRESS`.
- If the action fails, the marker is deleted so the client can retry.

**2. KPIs**
- Duplicate-message rate (messages per generate with the same key) target 0.
- Idempotent-hit ratio (tells you how often clients retry).
- Share of `409 REQUEST_IN_PROGRESS` (high means slow delivery or aggressive client timeouts).

**3. Data flow, response time, failure impact**
- Flow: `SET NX` (1 round trip); on success run the action; `SET` result (1 round trip). Overhead around 2 ms.
- Failure impact: a crash after claiming but before storing leaves `PENDING` until the TTL; the client sees `409` for up to 10 minutes. The key is **scoped to purpose and identifier** (HMAC of `purpose:identifier:key`), so one caller cannot replay another recipient's cached response.

**4. Technologies, advantages, limitations**
- Redis `SET NX EX` semantics through `StringRedisTemplate`, Jackson 3 `JsonMapper`.
- Advantages: simple, cross-instance, no extra table. Limitations: not exactly-once (a crash after the Lua call but before caching can produce a second code on retry); the cached response contains `otpRefId` and a masked destination, never the OTP.

**5. Scalability and performance targets**
- One tiny key per request that supplies a key; memory is negligible and bounded by TTL.

**6. Security, reliability, compliance**
- Keys are not guessable across recipients. Cached content has no secrets.

---

### 7.9 Delivery Subsystem (`OtpDeliveryDispatcher`, `WebhookSmsOtpSender`, `WebhookEmailOtpSender`, `ConsoleLogOtpSender`)

**1. Purpose and responsibilities**
- Gets the plaintext code to the user **asynchronously** so the API never waits for a provider.
- `OtpDeliveryChannel` is the port; `supports(Channel)` lets the dispatcher pick an implementation. Webhook senders run in every profile except `local`; the console sender only in `local`.
- Webhook senders POST `{to, purpose, otp}` as JSON with Spring `RestClient`, and are wrapped by `@Retryable` (3 retries, 200 ms delay, multiplier 2, on network errors, 5xx and 429).
- The dispatcher runs each send on a **virtual-thread-per-task executor** and records the `otp.delivery` timer.

**2. KPIs**
- **Delivery success rate** = 1 minus `otp.failed{reason=delivery}` / `otp.generated`; target at least 99.5%.
- `otp.delivery` timer p95 under 1.5 s (provider dependent).
- End-to-end time from generate call to message arrival (measured with the provider's receipts) under 10 s for SMS.
- Retry rate (hidden provider instability).

**3. Data flow, response time, failure impact**
- Flow: `OtpService -> dispatcher.execute(virtual thread) -> sender.send -> HTTPS webhook`. The API response does not wait; added latency to the API call is microseconds.
- Provider latency: typically 100 ms to 2 s per call. Worst case with timeouts (connect 2 s, read 3 s) and retries is roughly 15 to 20 s on a background thread.
- Failure impact: if all retries fail, the service **logs only the exception class and the masked address**, increments `otp.failed{reason=delivery}`, and the client still saw `202`. The user must resend once the cooldown ends. Provider outage therefore degrades delivery but never blocks verification of already delivered codes.

**4. Technologies, advantages, limitations**
- Spring `RestClient`, Spring Framework 7 `@Retryable` with `@EnableResilientMethods`, Java 21 virtual threads.
- Advantages: no external retry library; a new channel is one class. Limitations: **no circuit breaker or bulkhead**; an in-memory executor means a pod crash drops in-flight sends (no outbox); retries can duplicate a message if the provider accepted it but the response was lost; there is no provider failover.

**5. Scalability and performance targets**
- Virtual threads allow thousands of concurrent in-flight sends; the real ceiling is provider rate limits. Target: sustain 500 sends/s per instance with provider throughput available.

**6. Security, reliability, compliance**
- The webhook receives the plaintext OTP: use HTTPS only, authenticate to the provider (add headers or mTLS as needed), and sign a DPA with them. **Personal data (phone, email) leaves your system here**, which is the main GDPR and data-residency touchpoint.
- Plaintext OTPs are logged only by `ConsoleLogOtpSender` in the `local` profile.

---

### 7.10 Events Subsystem (`OtpEventPublisher`, `OtpEventStream`, `OtpEvent`)

**1. Purpose and responsibilities**
- Publishes `GENERATED`, `VERIFIED`, `LOCKED` to the Redis channel `otp-events` from the service, and turns Redis key-expiry notifications for OTP keys into `EXPIRED` events.
- `@RedisListener` methods in `OtpEventStream` fan each message out to connected `SseEmitter`s (`GET /api/otp/events`, ops only).
- Events contain only `{type, purpose, otpRefId, at}`; no OTP, identifier or hash.

**2. KPIs**
- Event delivery lag (publish to SSE) p95 under 200 ms.
- Count of publish failures (warn logs) near 0.
- Active SSE subscribers (capacity signal) *(proposed)*.

**3. Data flow, response time, failure impact**
- Flow: `OtpService -> PUBLISH otp-events -> every instance's listener -> its SSE emitters`. Around 1 ms in-zone.
- Failure impact: publishing is **best effort**; a failure is logged (class name only) and never fails an OTP operation. A dropped subscriber connection just loses events (no replay). If keyspace notifications are disabled, `EXPIRED` events silently stop.

**4. Technologies, advantages, limitations**
- Spring Data Redis 4.1 `@EnableRedisListeners` / `@RedisListener`, `RedisMessageListenerContainer`, Spring MVC `SseEmitter`.
- Advantages: works across instances with no broker; PII-free by design. Limitations: Pub/Sub has no persistence, no replay and no acknowledgements; the expiry channel name hardcodes database `0`; `EXPIRED` can arrive later than the real expiry; SSE emitters time out after 30 minutes (clients should reconnect) and there is no heartbeat.

**5. Scalability and performance targets**
- Each instance holds one thread-light emitter per ops client; target at most a few dozen subscribers. For analytics volumes use a durable broker such as Kafka instead (section 15).

**6. Security, reliability, compliance**
- The stream requires the `OPS` role; the payload is safe to forward to a log pipeline.
- `otpRefId` lets operators correlate a flow without learning who the user is.

---

### 7.11 Observability (`OtpMetrics`, Actuator)

**1. Purpose and responsibilities**
- Micrometer counters `otp.generated{purpose}`, `otp.verified{purpose}`, `otp.failed{reason}` (`invalid`, `expired`, `too_many_attempts`, `locked`, `delivery`), `otp.locked`, `otp.rate_limited`, and timer `otp.delivery`.
- Actuator exposes `health`, `info`, `metrics`; liveness and readiness probes are enabled, and readiness includes the Redis health indicator.

**2. KPIs**
- Metrics freshness (scrape success 100%).
- Alert coverage: every KPI in this document maps to a query on these meters.
- Readiness flaps per day (should be 0).

**3. Data flow, response time, failure impact**
- Flow: in-memory counters updated inline (nanoseconds), scraped by your monitoring stack.
- Failure impact: if Actuator is unreachable you lose visibility, not function. Readiness failing on Redis removes the pod from the load balancer, which is the desired behaviour.

**4. Technologies, advantages, limitations**
- Micrometer, Spring Boot Actuator, health groups.
- Advantages: vendor-neutral; low-cardinality tags (purpose and reason only). Limitations: no distributed tracing or correlation IDs yet; no metric for cooldown rejections; the `/actuator/metrics` endpoint is JSON, so install a registry (for example `micrometer-registry-prometheus`) to scrape it.

**5. Scalability and performance targets**
- Negligible overhead; cardinality is bounded (4 purposes, 5 reasons).

**6. Security, reliability, compliance**
- No identifier or OTP appears in any tag or log line; only masked destinations in delivery errors. `/actuator/**` except health requires `OPS`.

---

### 7.12 Configuration (`OtpProperties`, `AppConfig`, `RedisConfig`, `ResilienceConfig`)

**1. Purpose and responsibilities**
- `OtpProperties`: validated, immutable settings for length, TTL, cooldown, max attempts, lockout, rate limits, idempotency TTL, trusted proxies, webhook URLs, pepper.
- `AppConfig`: `Clock` bean (UTC) and the virtual-thread delivery executor. `RedisConfig`: listener container and `@EnableRedisListeners`. `ResilienceConfig`: `@EnableResilientMethods`.

**2. KPIs**
- Startup success on first deploy (no config-related crash loops).
- Zero secrets in logs or `/actuator` output.

**3. Data flow, response time, failure impact**
- Flow: environment variables and YAML bind at startup. Invalid values (short pepper, non-positive limits) **fail fast** before the app serves traffic.
- Failure impact: a wrong value changes security posture (for example `otp.length`), so changes should go through review. Changing TTLs affects only new codes.

**4. Technologies, advantages, limitations**
- Spring Boot `@ConfigurationProperties` records with `@DefaultValue` and Jakarta validation.
- Advantages: type-safe, centrally documented. Limitation: values require a restart to change.

**5. Scalability and performance targets**
- No runtime cost. Keep configuration identical across instances; mismatches create inconsistent behaviour because the limits are passed to Lua per call.

**6. Security, reliability, compliance**
- Secrets (`OTP_HMAC_PEPPER`, `OPS_PASSWORD`, `REDIS_PASSWORD`) come from environment variables or a secret manager, never from the repository. `toString()` is redacted.

---

## 8. Redis Data Model

Every key has an explicit TTL. `{PURPOSE}` is one of the four enum names; `{idHash}` is the 64-character hex HMAC of the normalized identifier, so e-mail addresses and phone numbers never appear in key names, `MONITOR` output or `KEYS` listings.

| Key | Type | Content | TTL | Written by | Removed by |
|---|---|---|---|---|---|
| `otp:{PURPOSE}:{idHash}` | HASH | `hash` (HMAC of the OTP), `refId`, `createdAt`, `maxAttempts` | `otp.ttl` (300 s) | `generate_otp.lua` | successful verify, lockout, next generate, expiry |
| `otp:attempts:{PURPOSE}:{idHash}` | STRING | failed-attempt count | same as the OTP | `generate_otp.lua` (reset to 0), `verify_otp.lua` (INCR) | success, lockout, expiry |
| `otp:cooldown:{PURPOSE}:{idHash}` | STRING | `"1"` via `SET NX PX` | `otp.cooldown` (60 s) | `generate_otp.lua` | expiry |
| `otp:rl:id:{PURPOSE}:{idHash}` | STRING | requests this window | `otp.id-window` (1 h), set on first increment | `generate_otp.lua` | expiry |
| `otp:rl:ip:{clientIp}` | STRING | requests this window, **across all purposes** | `otp.ip-window` (15 min) | `generate_otp.lua` | expiry |
| `otp:lock:{PURPOSE}:{idHash}` | STRING | `"1"` | `otp.lockout` (900 s) | `verify_otp.lua` | expiry |
| `otp:idempotency:{hash}` | STRING | `PENDING` then the JSON response | `otp.idempotency-ttl` (10 min) | `IdempotencyStore` | failure rollback, expiry |
| channel `otp-events` | Pub/Sub | JSON `OtpEvent` | none (not stored) | `OtpEventPublisher` | n/a |
| channel `__keyevent@0__:expired` | Pub/Sub | expired key name | none | Redis (config `Ex`) | n/a |

Notes:
- The IP key holds the **plaintext IP address**, which is personal data under GDPR; its 15-minute TTL limits retention.
- The OTP hash is bound to `purpose:identifier:otp`, so the same digits for another purpose or person produce a different HMAC.
- Counters count **accepted** generate requests; rejected attempts do not extend a window.

### 8.1 Life cycle of one `(purpose, identifier)` pair

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> Active: generate OK (hash stored, attempts 0, cooldown set)
    Active --> Active: wrong code (attempts + 1)
    Active --> Active: resend after cooldown (code rotated, attempts reset)
    Active --> Idle: correct code (keys deleted, single use)
    Active --> Idle: TTL expires (EXPIRED event)
    Active --> Locked: attempts reach max (OTP deleted, lock set)
    Locked --> Idle: lockout TTL expires
    Locked --> Locked: verify or generate rejected
```

---

## 9. API Reference

All endpoints are under `/api/otp`. Send `X-API-VERSION: 1` (optional; `1` is the default). Request and response bodies are JSON; errors are `application/problem+json`.

| Method and path | Auth | Purpose | Success |
|---|---|---|---|
| `POST /generate` | none | Create and send a code. Optional `Idempotency-Key` header. | `202 Accepted` |
| `POST /resend` | none | Rotate and re-send. Same body as generate. | `202 Accepted` |
| `POST /verify` | none | Check and consume a code. | `200 OK` |
| `GET /status?identifier=&purpose=` | none | Non-sensitive metadata. | `200 OK` |
| `GET /events` | `OPS` Basic | SSE stream of lifecycle events. | `200` `text/event-stream` |

### 9.1 Examples

```jsonc
// POST /api/otp/generate  (and /resend)
{ "identifier": "user@example.com", "channel": "EMAIL", "purpose": "LOGIN" }
// 202
{ "otpRefId": "0f4c…", "expiresInSeconds": 300, "resendAfterSeconds": 60,
  "maskedDestination": "u***@example.com" }

// POST /api/otp/verify
{ "identifier": "user@example.com", "purpose": "LOGIN", "otp": "482917" }
// 200
{ "verified": true, "purpose": "LOGIN", "verifiedAt": "2026-12-18T10:15:30Z" }

// GET /api/otp/status?identifier=user@example.com&purpose=LOGIN
{ "active": true, "expiresInSeconds": 241, "resendAfterSeconds": 18,
  "attemptsRemaining": 4, "locked": false }

// SSE frame
event: otp
data: {"type":"VERIFIED","purpose":"LOGIN","otpRefId":"0f4c…","at":"2026-12-18T10:15:30Z"}
```

Identifier rules: an address containing `@` is an e-mail (trimmed, lowercased); anything else is a phone number, stripped of spaces, dashes and brackets, and must match E.164 (`+` followed by 8 to 15 digits). The `channel` must match the identifier type and must be configured, otherwise `CHANNEL_UNAVAILABLE`.

### 9.2 Error catalogue

```json
{ "type": "urn:otp:error:invalid", "title": "Bad Request", "status": 400,
  "detail": "The code is incorrect", "code": "INVALID", "attemptsRemaining": 3 }
```

| `code` | HTTP | `Retry-After` | Meaning | Suggested client behaviour |
|---|---|---|---|---|
| `VALIDATION_FAILED` | 400 | no | Body failed validation; `fields` lists names | Fix the request |
| `INVALID_IDENTIFIER` | 400 | no | Not an e-mail or E.164 number | Fix input |
| `CHANNEL_UNAVAILABLE` | 400 | no | Channel does not fit the identifier or is not configured | Switch channel |
| `INVALID` | 400 | no | Wrong code; `attemptsRemaining` given | Let the user retry |
| `EXPIRED` | 400 | no | No active code (expired or already used) | Offer resend |
| `COOLDOWN` | 429 | yes | Resend too soon | Disable the button until the time passes |
| `RATE_LIMITED` | 429 | yes | Hourly identifier cap or IP cap hit | Back off |
| `TOO_MANY_ATTEMPTS` | 429 | yes | This wrong code triggered the lockout | Show lockout message |
| `LOCKED` | 423 | yes | Locked out | Wait |
| `REQUEST_IN_PROGRESS` | 409 | no | Same `Idempotency-Key` still running | Retry shortly |
| `STORE_UNAVAILABLE` | 503 | 5 s | Redis unreachable or timed out | Retry with backoff |
| (unsupported version) | 400 | no | `X-API-VERSION` is not `1` | Use `1` |

---

## 10. End-to-End Workflow

### 10.1 The big picture

```mermaid
flowchart LR
    A["User starts login or signup"] --> B["Client calls POST generate"]
    B --> C{"Accepted?"}
    C -->|"429 or 423"| W["Show wait time from Retry-After"]
    C -->|"202"| D["Service stores HMAC in Redis and queues delivery"]
    D --> E["Provider sends SMS or e-mail"]
    E --> F["User types the code"]
    F --> G["Client calls POST verify"]
    G --> H{"Result"}
    H -->|"200 verified"| I["Client grants access or continues the flow"]
    H -->|"400 INVALID"| F
    H -->|"400 EXPIRED"| R["Client calls POST resend"]
    H -->|"429 or 423 lockout"| W
    R --> D
```

The OTP service only answers "did this person prove they received a code for this purpose?". The **client application** decides what that proof unlocks (a session, a password reset, a payment).

### 10.2 Generate

```mermaid
sequenceDiagram
    participant C as Client
    participant API as OtpController
    participant S as OtpService
    participant R as Redis
    participant D as Dispatcher
    participant P as Provider
    C->>API: POST generate (identifier, channel, purpose, Idempotency-Key)
    API->>API: validate body and resolve client IP
    API->>S: issue(...)
    S->>S: normalize identifier, check channel is supported
    opt Idempotency-Key present
        S->>R: SET otp:idempotency NX PENDING
        R-->>S: claimed (or cached response returned here)
    end
    S->>S: SecureRandom code, HMAC hash, refId
    S->>R: EVAL generate_otp.lua
    R-->>S: OK, or COOLDOWN, RATE_LIMITED, LOCKED with wait time
    S->>R: PUBLISH otp-events GENERATED
    S-)D: dispatch(identifier, purpose, plaintext code)
    S-->>API: Issued (refId, TTLs, masked destination)
    API-->>C: 202 Accepted
    D->>P: POST webhook (retry up to 3 times)
    P-->>D: 2xx
```

Step by step:

1. **Validate.** Bean Validation checks the DTO; API version is checked.
2. **Resolve IP.** `ClientIpResolver` picks the caller IP (trusting `X-Forwarded-For` only from configured proxies).
3. **Normalize.** `Identifier.parse` trims and lowercases e-mail or converts a phone to E.164. Bad input becomes `INVALID_IDENTIFIER`.
4. **Check channel.** The channel must match the identifier and a sender must support it.
5. **Idempotency (optional).** If a key was sent, the first call claims it; a replay returns the stored `Issued` without doing anything else.
6. **Create the code.** `OtpGenerator` draws 6 digits; `OtpHasher` computes the HMAC; a random `refId` is created.
7. **Atomic Lua.** Lock, cooldown, hourly cap and IP cap are checked; if all pass, counters increment, the hash is stored with TTL, attempts reset to 0 and the cooldown is set. Any rejection becomes the matching `OtpException` with a retry time.
8. **Event and metric.** `GENERATED` is published (best effort) and `otp.generated` incremented.
9. **Dispatch.** The plaintext code goes to a virtual thread that calls the provider; the API does not wait.
10. **Respond.** `202` with `otpRefId`, `expiresInSeconds`, `resendAfterSeconds`, `maskedDestination`.

### 10.3 Verify

```mermaid
sequenceDiagram
    participant C as Client
    participant API as OtpController
    participant S as OtpService
    participant R as Redis
    C->>API: POST verify (identifier, purpose, otp)
    API->>S: verify(...)
    S->>S: normalize, HMAC(purpose:identifier:otp)
    S->>R: EVAL verify_otp.lua
    alt match
        R-->>S: VERIFIED (OTP and attempts deleted)
        S->>R: PUBLISH VERIFIED
        S-->>C: 200 verified true
    else wrong, attempts left
        R-->>S: INVALID, attempts remaining
        S-->>C: 400 INVALID with attemptsRemaining
    else wrong, limit reached
        R-->>S: TOO_MANY_ATTEMPTS (OTP deleted, lock set)
        S->>R: PUBLISH LOCKED
        S-->>C: 429 plus Retry-After
    else no OTP key
        R-->>S: EXPIRED
        S-->>C: 400 EXPIRED
    else locked
        R-->>S: LOCKED
        S-->>C: 423 plus Retry-After
    end
```

A successful verify deletes the code in the same atomic step as the comparison. A second verify (or a parallel one) therefore sees `EXPIRED`.

### 10.4 Resend

`POST /resend` runs the **same** path as generate, without an idempotency key. The script rejects it with `COOLDOWN` while the cooldown key lives. After that it **overwrites** the hash (the previous code dies immediately), resets attempts, restarts the TTL and sets a new cooldown. The hourly identifier cap and the IP cap still apply. The delivery is asynchronous exactly as in generate.

### 10.5 Status polling

`GET /status` reads `PTTL` of the OTP, cooldown and lock keys plus the attempts counter. Use it for UI countdowns ("resend in 18 s"). The reads are not atomic with each other, so treat the numbers as a snapshot, never as a decision input.

### 10.6 Expiry, lockout and events

- **Expiry:** Redis deletes the OTP key at TTL. If keyspace notifications are on, the expiry message becomes an `EXPIRED` SSE event (matched by a regex for OTP key names).
- **Lockout:** the verify that reaches `maxAttempts` deletes the OTP, sets `otp:lock:*` for 15 minutes and emits `LOCKED`. While locked, **both verify and generate are refused** for that purpose and identifier.
- **Events:** operators connect to `/api/otp/events` and see `GENERATED`, `VERIFIED`, `EXPIRED`, `LOCKED`, all PII-free.

### 10.7 Curl scenarios

```bash
B=http://localhost:8080/api/otp; J='Content-Type: application/json'; V='X-API-VERSION: 1'
REQ='{"identifier":"user@example.com","channel":"EMAIL","purpose":"LOGIN"}'

# Happy path (read the code from the app log in the local profile)
curl -i $B/generate -H "$J" -H "$V" -H 'Idempotency-Key: req-1' -d "$REQ"
curl -i $B/verify   -H "$J" -H "$V" -d '{"identifier":"user@example.com","purpose":"LOGIN","otp":"PUT_CODE_HERE"}'

# Idempotent retry: same key again returns the same otpRefId and sends no second message
curl -i $B/generate -H "$J" -H "$V" -H 'Idempotency-Key: req-1' -d "$REQ"

# Resend cooldown: wait 60 s after generate; the first call returns 202, the immediate second returns 429 with Retry-After
curl -i $B/resend -H "$J" -H "$V" -d "$REQ"
curl -i $B/resend -H "$J" -H "$V" -d "$REQ"

# Wrong-code lockout: four 400s, then 429 (lockout triggered), then 423
for i in 1 2 3 4 5 6; do curl -s -o /dev/null -w '%{http_code}\n' $B/verify -H "$J" -H "$V" \
  -d '{"identifier":"user@example.com","purpose":"LOGIN","otp":"000000"}'; done

# TTL expiry (different purpose so it is not locked)
curl -s $B/generate -H "$J" -H "$V" -d '{"identifier":"user@example.com","channel":"EMAIL","purpose":"SIGNUP"}'
sleep 301
curl -i $B/verify -H "$J" -H "$V" -d '{"identifier":"user@example.com","purpose":"SIGNUP","otp":"000000"}'   # EXPIRED

# Status polling and live events
curl -s "$B/status?identifier=user@example.com&purpose=LOGIN" -H "$V"
curl -N -u ops:local-ops $B/events -H "$V"
```

### 10.8 Timeline of one realistic session (default settings)

| Time | Event | Redis effect |
|---|---|---|
| 00:00 | Client `generate` | OTP hash (TTL 300 s), attempts `0`, cooldown (60 s), id counter `1`, IP counter `+1` |
| 00:02 | Provider delivers SMS | none |
| 00:10 | User types a wrong code | attempts `1`, response `INVALID`, 4 attempts left |
| 00:20 | Client calls `resend` | `COOLDOWN` 429, `Retry-After: 40` |
| 01:05 | Client calls `resend` | code rotated, attempts `0`, new cooldown, id counter `2` |
| 01:20 | User types the new code | `VERIFIED`; OTP and attempts deleted |
| 01:25 | Anyone replays the old or new code | `EXPIRED` |

### 10.9 Failure scenarios

| Scenario | What happens | User impact |
|---|---|---|
| Redis down or slow | `DataAccessException` becomes `503` with `Retry-After: 5`; readiness fails and the pod leaves the load balancer | Cannot request or verify codes |
| Provider returns 5xx or times out | Up to 3 retries with 200 ms, 400 ms, 800 ms; then `otp.failed{reason=delivery}` and a masked error log | `202` was returned but nothing arrives; user waits out the cooldown and resends |
| App crashes after Lua, before dispatch | Valid code stored but never sent | Same as above |
| Client retries generate with the same key | Cached `Issued` returned, no new send | None |
| Client retries without a key | Second call gets `COOLDOWN` | Wait |
| Two requests verify the same code at once | Exactly one gets `VERIFIED` | Second sees `EXPIRED` |
| Attacker guesses codes | Lock after 5 wrong; 15-minute lock; hourly cap limits new codes | Legitimate user also locked for that purpose |
| Redis restarts with AOF | Locks and counters survive | None |
| Keyspace notifications disabled | No `EXPIRED` events | Ops dashboards miss expiries only |
| Pepper rotated | Old OTPs and key names no longer match | Pending users must request a new code |

---

## 11. Design Patterns Used

### 11.1 Java and object-oriented design patterns

| Pattern | Where in the code | Why it is used |
|---|---|---|
| **Strategy** | `OtpDeliveryChannel` with `WebhookSmsOtpSender`, `WebhookEmailOtpSender`, `ConsoleLogOtpSender` | Swap delivery behaviour by channel or profile without touching `OtpService`. |
| **Facade** | `OtpService` (and `OtpDeliveryDispatcher` for senders) | One simple entry point hides Redis scripts, crypto, idempotency, events and delivery. |
| **Dependency Injection / Inversion of Control** | Constructor injection in every bean | Testability (mocks via `@MockitoBean`) and loose coupling. |
| **Static Factory Method** | `Identifier.parse`, `OtpKeys.of` | Named, validating constructors; invalid objects cannot exist. |
| **Value Object / Immutable Data Transfer Object** | Java `record`s: `Identifier`, `OtpKeys`, `Issued`, `OtpEvent`, `GenerateRequest`, `OtpProperties` | Thread-safe, equality by value, no setters. |
| **Proxy (AOP)** | `@Retryable` on the senders; Spring Security filter chain; Spring-managed beans | Cross-cutting retry and security added without changing method bodies. |
| **Chain of Responsibility** | Spring Security `SecurityFilterChain` | Each filter handles one concern (basic auth, authorization, exception translation). |
| **Observer / Publish-Subscribe** | `OtpEventPublisher` to Redis channel to `@RedisListener` to `SseEmitter` subscribers | Decouples producers of lifecycle events from consumers. |
| **Template Method** | `GlobalExceptionHandler` overriding `ResponseEntityExceptionHandler.handleMethodArgumentNotValid` | Customize one step of a framework-defined algorithm. |
| **Exception Translation** | `OtpException` and `ErrorCode` mapped to `ProblemDetail`; `DataAccessException` mapped to 503 | Technology exceptions never leak across layers. |
| **Executor / Thread-per-task** | `otpDeliveryExecutor` (virtual threads) | Fire-and-forget delivery without pool sizing. |
| **Singleton (container-managed)** | All `@Component`/`@Service` beans, `Clock` | One shared stateless instance per bean. |
| **Hexagonal (Ports and Adapters)** | `OtpDeliveryChannel` is the port; webhook and console senders are adapters; `domain` has no framework imports | Business core independent of transport and vendors. |
| **Externalized Configuration / Fail-Fast Validation** | `@ConfigurationProperties` + Jakarta validation | Invalid configuration stops startup. |
| **Null-safety contract** | JSpecify `@NullMarked` in every `package-info.java`, `@Nullable` on optional values | Compile-time null discipline. |

Modern Java features in use: records, exhaustive `switch` expressions, `HexFormat`, virtual threads, text blocks in tests, `try`-with-resources executors in tests.

SOLID in practice: **S** each class has one job (generator, hasher, scripts, dispatcher); **O** add a channel by adding a class; **L** all senders are substitutable; **I** `OtpDeliveryChannel` has two methods; **D** `OtpService` depends on abstractions it can mock.

### 11.2 Microservice and distributed-systems patterns

| Pattern | Status | Where and how |
|---|---|---|
| **Single responsibility service / bounded context** | Used | The service does OTP only; identity and sessions stay with the caller. |
| **Database per service** | Used | The service exclusively owns its Redis keyspace. |
| **Stateless service** | Used | All state in Redis; any instance can serve any request. |
| **Horizontal scaling behind a load balancer** | Used | Design assumption; no sticky sessions. |
| **API versioning** | Used | Native `version = "1"` with `X-API-VERSION`. |
| **Idempotent receiver / idempotency key** | Used | `IdempotencyStore` with `SET NX` and cached response. |
| **Rate limiting / throttling** | Used | Per-identifier hourly cap, per-IP window, resend cooldown, lockout (in Lua). |
| **Atomic operation / server-side transaction** | Used | Lua scripts remove race conditions without distributed locks. |
| **Time-to-live state (expiring data)** | Used | Every key has a TTL. |
| **Asynchronous non-blocking delivery (fire-and-forget)** | Used | Virtual-thread dispatcher; API returns `202`. |
| **Retry with backoff** | Used | `@Retryable` on webhook senders. |
| **Fail fast / fail closed** | Used | Redis errors give 503; invalid config stops startup; nobody verifies without Redis. |
| **Event notification (Pub/Sub)** | Used | `otp-events` and key-expiry notifications to SSE. |
| **Health check API** | Used | Actuator liveness and readiness (readiness includes Redis). |
| **Externalized configuration** | Used | Environment variables and validated properties. |
| **Metrics / observability** | Used | Micrometer counters and timer. |
| **Problem Details for APIs (RFC 9457)** | Used | Uniform error contract. |
| **Gateway offloading (TLS, WAF, auth)** | Expected outside | Run behind an API gateway or ingress. |
| **Circuit breaker** | Not implemented | Recommended around the provider call (Resilience4j or Framework 7 concurrency limits). |
| **Bulkhead** | Not implemented | Virtual threads are unbounded; add a semaphore per provider. |
| **Transactional outbox** | Not implemented | Needed if delivery must survive a crash between Redis write and send. |
| **Distributed tracing and correlation IDs** | Not implemented | Add Micrometer Tracing with OpenTelemetry. |
| **Saga / CQRS / event sourcing** | Not applicable | No multi-service transactions or long-lived workflows. |

---

## 12. Security, Reliability and Compliance (Cross-Cutting)

### 12.1 Threat model (STRIDE-oriented)

| Threat | Mitigation in this service | Residual risk |
|---|---|---|
| **Guessing the code** (brute force) | 5 attempts per code, 15-minute lockout, 5 codes per hour per identifier; 6 digits | A determined attacker still gets about 20 guesses per hour per identifier (4 wrong guesses per code x 5 codes, since resend resets attempts); raise code length or lower caps for high-value purposes |
| **Replay of a used code** | Consume on success inside the Lua transaction | None observed in tests |
| **Race (double-spend)** | Single atomic script | None |
| **Redis data theft** | Only HMACs stored; key names hashed with the pepper | IP keys are plaintext; pepper compromise plus dump allows offline guessing of 10^6 codes |
| **Timing attack** | Constant-time compare in Lua and Java | Network jitter dominates anyway |
| **User enumeration** | No user directory; uniform responses | `status` reveals whether a code is active for an identifier (see 15) |
| **Denial of service by lockout** | Lock is per purpose and identifier | Anyone knowing an identifier can lock it |
| **SMS or e-mail bombing** | Cooldown, hourly cap, IP cap | Distributed attackers bypass the IP cap; put a CAPTCHA or caller authentication in front |
| **Log or response leakage** | Masked identifiers, field-name-only validation errors, fixed error text, class-name-only exception logs | Provider and gateway logs are outside this service |
| **Spoofed client IP** | `X-Forwarded-For` honored only from trusted proxies | Misconfiguring `otp.trusted-proxies` |
| **Ops endpoint abuse** | Role-protected, default-deny | Single shared Basic credential |
| **Supply chain** | Spring Boot BOM versions; wrapper checks | Run dependency scanning in CI |

### 12.2 Reliability posture

- Stateless tier plus a single stateful dependency; run Redis with replication and automatic failover (Sentinel or a managed service) for production. The compose file runs a single node for development.
- `noeviction` guarantees limits are never silently dropped; writes fail loudly instead.
- Time-outs everywhere: Redis 2 s/1 s, HTTP 2 s/3 s, SSE 30 min.
- Graceful degradation is **partial**: provider failure degrades sending only; Redis failure stops everything.

### 12.3 Compliance mapping (supports, not certifies)

| Framework | Relevant alignment | Your responsibility |
|---|---|---|
| **NIST SP 800-63B** | Random, short-lived, single-use out-of-band secrets; attempt limiting. Note that NIST treats SMS as a *restricted* authenticator. | Choose the assurance level and channel; assess SMS risk |
| **OWASP ASVS / API Security Top 10** | Rate limiting, secure defaults, no sensitive data in logs, access control on admin endpoints | Add caller authentication and WAF |
| **GDPR** | Data minimization (hashes only), bounded retention through TTLs, masked logs | DPA with the SMS/e-mail provider, lawful basis, data-residency, document the IP-address processing |
| **PSD2 / strong customer authentication** | An OTP can serve as a possession factor in some flows | Legal review per jurisdiction and transaction type |
| **PCI DSS, HIPAA, SOC 2** | Not claimed | Out of scope unless you design controls around the service |

---

## 13. Configuration, Deployment and Operations

### 13.1 Properties (all under `otp.*`)

| Property | Default | Meaning |
|---|---|---|
| `pepper` (`OTP_HMAC_PEPPER`) | **required, 32+ chars** | HMAC secret for OTPs and identifier hashes |
| `length` | 6 | Digits (4 to 10) |
| `ttl` | 300s | Code lifetime |
| `cooldown` | 60s | Minimum gap between sends |
| `max-attempts` | 5 | Wrong guesses per code before lock |
| `lockout` | 900s | Lock duration |
| `id-limit` / `id-window` | 5 / 1h | Sends per identifier and purpose |
| `ip-limit` / `ip-window` | 20 / 15m | Sends per client IP |
| `idempotency-ttl` | 10m | How long a response is replayable |
| `trusted-proxies` (`OTP_TRUSTED_PROXIES`) | empty | Peers allowed to set `X-Forwarded-For` |
| `sms-webhook-url` / `email-webhook-url` | empty | Provider endpoints; a blank value disables that channel |

Other environment variables: `REDIS_HOST`, `REDIS_PORT`, `REDIS_PASSWORD`, `REDIS_SSL`, `OPS_USER`, `OPS_PASSWORD` (required), `SPRING_PROFILES_ACTIVE`.

### 13.2 Recommended Redis settings

```text
appendonly yes
maxmemory 256mb            # size to your active-identifier estimate
maxmemory-policy noeviction
notify-keyspace-events Ex  # only if you want EXPIRED events
requirepass <secret>       # plus TLS and private networking
```

### 13.3 Kubernetes hints

```yaml
livenessProbe:  { httpGet: { path: /actuator/health/liveness,  port: 8080 } }
readinessProbe: { httpGet: { path: /actuator/health/readiness, port: 8080 } }
```

Run at least two replicas, set `otp.trusted-proxies` to the ingress addresses, inject secrets from a secret store, and use a PodDisruptionBudget.

### 13.4 Runbook cheat sheet

| Symptom | Check | Action |
|---|---|---|
| Many `503` | Redis health, latency, memory | Fail over or scale Redis |
| `otp.failed{reason=delivery}` rising | Provider status, logs for exception class | Fail over provider, raise timeouts |
| Spike in `429` | IP distribution, client retry bugs | Fix client; adjust limits |
| Users report no SMS but API says `202` | Delivery metric and provider dashboard | Resend after cooldown |
| Memory growth | `DBSIZE`, `INFO memory`, keys without TTL | Look for a client sending unique identifiers at high rate |

---

## 14. Testing Strategy

| Level | Class | What it proves |
|---|---|---|
| Unit | `OtpCoreTest` | Code length, leading zeros, uniform first digit; HMAC stable, purpose-bound and never contains the OTP; identifier normalization and masking; `verifiedAt` comes from the injected `Clock` |
| Slice (MVC) | `OtpControllerTest` | `202` happy path, validation `ProblemDetail`, `429` with `Retry-After`, unsupported API version, ops-role protection of `/events` |
| Integration (Testcontainers `redis:7-alpine`) | `OtpRedisIT` | Real TTL expiry (2 s), cooldown reject then accept and rotation, single use, **32 concurrent verifiers yield exactly one success**, lockout then automatic unlock, purpose isolation, every key has a TTL |
| Script smoke test | `test-lua.sh` | 13 checks against a plain Redis, including 200 parallel verifies with one winner |

Notes:
- Expiry is owned by Redis, so it is tested end to end in the integration test rather than with a fake clock.
- **In the GitHub copy of this repository, `OtpControllerTest` and `OtpRedisIT` carry `@Disabled`.** Remove those two lines once Docker and the Maven build work on your machine; otherwise those suites do not run and the guarantees above are unverified.
- Suggested additions: `ClientIpResolver` unit tests, a mock-server test of the webhook retry, and a load test (k6 or Gatling) to replace the targets in this document with measurements.

---

## 15. Known Limitations and Roadmap

| Area | Limitation | Suggested improvement |
|---|---|---|
| Delivery | No circuit breaker, bulkhead, outbox or provider failover; duplicates possible on retry | Resilience4j plus an outbox (Redis Stream or Kafka) and a second provider |
| Clustering | The IP key breaks Redis Cluster single-slot scripts | Separate IP script, hash-tag the identifier keys |
| Abuse | Public endpoints have no caller auth; anyone can lock or probe an identifier; `/status` reveals active-code presence | API keys or JWT for callers, CAPTCHA, make `status` authenticated |
| Brute-force bound | Resend resets attempts (about 20 guesses per hour per identifier) | Do not reset attempts on rotation, or cap total attempts per hour |
| Observability | No tracing, no metric for cooldown rejections, no Prometheus registry in the POM | Add Micrometer Tracing and the Prometheus registry |
| Events | Pub/Sub has no replay; `EXPIRED` depends on keyspace notifications | Durable stream for audit trails |
| Secrets | Single static pepper | Versioned peppers with dual verification during rotation |
| Auth for ops | Shared HTTP Basic | OIDC or mTLS |
| Features | No TOTP mode, no WebSocket countdown, no i18n message templates | Add as separate adapters |
| Testing | Two suites disabled in the repo; no load test | Re-enable; add performance tests |

---

## 16. Repository Layout

```text
otp-service/
├── pom.xml                         Spring Boot 4.2.0 parent and modular starters
├── Dockerfile                      multi-stage build, Temurin 21 JRE, non-root user
├── docker-compose.yml              Redis (AOF, noeviction, keyspace events, healthcheck) + optional app
├── mvnw / mvnw.cmd / .mvn/         Maven Wrapper
├── test-lua.sh                     Redis-only smoke test of both scripts
└── src
    ├── main
    │   ├── java/com/example/otp
    │   │   ├── OtpServiceApplication.java
    │   │   ├── api/            OtpController, GenerateRequest, VerifyRequest, VerifyResponse, GlobalExceptionHandler
    │   │   ├── config/         OtpProperties, AppConfig, RedisConfig, ResilienceConfig, SecurityConfig
    │   │   ├── domain/         Purpose, Channel, Identifier, ErrorCode, OtpException
    │   │   ├── service/        OtpService, OtpGenerator, OtpHasher, OtpKeys, OtpLuaScripts, IdempotencyStore, ClientIpResolver
    │   │   ├── delivery/       OtpDeliveryChannel, OtpDeliveryDispatcher, Webhook{Sms,Email}OtpSender, ConsoleLogOtpSender
    │   │   ├── events/         OtpEvent, OtpEventPublisher, OtpEventStream
    │   │   └── observability/  OtpMetrics
    │   └── resources
    │       ├── application.yml, application-local.yml
    │       └── lua/            generate_otp.lua, verify_otp.lua
    └── test/java/com/example/otp   OtpCoreTest, OtpControllerTest, OtpRedisIT
```

Every package has a `package-info.java` declaring `@NullMarked` (JSpecify).
