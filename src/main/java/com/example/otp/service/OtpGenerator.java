package com.example.otp.service;

import com.example.otp.config.OtpProperties;
import java.security.SecureRandom;
import org.springframework.stereotype.Component;

@Component
public class OtpGenerator {
    private final SecureRandom random = new SecureRandom();
    private final int length;

    public OtpGenerator(OtpProperties properties) { this.length = properties.length(); }

    public String generate() {
        long bound = 1;
        for (int i = 0; i < length; i++) bound *= 10;
        String digits = Long.toString(random.nextLong(bound));
        return "0".repeat(length - digits.length()) + digits;
    }
}
