package com.hamonsoft.netismaker.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/** 배포 작업 도구 설정 등록 — AppLogConfig와 같은 이유로 API 프로필에서만(워커는 같은 jar라 이 설정을 검증하지 않는다). */
@Configuration
@Profile("api")
@EnableConfigurationProperties(DeployToolProperties.class)
public class DeployToolConfig {
}
