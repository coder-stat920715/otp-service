package com.example.otp.api;

import com.example.otp.domain.Purpose;
import com.example.otp.events.OtpEventStream;
import com.example.otp.service.ClientIpResolver;
import com.example.otp.service.OtpService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/otp")
public class OtpController {
    private final OtpService service;
    private final ClientIpResolver ips;
    private final OtpEventStream stream;

    public OtpController(OtpService service, ClientIpResolver ips, OtpEventStream stream) {
        this.service = service;
        this.ips = ips;
        this.stream = stream;
    }

    @PostMapping(path = "/generate", version = "1")
    @ResponseStatus(HttpStatus.ACCEPTED)
    OtpService.Issued generate(@Valid @RequestBody GenerateRequest body,
            @RequestHeader(name = "Idempotency-Key", required = false) @Nullable String key,
            HttpServletRequest request) {
        return service.issue(body.identifier(), body.channel(), body.purpose(), ips.resolve(request), key);
    }

    @PostMapping(path = "/resend", version = "1")
    @ResponseStatus(HttpStatus.ACCEPTED)
    OtpService.Issued resend(@Valid @RequestBody GenerateRequest body, HttpServletRequest request) {
        return service.issue(body.identifier(), body.channel(), body.purpose(), ips.resolve(request), null);
    }

    @PostMapping(path = "/verify", version = "1")
    VerifyResponse verify(@Valid @RequestBody VerifyRequest body) {
        var result = service.verify(body.identifier(), body.purpose(), body.otp());
        return new VerifyResponse(true, result.purpose(), result.verifiedAt());
    }

    @GetMapping(path = "/status", version = "1")
    OtpService.Status status(@RequestParam @NotBlank @Size(max = 254) String identifier,
                             @RequestParam Purpose purpose) {
        return service.status(identifier, purpose);
    }

    @GetMapping(path = "/events", version = "1", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter events() {
        return stream.subscribe();
    }
}
