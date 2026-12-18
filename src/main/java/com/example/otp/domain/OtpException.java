package com.example.otp.domain;

import org.jspecify.annotations.Nullable;

public class OtpException extends RuntimeException {
    private final ErrorCode code;
    private final @Nullable Long retryAfterSeconds;
    private final @Nullable Integer attemptsRemaining;

    public OtpException(ErrorCode code) { this(code, null, null); }

    public OtpException(ErrorCode code, @Nullable Long retryAfterSeconds, @Nullable Integer attemptsRemaining) {
        super(code.message());
        this.code = code;
        this.retryAfterSeconds = retryAfterSeconds;
        this.attemptsRemaining = attemptsRemaining;
    }

    public ErrorCode code() { return code; }
    public @Nullable Long retryAfterSeconds() { return retryAfterSeconds; }
    public @Nullable Integer attemptsRemaining() { return attemptsRemaining; }
}
