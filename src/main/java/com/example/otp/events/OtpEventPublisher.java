package com.example.otp.events;

import com.example.otp.domain.Purpose;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
public class OtpEventPublisher {
    private static final Logger log = LoggerFactory.getLogger(OtpEventPublisher.class);
    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final Clock clock;

    public OtpEventPublisher(StringRedisTemplate redis, JsonMapper json, Clock clock) {
        this.redis = redis;
        this.json = json;
        this.clock = clock;
    }

    /** Best effort: an event failure must never fail an OTP operation. */
    public void publish(OtpEvent.Type type, Purpose purpose, String refId) {
        try {
            redis.convertAndSend("otp-events",
                    json.writeValueAsString(new OtpEvent(type, purpose, refId, clock.instant())));
        } catch (RuntimeException e) {
            log.warn("Could not publish {} event: {}", type, e.getClass().getSimpleName());
        }
    }
}
