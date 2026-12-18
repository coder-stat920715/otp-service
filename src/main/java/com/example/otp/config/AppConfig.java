package com.example.otp.config;

import java.time.Clock;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(OtpProperties.class)
public class AppConfig {
    @Bean
    Clock clock() { return Clock.systemUTC(); }

    @Bean(destroyMethod = "close")
    ExecutorService otpDeliveryExecutor() { return Executors.newVirtualThreadPerTaskExecutor(); }
}
