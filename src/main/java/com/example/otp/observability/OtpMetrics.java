package com.example.otp.observability;

import com.example.otp.domain.Purpose;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

@Component
public class OtpMetrics {
    private final MeterRegistry registry;

    public OtpMetrics(MeterRegistry registry) { this.registry = registry; }

    public void generated(Purpose p) { registry.counter("otp.generated", "purpose", p.name()).increment(); }
    public void verified(Purpose p) { registry.counter("otp.verified", "purpose", p.name()).increment(); }
    public void failed(String reason) { registry.counter("otp.failed", "reason", reason).increment(); }
    public void locked() { registry.counter("otp.locked").increment(); }
    public void rateLimited() { registry.counter("otp.rate_limited").increment(); }
    public Timer delivery() { return registry.timer("otp.delivery"); }
}
