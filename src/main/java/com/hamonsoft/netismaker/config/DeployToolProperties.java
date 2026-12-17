package com.hamonsoft.netismaker.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 질문 세션 배포 작업 도구 설정 (스펙 2026-10-28 §2). yml의 app.question.deploy-tool.* — 값이 빠져도 기본값으로 동작한다.
 * maxConcurrent가 1 미만이면 설정 실수로 보고 기동을 막는다(0이 "무제한"이나 "끔"으로 통하지 않게).
 */
@ConfigurationProperties("app.question.deploy-tool")
public record DeployToolProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("localhost") String publicHost,
        @DefaultValue("4") int maxConcurrent) {

    public DeployToolProperties {
        if (maxConcurrent < 1) {
            throw new IllegalArgumentException("app.question.deploy-tool.max-concurrent는 1 이상이어야 합니다");
        }
    }
}
