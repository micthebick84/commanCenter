package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.TestcontainersConfig;
import com.hamonsoft.netismaker.dto.WorkRecordDeviceDto.Issued;
import com.hamonsoft.netismaker.entity.WorkRecordDevice;
import com.hamonsoft.netismaker.repository.WorkRecordDeviceRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static com.hamonsoft.netismaker.workrecord.CardFixtures.at;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * PC 행 하나가 발급부터 폐기까지 진짜 DB에서 어떻게 바뀌는가.
 * Testcontainers 기반 (RUN_TESTCONTAINERS=true 일 때만 실행, 기본은 skip).
 */
@EnabledIfEnvironmentVariable(named = "RUN_TESTCONTAINERS", matches = "true")
@SpringBootTest
@ContextConfiguration(initializers = TestcontainersConfig.class)
class WorkRecordDeviceIntegrationTest {

    @Autowired private WorkRecordDeviceService devices;
    @Autowired private WorkRecordDeviceRepository rowsOfDevices;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate tx;
    @Autowired private PlatformTransactionManager txManager;

    private WorkRecordRows rows;
    private String user;

    @BeforeEach
    void setUp() {
        rows = new WorkRecordRows(jdbc);
        user = rows.user();
    }

    @AfterEach
    void cleanUp() {
        rows.deleteAll();
    }

    @Test
    void 발급_신호_거절_재발급_폐기가_한_행에_이어진다() {
        Issued first = devices.issue(user, "노트북");
        assertThat(devices.authenticate(first.token())).contains(new DevicePrincipal(first.id(), user, "노트북"));

        devices.noteSignal(first.id(), "1.2.0", at(10));
        assertThat(row(first).getLastSignalAt()).isAtSameInstantAs(at(10));
        assertThat(row(first).getPluginVersion()).isEqualTo("1.2.0");

        devices.noteReject(first.id(), "BAD_FORMAT");
        assertThat(row(first).getLastRejectReason()).isEqualTo("BAD_FORMAT");
        assertThat(row(first).getLastRejectAt()).isNotNull();

        devices.revoke(first.id());
        assertThat(devices.authenticate(first.token())).isEmpty();

        Issued second = devices.issue(user, "노트북");
        assertThat(second.id()).isEqualTo(first.id());
        assertThat(rowsOfDevices.findByUserIdAndPcName(user, "노트북")).isPresent();
        assertThat(devices.authenticate(first.token())).as("앞 토큰은 다시 살아나지 않는다").isEmpty();
        assertThat(devices.authenticate(second.token())).isPresent();
        assertThat(row(second).getRevokedAt()).isNull();
        assertThat(row(second).getLastSignalAt()).as("PC의 기록은 이어진다").isAtSameInstantAs(at(10));

        devices.revoke(second.id());
        assertThat(devices.authenticate(second.token())).isEmpty();
        assertThat(row(second).getRevokedAt()).isNotNull();
    }

    /** 신호를 적으려고 읽어 둔 행이 그사이의 폐기를 덮어쓰면, 폐기한 PC가 다시 살아난다. */
    @Test
    void 신호를_적는_사이에_폐기해도_폐기가_남는다() {
        Issued issued = devices.issue(user, "노트북");
        TransactionTemplate other = new TransactionTemplate(txManager,
                new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRES_NEW));

        tx.executeWithoutResult(s -> {
            assertThat(rowsOfDevices.findById(issued.id()).orElseThrow().getRevokedAt()).isNull();
            other.executeWithoutResult(o -> devices.revoke(issued.id()));
            devices.noteSignal(issued.id(), "1.2.0", at(10));
        });

        assertThat(row(issued).getLastSignalAt()).isAtSameInstantAs(at(10));
        assertThat(row(issued).getRevokedAt()).isNotNull();
        assertThat(devices.authenticate(issued.token())).isEmpty();
    }

    private WorkRecordDevice row(Issued issued) {
        return rowsOfDevices.findById(issued.id()).orElseThrow();
    }
}
