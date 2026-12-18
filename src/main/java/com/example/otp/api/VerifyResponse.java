package com.example.otp.api;

import com.example.otp.domain.Purpose;
import java.time.Instant;

public record VerifyResponse(boolean verified, Purpose purpose, Instant verifiedAt) {}
