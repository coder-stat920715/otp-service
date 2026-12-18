package com.example.otp.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("otp")
public record OtpProperties(
        @NotBlank @Size(min = 32) String pepper,
        @Min(4) @Max(10) @DefaultValue("6") int length,
        @NotNull @DefaultValue("300s") Duration ttl,
        @NotNull @DefaultValue("60s") Duration cooldown,
        @Min(1) @DefaultValue("5") int maxAttempts,
        @NotNull @DefaultValue("900s") Duration lockout,
        @Min(1) @DefaultValue("5") int idLimit,
        @NotNull @DefaultValue("1h") Duration idWindow,
        @Min(1) @DefaultValue("20") int ipLimit,
        @NotNull @DefaultValue("15m") Duration ipWindow,
        @NotNull @DefaultValue("10m") Duration idempotencyTtl,
        @DefaultValue List<String> trustedProxies,
        @DefaultValue("") String smsWebhookUrl,
        @DefaultValue("") String emailWebhookUrl) {

    @Override
    public String toString() { return "OtpProperties[secrets redacted]"; }
}
