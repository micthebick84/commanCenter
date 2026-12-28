package com.hamonsoft.netismaker;

import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * 통합 테스트용 PostgreSQL Testcontainer.
 *
 * com."user" 테이블이 netis-backend 소유이므로 테스트에선 별도로 미리 생성.
 * Flyway가 com.task의 FK를 검증하므로 user 테이블 + 시드 데이터 필요.
 */
public class TestcontainersConfig implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    @SuppressWarnings("resource")
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("postgres:16-alpine"))
            .withDatabaseName("netismaker_test")
            .withUsername("test")
            .withPassword("test")
            .withInitScript("init-test-schema.sql")
            // 설정이 다른 컨텍스트는 저마다 연결 풀을 열어 끝까지 쥔다(풀마다 5~10개). 기본 한도 100이면 스무 개쯤에서
            // "too many clients"로 뒤의 컨텍스트가 못 뜬다. fsync=off는 PostgreSQLContainer의 기본 명령에 있던 것
            .withCommand("postgres", "-c", "fsync=off", "-c", "max_connections=200");

    static {
        POSTGRES.start();
    }

    @Override
    public void initialize(ConfigurableApplicationContext ctx) {
        TestPropertyValues.of(
                "spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "spring.datasource.username=" + POSTGRES.getUsername(),
                "spring.datasource.password=" + POSTGRES.getPassword(),
                "spring.flyway.schemas=com",
                "spring.flyway.default-schema=com",
                "spring.jpa.properties.hibernate.default_schema=com",
                // 첨부 정리 cron 차단 — 대부분의 통합 테스트는 app.attachment.dir 기본값(운영자 실제
                // ~/netis-maker/attachments)을 그대로 쓴다. 03:30에 컨텍스트가 살아 있으면 테스트 DB 기준으로
                // 실제 디렉터리를 고아로 오판해 지울 수 있다. 잡 자체는 runOnce 직접 호출로 검증한다.
                "app.attachment.cleanup.enabled=false",
                // 체크아웃 정리 cron 차단 — app.interview.work-root 기본값은 운영자 실제 ~/netis-maker/interviews다.
                // 03:50에 컨텍스트가 살아 있으면 테스트 DB 기준으로 실제 체크아웃을 고아로 오판해 지울 수 있다. 위와 같은 이유.
                "app.interview.checkout-cleanup.enabled=false",
                // 슬라이드 렌더링 잡 차단 — 통합 테스트가 실제 soffice를 띄우지 않게 한다(켜짐 여부는 soffice 유무에 달림)
                "app.attachment.render.enabled=false",
                // 앱 로그 중계 차단 — 통합 테스트가 실제 docker 프로세스를 띄우지 않게 한다(켜짐 여부는 docker 유무에 달림). 위 렌더링 차단과 같은 이유
                "app.app-log.enabled=false",
                // 직접 작업 완료 판정 차단 — 뒤에서 도는 회차가 시험이 만든 카드를 끝내거나 지우지 않게 한다. 판정은 checkOne 직접 호출로 검증한다
                "app.work-record.completion-job-enabled=false"
        ).applyTo(ctx.getEnvironment());
    }
}
