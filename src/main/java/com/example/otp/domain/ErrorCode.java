package com.example.otp.domain;

public enum ErrorCode {
    INVALID_IDENTIFIER("Identifier must be an email address or an E.164 phone number"),
    CHANNEL_UNAVAILABLE("The channel does not match the identifier or is not configured"),
    INVALID("The code is incorrect"),
    EXPIRED("The code has expired or does not exist"),
    TOO_MANY_ATTEMPTS("Too many incorrect attempts"),
    LOCKED("Temporarily locked"),
    COOLDOWN("Please wait before requesting another code"),
    RATE_LIMITED("Too many requests"),
    REQUEST_IN_PROGRESS("A request with this Idempotency-Key is still in progress");

    private final String message;

    ErrorCode(String message) { this.message = message; }

    public String message() { return message; }
}
