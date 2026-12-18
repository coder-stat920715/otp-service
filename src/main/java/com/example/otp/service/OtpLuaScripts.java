package com.example.otp.service;

import com.example.otp.config.OtpProperties;
import java.time.Duration;
import java.util.List;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
public class OtpLuaScripts {
    public record GenerateReply(String status, long retryAfterMs) {}
    public record VerifyReply(String status, long value, String refId) {}

    private final StringRedisTemplate redis;
    private final OtpProperties props;
    private final DefaultRedisScript<List> generate = script("lua/generate_otp.lua");
    private final DefaultRedisScript<List> verify = script("lua/verify_otp.lua");

    public OtpLuaScripts(StringRedisTemplate redis, OtpProperties props) {
        this.redis = redis;
        this.props = props;
    }

    public GenerateReply generate(OtpKeys k, String clientIp, String otpHash, String refId, String createdAt) {
        List<?> r = redis.execute(generate,
                List.of(k.otp(), k.attempts(), k.cooldown(), k.idRate(), k.lock(), "otp:rl:ip:" + clientIp),
                otpHash, refId, createdAt, Integer.toString(props.maxAttempts()),
                ms(props.ttl()), ms(props.cooldown()),
                Integer.toString(props.idLimit()), ms(props.idWindow()),
                Integer.toString(props.ipLimit()), ms(props.ipWindow()));
        return new GenerateReply((String) r.get(0), Long.parseLong((String) r.get(1)));
    }

    public VerifyReply verify(OtpKeys k, String submittedHash) {
        List<?> r = redis.execute(verify, List.of(k.otp(), k.attempts(), k.lock()),
                submittedHash, ms(props.lockout()));
        return new VerifyReply((String) r.get(0), Long.parseLong((String) r.get(1)), (String) r.get(2));
    }

    private static String ms(Duration d) { return Long.toString(d.toMillis()); }

    private static DefaultRedisScript<List> script(String path) {
        var s = new DefaultRedisScript<List>();
        s.setLocation(new ClassPathResource(path));
        s.setResultType(List.class);
        return s;
    }
}
