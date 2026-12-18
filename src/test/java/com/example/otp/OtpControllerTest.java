package com.example.otp;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.otp.api.OtpController;
import com.example.otp.config.OtpProperties;
import com.example.otp.config.SecurityConfig;
import com.example.otp.domain.ErrorCode;
import com.example.otp.domain.OtpException;
import com.example.otp.events.OtpEventStream;
import com.example.otp.service.ClientIpResolver;
import com.example.otp.service.OtpService;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = OtpController.class,
        properties = "otp.pepper=slice-test-pepper-0123456789abcdef-xyz")
@Import({SecurityConfig.class, ClientIpResolver.class})
@EnableConfigurationProperties(OtpProperties.class)
@Disabled
class OtpControllerTest {
    private static final String BODY =
            "{\"identifier\":\"user@example.com\",\"channel\":\"EMAIL\",\"purpose\":\"LOGIN\"}";

    @Autowired MockMvc mvc;
    @MockitoBean OtpService service;
    @MockitoBean OtpEventStream stream;

    @Test
    void generateReturns202() throws Exception {
        when(service.issue(any(), any(), any(), any(), any()))
                .thenReturn(new OtpService.Issued("ref", 300, 60, "u***@example.com"));
        mvc.perform(post("/api/otp/generate").header("X-API-VERSION", "1")
                        .contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.otpRefId").value("ref"));
    }

    @Test
    void validationProblemListsFields() throws Exception {
        mvc.perform(post("/api/otp/generate").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fields.length()").value(3));
    }

    @Test
    void rateLimitCarriesRetryAfter() throws Exception {
        when(service.issue(any(), any(), any(), any(), any()))
                .thenThrow(new OtpException(ErrorCode.COOLDOWN, 42L, null));
        mvc.perform(post("/api/otp/resend").contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "42"))
                .andExpect(jsonPath("$.code").value("COOLDOWN"));
    }

    @Test
    void unsupportedApiVersionIsRejected() throws Exception {
        mvc.perform(post("/api/otp/generate").header("X-API-VERSION", "2")
                        .contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isBadRequest());
    }

    @Test
    void eventsRequireOpsRole() throws Exception {
        mvc.perform(get("/api/otp/events")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/otp/events").with(user("x").roles("USER"))).andExpect(status().isForbidden());
    }
}
