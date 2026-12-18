package com.hamonsoft.netismaker.service.deploytool;

import com.hamonsoft.netismaker.dto.DeployToolRequest;
import com.hamonsoft.netismaker.service.TaskException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 배포 작업 도구 인자 검사·기본값 (스펙 2026-10-28 §4.3, 판정 R2). */
class DeployToolArgsTest {

    private static DeployToolRequest req(String tool, Integer tail, String since, Boolean ts, String path, String method) {
        return new DeployToolRequest(tool, tail, since, ts, path, method);
    }

    @Test
    void 기본값() {
        assertThat(DeployToolArgs.normalize(req("logs", null, null, null, null, null)))
                .isEqualTo(req("logs", 200, null, false, null, null));
        assertThat(DeployToolArgs.normalize(req("http_get", null, null, null, "/health", null)))
                .isEqualTo(req("http_get", null, null, null, "/health", "GET"));
        assertThat(DeployToolArgs.normalize(req("status", null, null, null, null, null)))
                .isEqualTo(req("status", null, null, null, null, null));
    }

    @Test
    void 받은_값은_그대로_두고_쓰지_않는_칸은_비운다() {
        assertThat(DeployToolArgs.normalize(req("logs", 2000, "10m", true, "/x", "HEAD")))
                .isEqualTo(req("logs", 2000, "10m", true, null, null));
        assertThat(DeployToolArgs.normalize(req("logs", 1, "9999h", false, null, null)))
                .isEqualTo(req("logs", 1, "9999h", false, null, null));
        assertThat(DeployToolArgs.normalize(req("http_get", 5, "1s", true, "/api/v1/x?a=1&b=%2F", "HEAD")))
                .isEqualTo(req("http_get", null, null, null, "/api/v1/x?a=1&b=%2F", "HEAD"));
        assertThat(DeployToolArgs.normalize(req("status", 0, "5d", true, "health", "POST")))
                .as("status는 다른 인자를 보지 않는다")
                .isEqualTo(req("status", null, null, null, null, null));
        assertThat(DeployToolArgs.normalize(req("http_get", null, null, null, "/", null)).path()).isEqualTo("/");
        assertThat(DeployToolArgs.normalize(req("http_get", null, null, null, "/" + "a".repeat(2000), null)).path())
                .hasSize(2001);
    }

    @Test
    void 허용되지_않는_값은_400() {
        assertBadRequest(req("logs", 0, null, null, null, null), "tail");
        assertBadRequest(req("logs", 2001, null, null, null, null), "tail");
        assertBadRequest(req("logs", null, "5d", null, null, null), "since");
        assertBadRequest(req("logs", null, "10m;ls", null, null, null), "since");
        assertBadRequest(req("logs", null, "10m\n", null, null, null), "since");
        assertBadRequest(req("logs", null, "12345s", null, null, null), "since");
        assertBadRequest(req("logs", null, "", null, null, null), "since");
        assertBadRequest(req("http_get", null, null, null, "health", null), "path");
        assertBadRequest(req("http_get", null, null, null, "/a b", null), "path");
        assertBadRequest(req("http_get", null, null, null, "/%zz", null), "path");
        assertBadRequest(req("http_get", null, null, null, "/%4", null), "path");
        assertBadRequest(req("http_get", null, null, null, "/a#b", null), "path");
        assertBadRequest(req("http_get", null, null, null, "/a\n", null), "path");
        assertBadRequest(req("http_get", null, null, null, "/" + "a".repeat(2001), null), "path");
        assertBadRequest(req("http_get", null, null, null, null, null), "path");
        assertBadRequest(req("http_get", null, null, null, "/health", "POST"), "method");
        assertBadRequest(req("http_get", null, null, null, "/health", "get"), "method");
        assertBadRequest(req("exec", null, null, null, null, null), "tool");
        assertBadRequest(req(null, null, null, null, null, null), "tool");
        assertBadRequest(req("Status", null, null, null, null, null), "tool");
        assertThatThrownBy(() -> DeployToolArgs.normalize(null))
                .isInstanceOf(TaskException.class)
                .satisfies(e -> assertThat(((TaskException) e).getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @Test
    void 오류_문구는_인자와_허용_모양을_알려_준다() {
        assertThatThrownBy(() -> DeployToolArgs.normalize(req("logs", 0, null, null, null, null)))
                .hasMessage("tail은 1~2000 사이 정수여야 합니다");
    }

    private static void assertBadRequest(DeployToolRequest r, String argName) {
        assertThatThrownBy(() -> DeployToolArgs.normalize(r))
                .as("%s", r)
                .isInstanceOf(TaskException.class)
                .hasMessageContaining(argName)
                .satisfies(e -> assertThat(((TaskException) e).getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
    }
}
