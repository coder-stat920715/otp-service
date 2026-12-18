package com.example.otp.service;

import com.example.otp.config.OtpProperties;
import com.example.otp.delivery.OtpDeliveryDispatcher;
import com.example.otp.domain.Channel;
import com.example.otp.domain.ErrorCode;
import com.example.otp.domain.Identifier;
import com.example.otp.domain.OtpException;
import com.example.otp.domain.Purpose;
import com.example.otp.events.OtpEvent;
import com.example.otp.events.OtpEventPublisher;
import com.example.otp.observability.OtpMetrics;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class OtpService {
    public record Issued(String otpRefId, long expiresInSeconds, long resendAfterSeconds, String maskedDestination) {}
    public record Verified(Purpose purpose, Instant verifiedAt) {}
    public record Status(boolean active, long expiresInSeconds, long resendAfterSeconds,
                         int attemptsRemaining, boolean locked) {}

    private final OtpGenerator generator;
    private final OtpHasher hasher;
    private final OtpLuaScripts scripts;
    private final IdempotencyStore idempotency;
    private final OtpDeliveryDispatcher delivery;
    private final OtpEventPublisher events;
    private final OtpMetrics metrics;
    private final StringRedisTemplate redis;
    private final OtpProperties props;
    private final Clock clock;

    public OtpService(OtpGenerator generator, OtpHasher hasher, OtpLuaScripts scripts,
                      IdempotencyStore idempotency, OtpDeliveryDispatcher delivery, OtpEventPublisher events,
                      OtpMetrics metrics, StringRedisTemplate redis, OtpProperties props, Clock clock) {
        this.generator = generator;
        this.hasher = hasher;
        this.scripts = scripts;
        this.idempotency = idempotency;
        this.delivery = delivery;
        this.events = events;
        this.metrics = metrics;
        this.redis = redis;
        this.props = props;
        this.clock = clock;
    }

    public Issued issue(String rawIdentifier, Channel channel, Purpose purpose, String clientIp,
                        @Nullable String idempotencyKey) {
        Identifier id = Identifier.parse(rawIdentifier);
        if (id.channel() != channel || !delivery.supports(channel)) {
            throw new OtpException(ErrorCode.CHANNEL_UNAVAILABLE);
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return doIssue(id, purpose, clientIp);
        }
        // Scoped to the recipient, so one caller's key cannot replay another's response.
        String scope = hasher.hashIdentifier(purpose + ":" + id.value() + ":" + idempotencyKey);
        return idempotency.execute(scope, Issued.class, () -> doIssue(id, purpose, clientIp));
    }

    private Issued doIssue(Identifier id, Purpose purpose, String clientIp) {
        String otp = generator.generate();
        String refId = UUID.randomUUID().toString();
        var reply = scripts.generate(keys(purpose, id), clientIp,
                hasher.hashOtp(purpose, id.value(), otp), refId, clock.instant().toString());
        switch (reply.status()) {
            case "OK" -> { }
            case "COOLDOWN" -> throw rejected(ErrorCode.COOLDOWN, reply.retryAfterMs());
            case "RATE_LIMITED" -> {
                metrics.rateLimited();
                throw rejected(ErrorCode.RATE_LIMITED, reply.retryAfterMs());
            }
            case "LOCKED" -> throw rejected(ErrorCode.LOCKED, reply.retryAfterMs());
            default -> throw new IllegalStateException("Unexpected status " + reply.status());
        }
        metrics.generated(purpose);
        events.publish(OtpEvent.Type.GENERATED, purpose, refId);
        delivery.dispatch(id, purpose, otp);
        return new Issued(refId, seconds(props.ttl().toMillis()), seconds(props.cooldown().toMillis()), id.masked());
    }

    public Verified verify(String rawIdentifier, Purpose purpose, String otp) {
        Identifier id = Identifier.parse(rawIdentifier);
        var reply = scripts.verify(keys(purpose, id), hasher.hashOtp(purpose, id.value(), otp));
        switch (reply.status()) {
            case "VERIFIED" -> {
                metrics.verified(purpose);
                events.publish(OtpEvent.Type.VERIFIED, purpose, reply.refId());
                return new Verified(purpose, clock.instant());
            }
            case "INVALID" -> {
                metrics.failed("invalid");
                throw new OtpException(ErrorCode.INVALID, null, (int) reply.value());
            }
            case "EXPIRED" -> {
                metrics.failed("expired");
                throw new OtpException(ErrorCode.EXPIRED);
            }
            case "TOO_MANY_ATTEMPTS" -> {
                metrics.failed("too_many_attempts");
                metrics.locked();
                events.publish(OtpEvent.Type.LOCKED, purpose, reply.refId());
                throw new OtpException(ErrorCode.TOO_MANY_ATTEMPTS, seconds(reply.value()), 0);
            }
            case "LOCKED" -> {
                metrics.failed("locked");
                throw rejected(ErrorCode.LOCKED, reply.value());
            }
            default -> throw new IllegalStateException("Unexpected status " + reply.status());
        }
    }

    public Status status(String rawIdentifier, Purpose purpose) {
        OtpKeys k = keys(purpose, Identifier.parse(rawIdentifier));
        long ttl = pttl(k.otp());
        boolean active = ttl > 0;
        int remaining = 0;
        if (active) {
            Object max = redis.opsForHash().get(k.otp(), "maxAttempts");
            String used = redis.opsForValue().get(k.attempts());
            if (max != null) {
                remaining = Math.max(0, Integer.parseInt((String) max) - (used == null ? 0 : Integer.parseInt(used)));
            }
        }
        return new Status(active, seconds(ttl), seconds(pttl(k.cooldown())), remaining, pttl(k.lock()) > 0);
    }

    private long pttl(String key) {
        Long v = redis.getExpire(key, TimeUnit.MILLISECONDS);
        return v == null ? 0 : Math.max(v, 0);
    }

    private OtpKeys keys(Purpose purpose, Identifier id) {
        return OtpKeys.of(purpose, hasher.hashIdentifier(id.value()));
    }

    private static OtpException rejected(ErrorCode code, long retryAfterMs) {
        return new OtpException(code, seconds(retryAfterMs), null);
    }

    static long seconds(long millis) { return (millis + 999) / 1000; }
}
