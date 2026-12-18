package com.hamonsoft.netismaker.dto;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** MCP 카탈로그 이름의 'db-' 접두사는 DB 연결 서버용 예약 (스펙 2026-10-02 §5.4). */
class McpCatalogNameReservationTest {

    private final Validator v = Validation.buildDefaultValidatorFactory().getValidator();

    private static McpCatalogDto.UpsertRequest req(String name) {
        return new McpCatalogDto.UpsertRequest(name, "표시", "https://mcp.example/sse", "sse", null, true);
    }

    @Test
    void db_prefix_is_rejected_but_similar_names_pass() {
        assertThat(v.validate(req("db-1"))).isNotEmpty();
        assertThat(v.validate(req("db-tools"))).isNotEmpty();
        assertThat(v.validate(req("mydb-1"))).isEmpty();
        assertThat(v.validate(req("dbtools"))).isEmpty();
    }

    @Test
    void 이름이_suggest면_거절한다() {
        assertThat(v.validate(req("suggest"))).isNotEmpty();
    }

    @Test
    void suggest로_시작하는_다른_이름은_받는다() {
        assertThat(v.validate(req("suggest-tools"))).isEmpty();
        assertThat(v.validate(req("mysuggest"))).isEmpty();
    }

    @Test
    void db_로_시작하면_거절한다() {
        assertThat(v.validate(req("db-x"))).isNotEmpty();
    }

    @Test
    void deploy_로_시작하는_MCP_이름은_등록할_수_없다() {
        var violations = v.validate(req("deploy-12"));
        assertThat(violations).extracting(c -> c.getMessage())
                .contains("'deploy-'로 시작하는 이름은 배포 작업 도구용으로 예약되어 있습니다");
        assertThat(v.validate(req("deploy"))).isEmpty();
        assertThat(v.validate(req("mydeploy-1"))).isEmpty();
    }
}
