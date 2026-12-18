package com.example.otp.delivery;

import com.example.otp.config.OtpProperties;
import com.example.otp.domain.Channel;
import com.example.otp.domain.Identifier;
import com.example.otp.domain.Purpose;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.resilience.annotation.Retryable;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

@Component
@Profile("!local")
public class WebhookEmailOtpSender implements OtpDeliveryChannel {
    private final RestClient client;
    private final String url;

    public WebhookEmailOtpSender(RestClient.Builder builder, OtpProperties props) {
        this.client = builder.build();
        this.url = props.emailWebhookUrl();
    }

    @Override
    public boolean supports(Channel channel) { return channel == Channel.EMAIL && !url.isBlank(); }

    @Override
    @Retryable(includes = {ResourceAccessException.class, HttpServerErrorException.class,
            HttpClientErrorException.TooManyRequests.class}, maxRetries = 3, delay = 200, multiplier = 2)
    public void send(Identifier to, Purpose purpose, String otp) {
        client.post().uri(url)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("to", to.value(), "purpose", purpose.name(), "otp", otp))
                .retrieve()
                .toBodilessEntity();
    }
}
