package com.example.otp.events;

import com.example.otp.domain.Purpose;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

public record OtpEvent(Type type, Purpose purpose, @Nullable String otpRefId, Instant at) {
    public enum Type { GENERATED, VERIFIED, EXPIRED, LOCKED }
}
