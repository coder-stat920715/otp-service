package com.example.otp.delivery;

import com.example.otp.domain.Channel;
import com.example.otp.domain.Identifier;
import com.example.otp.domain.Purpose;

public interface OtpDeliveryChannel {
    boolean supports(Channel channel);
    void send(Identifier to, Purpose purpose, String otp);
}
