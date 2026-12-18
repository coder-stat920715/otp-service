package com.example.otp.delivery;

import com.example.otp.domain.Channel;
import com.example.otp.domain.Identifier;
import com.example.otp.domain.Purpose;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("local")
public class ConsoleLogOtpSender implements OtpDeliveryChannel {
    private static final Logger log = LoggerFactory.getLogger(ConsoleLogOtpSender.class);

    @Override
    public boolean supports(Channel channel) { return true; }

    @Override
    public void send(Identifier to, Purpose purpose, String otp) {
        log.info("[LOCAL ONLY] OTP for {} ({}): {}", to.masked(), purpose, otp);
    }
}
