package com.example.otp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.otp.config.OtpProperties;
import com.example.otp.delivery.OtpDeliveryDispatcher;
import com.example.otp.domain.Identifier;
import com.example.otp.domain.Purpose;
import com.example.otp.events.OtpEventPublisher;
import com.example.otp.observability.OtpMetrics;
import com.example.otp.service.IdempotencyStore;
import com.example.otp.service.OtpGenerator;
import com.example.otp.service.OtpHasher;
import com.example.otp.service.OtpLuaScripts;
import com.example.otp.service.OtpService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

class OtpCoreTest {
    private final OtpProperties props = new OtpProperties("unit-test-pepper-0123456789abcdef-xyz", 6,
            Duration.ofMinutes(5), Duration.ofMinutes(1), 5, Duration.ofMinutes(15), 5, Duration.ofHours(1),
            20, Duration.ofMinutes(15), Duration.ofMinutes(10), List.of(), "", "");

    @Test
    void generatorKeepsLengthLeadingZerosAndSpread() {
        var generator = new OtpGenerator(props);
        int[] firstDigit = new int[10];
        for (int i = 0; i < 20_000; i++) {
            String otp = generator.generate();
            assertThat(otp).matches("\\d{6}");
            firstDigit[otp.charAt(0) - '0']++;
        }
        // Expected 2000 per digit; bounds are ~9 standard deviations wide. Bucket 0 proves padding.
        for (int count : firstDigit) assertThat(count).isBetween(1600, 2400);
    }

    @Test
    void hashIsStableBoundToPurposeAndComparable() {
        var hasher = new OtpHasher(props);
        String a = hasher.hashOtp(Purpose.LOGIN, "a@b.co", "012345");
        assertThat(hasher.matches(a, hasher.hashOtp(Purpose.LOGIN, "a@b.co", "012345"))).isTrue();
        assertThat(hasher.matches(a, hasher.hashOtp(Purpose.PASSWORD_RESET, "a@b.co", "012345"))).isFalse();
        assertThat(a).hasSize(64).doesNotContain("012345");
    }

    @Test
    void identifiersAreNormalizedAndMasked() {
        assertThat(Identifier.parse("  User@Example.COM ").value()).isEqualTo("user@example.com");
        assertThat(Identifier.parse("+91 98765-43210").value()).isEqualTo("+919876543210");
        assertThat(Identifier.parse("user@example.com").masked()).isEqualTo("u***@example.com");
    }

    @Test
    void verifiedAtComesFromInjectedClock() {
        var now = Instant.parse("2026-01-01T00:00:00Z");
        var scripts = mock(OtpLuaScripts.class);
        when(scripts.verify(any(), any())).thenReturn(new OtpLuaScripts.VerifyReply("VERIFIED", 0, "ref"));
        var service = new OtpService(new OtpGenerator(props), new OtpHasher(props), scripts,
                mock(IdempotencyStore.class), mock(OtpDeliveryDispatcher.class), mock(OtpEventPublisher.class),
                mock(OtpMetrics.class), mock(StringRedisTemplate.class), props, Clock.fixed(now, ZoneOffset.UTC));
        assertThat(service.verify("a@b.co", Purpose.LOGIN, "123456").verifiedAt()).isEqualTo(now);
    }
}
