package com.example.otp.domain;

import java.util.Locale;
import java.util.regex.Pattern;

/** A normalized email address or E.164 phone number. */
public record Identifier(String value, Channel channel) {
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final Pattern E164 = Pattern.compile("^\\+[1-9]\\d{7,14}$");

    public static Identifier parse(String raw) {
        String s = raw.strip();
        if (s.contains("@")) {
            String email = s.toLowerCase(Locale.ROOT);
            if (email.length() <= 254 && EMAIL.matcher(email).matches()) {
                return new Identifier(email, Channel.EMAIL);
            }
        } else {
            String phone = s.replaceAll("[\\s()-]", "");
            if (E164.matcher(phone).matches()) {
                return new Identifier(phone, Channel.SMS);
            }
        }
        throw new OtpException(ErrorCode.INVALID_IDENTIFIER);
    }

    public String masked() {
        if (channel == Channel.EMAIL) {
            int at = value.indexOf('@');
            return value.charAt(0) + "***" + value.substring(at);
        }
        return value.substring(0, 3) + "****" + value.substring(value.length() - 2);
    }

    @Override
    public String toString() {
        return masked(); // never leak PII through logging
    }
}
