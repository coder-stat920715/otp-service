package com.example.otp.service;

import com.example.otp.config.OtpProperties;
import com.example.otp.domain.ErrorCode;
import com.example.otp.domain.OtpException;
import java.util.function.Supplier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
public class IdempotencyStore {
    private static final String PENDING = "PENDING";
    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final OtpProperties props;

    public IdempotencyStore(StringRedisTemplate redis, JsonMapper json, OtpProperties props) {
        this.redis = redis;
        this.json = json;
        this.props = props;
    }

    public <T> T execute(String keyHash, Class<T> type, Supplier<T> action) {
        String key = "otp:idempotency:" + keyHash;
        if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key, PENDING, props.idempotencyTtl()))) {
            String cached = redis.opsForValue().get(key);
            if (cached == null || PENDING.equals(cached)) {
                throw new OtpException(ErrorCode.REQUEST_IN_PROGRESS);
            }
            return json.readValue(cached, type);
        }
        try {
            T result = action.get();
            redis.opsForValue().set(key, json.writeValueAsString(result), props.idempotencyTtl());
            return result;
        } catch (RuntimeException e) {
            redis.delete(key);
            throw e;
        }
    }
}
