package com.hamonsoft.netismaker.workrecord;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.time.Clock;

/** 직접 작업 기록의 설정 등록. API 프로필에서만 쓴다. */
@Configuration
@Profile("api")
@EnableConfigurationProperties(WorkRecordProperties.class)
public class WorkRecordConfig {

    @Bean
    public IngestRateLimiter ingestRateLimiter() {
        return new IngestRateLimiter(Clock.systemDefaultZone());
    }
}
