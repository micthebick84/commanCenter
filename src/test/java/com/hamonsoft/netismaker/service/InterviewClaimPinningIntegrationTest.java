package com.hamonsoft.netismaker.service;

import com.hamonsoft.netismaker.TestcontainersConfig;
import com.hamonsoft.netismaker.dto.InterviewClaimResponse;
import com.hamonsoft.netismaker.entity.InterviewKind;
import com.hamonsoft.netismaker.entity.InterviewSession;
import com.hamonsoft.netismaker.entity.InterviewTurn;
import com.hamonsoft.netismaker.entity.WorkerHeartbeat;
import com.hamonsoft.netismaker.repository.InterviewSessionRepository;
import com.hamonsoft.netismaker.repository.InterviewTurnRepository;
import com.hamonsoft.netismaker.repository.QuestionAttachmentRepository;
import com.hamonsoft.netismaker.repository.TaskAttachmentRepository;
import com.hamonsoft.netismaker.repository.TaskRepository;
import com.hamonsoft.netismaker.repository.WorkerHeartbeatRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.util.AopTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 인터뷰 claim의 종류 필터·워커 고정·이어받기 (스펙 2026-12-18 §5.2~§5.3) — 실 Postgres에서 JPQL 후보 조건
 * (고정 워커·배포 전 세션의 같은 PC 규칙·하트비트 NOT EXISTS·기동 유예)과 이어받기 처리(대화 id 비움·안내 턴)를 확인한다.
 * RUN_TESTCONTAINERS=true에서만 실행.
 */
@EnabledIfEnvironmentVariable(named = "RUN_TESTCONTAINERS", matches = "true")
@SpringBootTest
@ContextConfiguration(initializers = TestcontainersConfig.class)
class InterviewClaimPinningIntegrationTest {

    private static final Set<InterviewKind> ALL = EnumSet.allOf(InterviewKind.class);

    @Autowired private InterviewService service;
    @Autowired private InterviewSessionRepository sessionRepo;
    @Autowired private InterviewTurnRepository turnRepo;
    @Autowired private WorkerHeartbeatRepository heartbeats;
    @Autowired private QuestionAttachmentRepository questionAttachments;
    @Autowired private TaskAttachmentRepository taskAttachments;
    @Autowired private TaskRepository tasks;
    @Autowired private JdbcTemplate jdbc;

    /** 기동 시각을 잡은 뒤 앞으로 돌릴 수 있는 시계 — 기동 유예(10분)가 지난 상태를 만든다. */
    private static final class MovableClock extends Clock {
        private volatile Instant now = Instant.now();

