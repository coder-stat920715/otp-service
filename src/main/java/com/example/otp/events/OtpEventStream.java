package com.example.otp.events;

import com.example.otp.domain.Purpose;
import java.io.IOException;
import java.time.Clock;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.data.redis.annotation.RedisListener;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.json.JsonMapper;

@Component
public class OtpEventStream {
    private static final Pattern OTP_KEY =
            Pattern.compile("^otp:(LOGIN|SIGNUP|PASSWORD_RESET|TRANSACTION):[0-9a-f]{64}$");
    private final Set<SseEmitter> emitters = ConcurrentHashMap.newKeySet();
    private final JsonMapper json;
    private final Clock clock;

    public OtpEventStream(JsonMapper json, Clock clock) {
        this.json = json;
        this.clock = clock;
    }

    public SseEmitter subscribe() {
        var emitter = new SseEmitter(30 * 60_000L);
        emitters.add(emitter);
        emitter.onCompletion(() -> emitters.remove(emitter));
        emitter.onTimeout(emitter::complete);
        emitter.onError(e -> emitters.remove(emitter));
        return emitter;
    }

    @RedisListener("otp-events")
    void onEvent(String payload) { broadcast(payload); }

    @RedisListener("__keyevent@0__:expired")
    void onExpired(String key) {
        Matcher m = OTP_KEY.matcher(key);
        if (m.matches()) {
            broadcast(json.writeValueAsString(new OtpEvent(
                    OtpEvent.Type.EXPIRED, Purpose.valueOf(m.group(1)), null, clock.instant())));
        }
    }

    private void broadcast(String payload) {
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event().name("otp").data(payload));
            } catch (IOException | IllegalStateException e) {
                emitters.remove(emitter);
            }
        }
    }
}
