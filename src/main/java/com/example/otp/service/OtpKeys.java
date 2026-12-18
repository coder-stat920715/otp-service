package com.example.otp.service;

import com.example.otp.domain.Purpose;

public record OtpKeys(String otp, String attempts, String cooldown, String idRate, String lock) {
    public static OtpKeys of(Purpose p, String idHash) {
        String suffix = p.name() + ":" + idHash;
        return new OtpKeys("otp:" + suffix, "otp:attempts:" + suffix, "otp:cooldown:" + suffix,
                "otp:rl:id:" + suffix, "otp:lock:" + suffix);
    }
}