        void set(Instant instant) {
            this.now = instant;
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private final MovableClock clock = new MovableClock();

    /** setter는 package-private라 트랜잭션 프록시가 아닌 실제 빈에 건다. */
    private InterviewService target() {
        return AopTestUtils.getUltimateTargetObject(service);
    }

    @BeforeEach
    void setUp() {
        questionAttachments.deleteAll();
        taskAttachments.deleteAll();
        sessionRepo.deleteAll();
        tasks.deleteAll();
        deleteHeartbeats();
        // 기동 시각 = 지금 - 11분, 시계는 지금 → 이어받기 기동 유예(10분)가 지난 API
        Instant now = Instant.now();
        clock.set(now.minus(Duration.ofMinutes(11)));
        target().setClock(clock);
        clock.set(now);
    }

    @AfterEach
    void restore() {
        target().setClock(Clock.systemDefaultZone());
        deleteHeartbeats();
    }

    private void deleteHeartbeats() {
        jdbc.update("DELETE FROM com.worker_heartbeat WHERE worker_id IN ('a', 'b')");
    }

    private void heartbeat(String workerId, Duration ago) {
        WorkerHeartbeat h = new WorkerHeartbeat();
        h.setWorkerId(workerId);
        h.setLastSeenAt(OffsetDateTime.ofInstant(clock.instant().minus(ago), ZoneOffset.UTC));
        heartbeats.save(h);
    }

    private InterviewSession question(String claudeSessionId, String pinnedWorkerId) {
        InterviewSession s = InterviewSession.createQuestion("acme/widgets", "main", "제목", "질문?", "user1",
                List.of(), "claude-opus-5-5", "high");
        s.setClaudeSessionId(claudeSessionId);
        s.setPinnedWorkerId(pinnedWorkerId);
        return sessionRepo.save(s);
    }

    private InterviewSession interview(String claudeSessionId, String pinnedWorkerId) {
        InterviewSession s = InterviewSession.create("acme/widgets", "main", "제목", "설명", "user1",
                List.of(), null, null);
        s.setClaudeSessionId(claudeSessionId);
        s.setPinnedWorkerId(pinnedWorkerId);
        return sessionRepo.save(s);
    }

    @Test
    void pinned_follow_up_goes_only_to_pinned_worker() {
        InterviewSession s = question("c1", "a");
        heartbeat("a", Duration.ofMinutes(1));

        assertThat(service.claim("b", ALL, false)).isEmpty();
        assertThat(service.claim("b", ALL, true)).as("같은 PC여도 고정 워커가 아니면 못 가져간다").isEmpty();

        Optional<InterviewClaimResponse> claimed = service.claim("a", ALL, false);
        assertThat(claimed).isPresent();
        assertThat(claimed.get().sessionId()).isEqualTo(s.getId());
        assertThat(claimed.get().claudeSessionId()).isEqualTo("c1");
        assertThat(claimed.get().takeover()).isFalse();
        assertThat(claimed.get().sameHost()).isFalse();
        assertThat(claimed.get().localKey()).isEqualTo("acme/widgets");
    }

    @Test
    void first_turn_goes_to_anyone() {
        InterviewSession s = question(null, null);

        Optional<InterviewClaimResponse> claimed = service.claim("b", ALL, false);

        assertThat(claimed).isPresent();
        assertThat(claimed.get().sessionId()).isEqualTo(s.getId());
        assertThat(claimed.get().takeover()).isFalse();
        assertThat(sessionRepo.findById(s.getId()).orElseThrow().getPinnedWorkerId()).isEqualTo("b");
    }

    @Test
    void legacy_unpinned_follow_up_only_same_host() {
        // 고정 칸이 비어 있는데 대화 id가 있는 세션 = 배포 전부터 있던 세션 — 그 대화 기록은 API PC에만 있다
        InterviewSession s = question("c1", null);

        assertThat(service.claim("b", ALL, false)).isEmpty();

        Optional<InterviewClaimResponse> claimed = service.claim("b", ALL, true);
        assertThat(claimed).isPresent();
        assertThat(claimed.get().sessionId()).isEqualTo(s.getId());
        assertThat(claimed.get().claudeSessionId()).isEqualTo("c1");
        assertThat(claimed.get().takeover()).as("고정 워커가 없었으므로 이어받기가 아니다").isFalse();
        assertThat(claimed.get().sameHost()).isTrue();
    }

    @Test
    void takeover_after_stale_heartbeat() {
        InterviewSession s = question("c1", "a");
        heartbeat("a", Duration.ofMinutes(11));

        Optional<InterviewClaimResponse> claimed = service.claim("b", ALL, false);

        assertThat(claimed).isPresent();
        assertThat(claimed.get().sessionId()).isEqualTo(s.getId());
        assertThat(claimed.get().takeover()).isTrue();
        assertThat(claimed.get().claudeSessionId()).isNull();
        InterviewClaimResponse.Turn last = claimed.get().turns().get(claimed.get().turns().size() - 1);
        assertThat(last.role()).isEqualTo("system");
        assertThat(last.kind()).isEqualTo("note");
        assertThat(last.content()).isEqualTo(InterviewService.TAKEOVER_NOTE);

        InterviewSession saved = sessionRepo.findById(s.getId()).orElseThrow();
        assertThat(saved.getPinnedWorkerId()).isEqualTo("b");
        assertThat(saved.getWorkerId()).isEqualTo("b");
        assertThat(saved.getClaudeSessionId()).isNull();
        List<InterviewTurn> turns = turnRepo.findBySessionIdOrderBySeqAsc(s.getId());
        InterviewTurn note = turns.get(turns.size() - 1);
        assertThat(note.getRole()).isEqualTo("system");
        assertThat(note.getKind()).isEqualTo("note");
        assertThat(note.getContent()).isEqualTo(InterviewService.TAKEOVER_NOTE);
    }

    @Test
    void takeover_when_pinned_worker_has_no_heartbeat_row() {
        InterviewSession s = question("c1", "a");

        Optional<InterviewClaimResponse> claimed = service.claim("b", ALL, false);

        assertThat(claimed).isPresent();
        assertThat(claimed.get().sessionId()).isEqualTo(s.getId());
        assertThat(claimed.get().takeover()).isTrue();
    }

    @Test
    void no_takeover_during_startup_grace() {
        question("c1", "a");
        heartbeat("a", Duration.ofMinutes(11));
        // 기동 시각을 지금으로 — API가 내려가 있던 동안 끊긴 하트비트를 PC 사망으로 보지 않는다
        target().setClock(Clock.systemDefaultZone());

        assertThat(service.claim("b", ALL, false)).isEmpty();
    }

    @Test
    void takeover_only_for_question() {
        interview("c1", "a");
        heartbeat("a", Duration.ofMinutes(11));

        assertThat(service.claim("b", ALL, false)).isEmpty();
        assertThat(service.claim("b", ALL, true)).isEmpty();
    }

    @Test
    void kinds_filter() {
        InterviewSession older = interview(null, null);
        InterviewSession newer = question(null, null);

        Optional<InterviewClaimResponse> claimed = service.claim("b", EnumSet.of(InterviewKind.QUESTION), false);

        assertThat(claimed).isPresent();
        assertThat(claimed.get().sessionId()).as("먼저 기다린 INTERVIEW를 건너뛴다").isEqualTo(newer.getId());
        assertThat(service.claim("b", EnumSet.of(InterviewKind.QUESTION), false)).isEmpty();
        assertThat(service.claim("b", EnumSet.of(InterviewKind.INTERVIEW), false).orElseThrow().sessionId())
                .isEqualTo(older.getId());
    }

    @Test
    void legacy_one_arg_claim_is_same_host_all_kinds() {
        InterviewSession s = question("c1", null);

        Optional<InterviewClaimResponse> claimed = service.claim("w1");

        assertThat(claimed).isPresent();
        assertThat(claimed.get().sessionId()).isEqualTo(s.getId());
        assertThat(claimed.get().sameHost()).isTrue();
    }
}
