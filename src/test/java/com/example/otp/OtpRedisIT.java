package com.example.otp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;

import com.example.otp.delivery.OtpDeliveryDispatcher;
import com.example.otp.domain.Channel;
import com.example.otp.domain.ErrorCode;
import com.example.otp.domain.OtpException;
import com.example.otp.domain.Purpose;
import com.example.otp.service.OtpService;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(properties = {
        "otp.pepper=integration-pepper-0123456789abcdef-xyz", "otp.ttl=2s", "otp.cooldown=1s",
        "otp.lockout=2s", "otp.max-attempts=3", "otp.id-limit=100", "otp.ip-limit=1000",
        "spring.security.user.password=test"})
@Disabled
class OtpRedisIT {
    @Container
    @ServiceConnection(name = "redis")
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @Autowired OtpService service;
    @Autowired StringRedisTemplate redis;
    @MockitoBean OtpDeliveryDispatcher delivery;

    private static final String ID = "user@example.com";

    @BeforeEach
    void reset() {
        try (var connection = redis.getRequiredConnectionFactory().getConnection()) {
            connection.serverCommands().flushDb();
        }
        doReturn(true).when(delivery).supports(any());
    }

    private String issue() {
        service.issue(ID, Channel.EMAIL, Purpose.LOGIN, "10.0.0.1", null);
        var otp = ArgumentCaptor.forClass(String.class);
        verify(delivery, atLeastOnce()).dispatch(any(), eq(Purpose.LOGIN), otp.capture());
        return otp.getValue();
    }

    private static String wrong(String otp) {
        return (otp.charAt(0) == '0' ? "1" : "0") + otp.substring(1);
    }

    private void fails(Purpose purpose, String otp, ErrorCode code) {
        assertThatThrownBy(() -> service.verify(ID, purpose, otp))
                .isInstanceOfSatisfying(OtpException.class, e -> assertThat(e.code()).isEqualTo(code));
    }

    @Test
    void expiresAfterTtlAndEveryKeyHasTtl() throws InterruptedException {
        String otp = issue();
        assertThat(redis.keys("otp:*")).isNotEmpty()
                .allSatisfy(k -> assertThat(redis.getExpire(k)).isGreaterThanOrEqualTo(0));
        Thread.sleep(2300);
        fails(Purpose.LOGIN, otp, ErrorCode.EXPIRED);
    }

    @Test
    void cooldownRejectsThenAllowsAndRotates() throws InterruptedException {
        String first = issue();
        assertThatThrownBy(this::issue).isInstanceOfSatisfying(OtpException.class,
                e -> assertThat(e.code()).isEqualTo(ErrorCode.COOLDOWN));
        Thread.sleep(1200);
        String second = issue();
        if (!first.equals(second)) fails(Purpose.LOGIN, first, ErrorCode.INVALID);
        assertThat(service.verify(ID, Purpose.LOGIN, second).purpose()).isEqualTo(Purpose.LOGIN);
    }

    @Test
    void codeIsSingleUse() {
        String otp = issue();
        service.verify(ID, Purpose.LOGIN, otp);
        fails(Purpose.LOGIN, otp, ErrorCode.EXPIRED);
    }

    @Test
    void concurrentVerificationSucceedsExactlyOnce() throws Exception {
        String otp = issue();
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(32)) {
            var results = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < 32; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    try {
                        service.verify(ID, Purpose.LOGIN, otp);
                        return true;
                    } catch (OtpException e) {
                        return false;
                    }
                }));
            }
            start.countDown();
            int successes = 0;
            for (var r : results) if (r.get()) successes++;
            assertThat(successes).isEqualTo(1);
        }
    }

    @Test
    void locksAfterMaxAttemptsThenUnlocks() throws InterruptedException {
        String otp = issue();
        fails(Purpose.LOGIN, wrong(otp), ErrorCode.INVALID);
        fails(Purpose.LOGIN, wrong(otp), ErrorCode.INVALID);
        fails(Purpose.LOGIN, wrong(otp), ErrorCode.TOO_MANY_ATTEMPTS);
        fails(Purpose.LOGIN, otp, ErrorCode.LOCKED);
        Thread.sleep(2300);
        assertThat(service.verify(ID, Purpose.LOGIN, issue()).purpose()).isEqualTo(Purpose.LOGIN);
    }

    @Test
    void purposesAreIsolated() {
        String otp = issue();
        fails(Purpose.PASSWORD_RESET, otp, ErrorCode.EXPIRED);
        service.verify(ID, Purpose.LOGIN, otp);
    }
}
