package com.example.otp.delivery;

import com.example.otp.domain.Channel;
import com.example.otp.domain.Identifier;
import com.example.otp.domain.Purpose;
import com.example.otp.observability.OtpMetrics;
import java.util.List;
import java.util.concurrent.ExecutorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class OtpDeliveryDispatcher {
    private static final Logger log = LoggerFactory.getLogger(OtpDeliveryDispatcher.class);
    private final List<OtpDeliveryChannel> channels;
    private final ExecutorService otpDeliveryExecutor;
    private final OtpMetrics metrics;

    public OtpDeliveryDispatcher(List<OtpDeliveryChannel> channels, ExecutorService otpDeliveryExecutor,
                                 OtpMetrics metrics) {
        this.channels = channels;
        this.otpDeliveryExecutor = otpDeliveryExecutor;
        this.metrics = metrics;
    }

    public boolean supports(Channel channel) {
        return channels.stream().anyMatch(c -> c.supports(channel));
    }

    public void dispatch(Identifier to, Purpose purpose, String otp) {
        OtpDeliveryChannel sender = channels.stream()
                .filter(c -> c.supports(to.channel())).findFirst().orElseThrow();
        otpDeliveryExecutor.execute(() -> {
            try {
                metrics.delivery().record(() -> sender.send(to, purpose, otp));
            } catch (RuntimeException e) {
                // Exception messages can echo request data, so log the type only.
                log.error("OTP delivery failed: to={} error={}", to.masked(), e.getClass().getSimpleName());
                metrics.failed("delivery");
            }
        });
    }
}
