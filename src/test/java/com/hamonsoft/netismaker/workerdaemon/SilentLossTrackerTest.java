package com.hamonsoft.netismaker.workerdaemon;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hamonsoft.netismaker.dto.WorkerResultRequest;
import com.hamonsoft.netismaker.entity.TaskStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SilentLossTrackerTest {

    private static final WorkerResultRequest REQ = new WorkerResultRequest(
            "mac-worker-1", TaskStatus.PR_CREATED, null, null, null, 1L, null,
            "https://x/pull/1", 1, "netismaker/task-9", "sha", "log",
            null, null, null, null, null,
            null, null, null, null, null);

    private SilentLossTracker tracker(Path dir) {
        return new SilentLossTracker(dir.toString(), "mac-worker-1");
    }

    @Test
    void on_lost_increments_count_and_writes_jsonl(@TempDir Path dir) throws Exception {
        SilentLossTracker t = tracker(dir);
        t.onLost(9L, REQ, false, "재시도 소진(6회)");

        assertThat(t.currentCount()).isEqualTo(1);

        Path file = dir.resolve("mac-worker-1.jsonl");
        assertThat(Files.exists(file)).isTrue();
        List<String> lines = Files.readAllLines(file);
        assertThat(lines).hasSize(1);

        JsonNode entry = new ObjectMapper().readTree(lines.get(0));
        assertThat(entry.get("taskId").asLong()).isEqualTo(9L);
        assertThat(entry.get("status").asText()).isEqualTo(TaskStatus.PR_CREATED.dbValue());
        assertThat(entry.get("permanent").asBoolean()).isFalse();
        assertThat(entry.get("reason").asText()).contains("재시도 소진");
        assertThat(entry.has("ts")).isTrue();
    }

    @Test
    void multiple_losses_accumulate(@TempDir Path dir) throws Exception {
        SilentLossTracker t = tracker(dir);
        t.onLost(1L, REQ, true, "4xx 409");
        t.onLost(2L, REQ, false, "소진");
        assertThat(t.currentCount()).isEqualTo(2);
        assertThat(java.nio.file.Files.readAllLines(dir.resolve("mac-worker-1.jsonl"))).hasSize(2);
    }

    @Test
    void dead_file_rotates_to_generation_1_when_over_the_cap(@TempDir Path dir) throws Exception {
        // append-only 포렌식 파일(.dead.jsonl)이 무한 성장하지 않아야 한다 — 상한 초과 시 .1로 밀림.
        SilentLossTracker t = new SilentLossTracker(dir.toString(), "mac-worker-1", 1L);
        Path main = dir.resolve("mac-worker-1.jsonl");
        Path dead = dir.resolve("mac-worker-1.dead.jsonl");
        Path rolled = dir.resolve("mac-worker-1.dead.jsonl.1");

        // 파싱 불가 라인 → snapshotPending이 dead 파일로 이동시킨다 (appendDead 경로)
        Files.writeString(main, "not-json-1\n");
        t.snapshotPending();
        assertThat(Files.readAllLines(dead)).containsExactly("not-json-1");
        assertThat(Files.exists(rolled)).isFalse();

        // 두 번째 이동 시 dead가 상한(1B)을 넘었으므로 .1로 로테이션 후 새로 쓴다
        Files.writeString(main, "not-json-2\n");
        t.snapshotPending();
        assertThat(Files.readAllLines(rolled)).containsExactly("not-json-1");
        assertThat(Files.readAllLines(dead)).containsExactly("not-json-2");

        // 세 번째: 기존 .1은 대체된다 (최대 2세대 보존)
        Files.writeString(main, "not-json-3\n");
        t.snapshotPending();
        assertThat(Files.readAllLines(rolled)).containsExactly("not-json-2");
        assertThat(Files.readAllLines(dead)).containsExactly("not-json-3");
    }

    @Test
    void creates_dead_letter_dir_if_absent(@TempDir Path dir) {
        Path nested = dir.resolve("sub/dead-letter");
        SilentLossTracker t = new SilentLossTracker(nested.toString(), "mac-worker-1");
        t.onLost(1L, REQ, true, "x");
        assertThat(Files.exists(nested.resolve("mac-worker-1.jsonl"))).isTrue();
    }

    // ───────────────────────── pending 저장소 (재전송 지원) ─────────────────────────

    /** attempts 필드가 없는 구형식 라인 — 운영 파일에 남아있을 수 있다. */
    private String legacyLine(long taskId) throws Exception {
        ObjectMapper m = new ObjectMapper();
        var node = m.createObjectNode();
        node.put("ts", "2026-08-01T00:00:00+09:00");
        node.put("taskId", taskId);
        node.put("status", TaskStatus.PR_CREATED.dbValue());
        node.put("permanent", true);
        node.put("reason", "4xx 409 CONFLICT");
        node.set("result", m.valueToTree(REQ));
        return m.writeValueAsString(node);
    }

    @Test
    void legacy_line_without_attempts_parses_as_zero_and_initializes_count(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("mac-worker-1.jsonl"), legacyLine(7L) + System.lineSeparator());

        SilentLossTracker t = tracker(dir);
        // 시작 시 파일 스캔으로 pending 수 초기화 (프로세스 누적이 아님)
        assertThat(t.currentCount()).isEqualTo(1);

        List<SilentLossTracker.PendingEntry> pending = t.snapshotPending();
        assertThat(pending).hasSize(1);
        assertThat(pending.get(0).taskId()).isEqualTo(7L);
        assertThat(pending.get(0).attempts()).isZero();
        assertThat(pending.get(0).result().status()).isEqualTo(TaskStatus.PR_CREATED);
        assertThat(pending.get(0).result().prUrl()).isEqualTo("https://x/pull/1");
        assertThat(pending.get(0).result().headBranch()).isEqualTo("netismaker/task-9");
    }

    /**
     * 사용량이 든 보고는 저장될 때 UsageReport.isEmpty()가 "empty" 속성으로 함께 적힌다. 그 줄을 다시 읽지 못하면
     * 한 번도 재전송하지 않고 dead 파일로 간다. 운영 파일에 이미 있을 수 있는 모양이라 줄을 글자 그대로 둔다.
     */
    @Test
    void stored_report_with_usage_stays_pending(@TempDir Path dir) throws Exception {
        String line = "{\"ts\":\"2026-12-25T00:00:00+09:00\",\"taskId\":9,\"status\":\"PR생성\",\"permanent\":false,"
                + "\"reason\":\"재시도 소진(6회)\",\"attempts\":1,\"result\":{\"workerId\":\"mac-worker-1\",\"status\":\"PR_CREATED\","
                + "\"prUrl\":\"https://x/pull/1\",\"headBranch\":\"netismaker/task-9\",\"usage\":{\"costUsd\":0.12,\"inputTokens\":100,"
                + "\"outputTokens\":50,\"cacheCreationTokens\":7,\"cacheReadTokens\":3,\"empty\":false}}}";
        Files.writeString(dir.resolve("mac-worker-1.jsonl"), line + System.lineSeparator());

        SilentLossTracker t = tracker(dir);
        assertThat(t.currentCount()).isEqualTo(1);

        List<SilentLossTracker.PendingEntry> pending = t.snapshotPending();
        assertThat(pending).hasSize(1);
        assertThat(pending.get(0).attempts()).isEqualTo(1);
        assertThat(pending.get(0).result().prUrl()).isEqualTo("https://x/pull/1");
        assertThat(pending.get(0).result().usage()).isEqualTo(
                new WorkerResultRequest.UsageReport(new java.math.BigDecimal("0.12"), 100L, 50L, 7L, 3L));
        assertThat(t.deadCount()).isZero();
    }

    /** 모르는 속성은 넘기더라도, 보고의 모양이 아닌 result는 지금처럼 보내지 않고 바로 dead 파일에 보관한다. */
    @Test
    void result_that_is_not_a_report_is_moved_to_dead_file(@TempDir Path dir) throws Exception {
        String line = "{\"taskId\":3,\"result\":{\"nope\":1}}";
        Files.writeString(dir.resolve("mac-worker-1.jsonl"), line + System.lineSeparator());

        SilentLossTracker t = tracker(dir);

        assertThat(t.snapshotPending()).isEmpty();
        assertThat(Files.readAllLines(dir.resolve("mac-worker-1.dead.jsonl"))).containsExactly(line);
    }

    @Test
    void on_lost_snapshot_resolve_roundtrip_removes_line_and_decrements_count(@TempDir Path dir) throws Exception {
        SilentLossTracker t = tracker(dir);
        t.onLost(9L, REQ, false, "재시도 소진(6회)");
        t.onLost(10L, REQ, true, "4xx 409");
        assertThat(t.currentCount()).isEqualTo(2);

        List<SilentLossTracker.PendingEntry> pending = t.snapshotPending();
        assertThat(pending).hasSize(2);

        t.resolve(pending.get(0));

        assertThat(t.currentCount()).isEqualTo(1);
        List<String> lines = Files.readAllLines(dir.resolve("mac-worker-1.jsonl"));
        assertThat(lines).hasSize(1);
        assertThat(new ObjectMapper().readTree(lines.get(0)).get("taskId").asLong()).isEqualTo(10L);
    }

    @Test
    void reject_below_max_rewrites_attempts_and_keeps_line(@TempDir Path dir) throws Exception {
        SilentLossTracker t = tracker(dir);
        t.onLost(9L, REQ, true, "4xx 409");

        t.reject(t.snapshotPending().get(0), 3);

        assertThat(t.currentCount()).isEqualTo(1);
        List<String> lines = Files.readAllLines(dir.resolve("mac-worker-1.jsonl"));
        assertThat(lines).hasSize(1);
        assertThat(new ObjectMapper().readTree(lines.get(0)).get("attempts").asInt()).isEqualTo(1);
        assertThat(Files.exists(dir.resolve("mac-worker-1.dead.jsonl"))).isFalse();
        // 재스냅샷 시 attempts가 올라간 엔트리로 읽힌다
        assertThat(t.snapshotPending().get(0).attempts()).isEqualTo(1);
    }

    @Test
    void reject_exhaustion_moves_line_to_dead_file(@TempDir Path dir) throws Exception {
        SilentLossTracker t = tracker(dir);
        t.onLost(9L, REQ, true, "4xx 409");
        SilentLossTracker.PendingEntry e = t.snapshotPending().get(0);

        t.reject(e, 1); // attempts+1(=1) >= maxAttempts(1) → 소진

        assertThat(t.currentCount()).isZero();
        assertThat(Files.readAllLines(dir.resolve("mac-worker-1.jsonl"))).isEmpty();

        Path dead = dir.resolve("mac-worker-1.dead.jsonl");
        assertThat(Files.exists(dead)).isTrue();
        List<String> deadLines = Files.readAllLines(dead);
        assertThat(deadLines).hasSize(1);
        JsonNode moved = new ObjectMapper().readTree(deadLines.get(0));
        assertThat(moved.get("taskId").asLong()).isEqualTo(9L);
        assertThat(moved.get("attempts").asInt()).isEqualTo(1); // 포렌식: 시도 횟수 보존
    }

    @Test
    void dead_count_follows_the_dead_file(@TempDir Path dir) throws Exception {
        // 재전송을 포기한 보고는 pending 수('유실 보고')에서 빠진다 — 따로 세어 화면에 남긴다
        SilentLossTracker t = tracker(dir);
        assertThat(t.deadCount()).isZero();

        t.onLost(9L, REQ, true, "4xx 409");
        assertThat(t.deadCount()).isZero(); // 아직 재전송 대기
        t.reject(t.snapshotPending().get(0), 1);

        assertThat(t.currentCount()).isZero();
        assertThat(t.deadCount()).isEqualTo(1);

        // 재기동해도 파일 기준이라 유지된다
        assertThat(tracker(dir).deadCount()).isEqualTo(1);

        // 운영자가 확인하고 파일을 지우면 0으로 돌아간다 (재기동 불필요)
        Files.delete(dir.resolve("mac-worker-1.dead.jsonl"));
        assertThat(t.deadCount()).isZero();
    }

    @Test
    void dead_count_includes_the_rotated_generation(@TempDir Path dir) throws Exception {
        SilentLossTracker t = new SilentLossTracker(dir.toString(), "mac-worker-1", 1L);
        Path main = dir.resolve("mac-worker-1.jsonl");

        Files.writeString(main, "not-json-1\n");
        t.snapshotPending();
        assertThat(t.deadCount()).isEqualTo(1);

        Files.writeString(main, "not-json-2\n"); // 상한(1B) 초과 → 앞 줄은 .1로 밀린다
        t.snapshotPending();
        assertThat(t.deadCount()).isEqualTo(2);
    }

    @Test
    void unparseable_line_is_moved_to_dead_file_and_rest_survive(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("mac-worker-1.jsonl"),
                "{{{ 깨진 JSON" + System.lineSeparator() + legacyLine(7L) + System.lineSeparator());

        SilentLossTracker t = tracker(dir);
        List<SilentLossTracker.PendingEntry> pending = t.snapshotPending();

        assertThat(pending).hasSize(1);
        assertThat(pending.get(0).taskId()).isEqualTo(7L);
        assertThat(t.currentCount()).isEqualTo(1);
        // 본 파일에는 정상 라인만 남고, 깨진 라인은 dead 파일로 이동(유실 금지)
        assertThat(Files.readAllLines(dir.resolve("mac-worker-1.jsonl"))).hasSize(1);
        List<String> deadLines = Files.readAllLines(dir.resolve("mac-worker-1.dead.jsonl"));
        assertThat(deadLines).hasSize(1);
        assertThat(deadLines.get(0)).contains("깨진 JSON");
    }

    @Test
    void on_lost_never_throws_even_when_directory_creation_fails(@TempDir Path dir) throws Exception {
        // 부모 경로 자리에 일반 파일을 놓아 createDirectories가 실패하게 만든다
        Path blocked = dir.resolve("blocked");
        Files.writeString(blocked, "file, not dir");
        SilentLossTracker t = new SilentLossTracker(blocked.resolve("sub").toString(), "mac-worker-1");

        t.onLost(1L, REQ, true, "x"); // throw 금지 불변식

        assertThat(t.currentCount()).isEqualTo(1); // 기록 실패여도 카운트는 이상 신호로 증가
    }
}
