package com.example.otp.service;

import com.example.otp.config.OtpProperties;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;
import org.springframework.stereotype.Component;

/** Honors X-Forwarded-For only when the direct peer is an explicitly trusted proxy. */
@Component
public class ClientIpResolver {
    private final Set<String> trusted;

    public ClientIpResolver(OtpProperties props) { this.trusted = Set.copyOf(props.trustedProxies()); }

    public String resolve(HttpServletRequest request) {
        String peer = request.getRemoteAddr();
        String header = request.getHeader("X-Forwarded-For");
        if (header == null || !trusted.contains(peer)) return peer;
        String[] hops = header.split(",");
        for (int i = hops.length - 1; i >= 0; i--) {
            String hop = hops[i].strip();
            if (!hop.isEmpty() && !trusted.contains(hop)) return hop;
        }
        return peer;
    }
}
