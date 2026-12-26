package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.TestcontainersConfig;
import com.hamonsoft.netismaker.workrecord.wire.IngestReply.Code;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.function.Supplier;

/**
 * 하루 흐름을 진짜 DB로 돌린다. 메모리 저장소에서는 맞는데 여기서만 어긋나면 저장이 틀린 것이다.
 * Testcontainers 기반 (RUN_TESTCONTAINERS=true 일 때만 실행, 기본은 skip).
 */
@EnabledIfEnvironmentVariable(named = "RUN_TESTCONTAINERS", matches = "true")
@SpringBootTest
@ContextConfiguration(initializers = TestcontainersConfig.class)
class JpaDayFlowIntegrationTest extends DayFlowSuite {

    @Autowired private JpaCardStore store;
    @Autowired private TransactionTemplate tx;
    @Autowired private JdbcTemplate jdbc;

    private WorkRecordRows rows;
    private CardRepo repo;

    @BeforeEach
    void setUp() {
        rows = new WorkRecordRows(jdbc);
        repo = rows.repo();
    }

    @AfterEach
    void cleanUp() {
        rows.deleteAll();
    }

    /** 흐름마다 다른 사용자라 앞 흐름의 카드가 보이지 않는다. */
    @Override
    Env env(String flow) {
        String user = rows.user();
        return new Env(store, user, repo, Map.of("A", rows.device(user, "A"), "B", rows.device(user, "B")));
    }

    /** 규칙·판정·사람의 동작을 부를 때마다 새 트랜잭션이라, 다음 조회는 늘 DB에 적힌 것을 읽는다. */
    @Override
    protected <T> T inTransaction(Supplier<T> work) {
        return tx.execute(status -> {
            T result = work.get();
            if (result instanceof CardRules.Outcome outcome && outcome.code() == Code.CARD_LIMIT) status.setRollbackOnly();
            return result;
        });
    }
}
