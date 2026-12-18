package com.example.otp.service;

import com.example.otp.config.OtpProperties;
import com.example.otp.domain.Purpose;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

@Component
public class OtpHasher {
    private final SecretKeySpec key;

    public OtpHasher(OtpProperties properties) {
        this.key = new SecretKeySpec(properties.pepper().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    public String hashOtp(Purpose purpose, String identifier, String otp) {
        return hmac(purpose.name() + ":" + identifier + ":" + otp);
    }

    /** Keyed, so phone numbers cannot be recovered from key names by brute force. */
    public String hashIdentifier(String identifier) {
        return hmac("identifier:" + identifier);
    }

    public boolean matches(String expectedHex, String actualHex) {
        return MessageDigest.isEqual(expectedHex.getBytes(StandardCharsets.US_ASCII),
                actualHex.getBytes(StandardCharsets.US_ASCII));
    }

    private String hmac(String input) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return HexFormat.of().formatHex(mac.doFinal(input.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
