package com.example.otp.api;

import com.example.otp.domain.Purpose;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record VerifyRequest(
        @NotBlank @Size(max = 254) String identifier,
        @NotNull Purpose purpose,
        @NotNull @Pattern(regexp = "\\d{4,10}") String otp) {}
