package com.example.otp.api;

import com.example.otp.domain.Channel;
import com.example.otp.domain.Purpose;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record GenerateRequest(
        @NotBlank @Size(max = 254) String identifier,
        @NotNull Channel channel,
        @NotNull Purpose purpose) {}
