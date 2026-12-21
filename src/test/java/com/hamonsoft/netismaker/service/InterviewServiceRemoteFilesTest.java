package com.hamonsoft.netismaker.service;

import com.hamonsoft.netismaker.entity.AttachmentRendition;
import com.hamonsoft.netismaker.entity.InterviewSession;
import com.hamonsoft.netismaker.entity.InterviewStatus;
import com.hamonsoft.netismaker.entity.QuestionAttachment;
import com.hamonsoft.netismaker.repository.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 원격 PC용 첨부 내려받기·정리 후보 — 스펙 2026-12-18 §5.5~§5.6. 첨부 저장소는 임시 폴더의 진짜 구현을 쓴다. */
class InterviewServiceRemoteFilesTest {

    @TempDir Path tmp;
    Path root;
    InterviewSessionRepository sessionRepo;
    QuestionAttachmentRepository qaRepo;
    InterviewService service;

    @BeforeEach
    void setUp() throws IOException {
        root = tmp.resolve("attachments");
        Files.createDirectories(root);
        sessionRepo = mock(InterviewSessionRepository.class);
        qaRepo = mock(QuestionAttachmentRepository.class);
        service = new InterviewService(sessionRepo, mock(InterviewTurnRepository.class), mock(InterviewPlanRepository.class),
                mock(TaskRepository.class), mock(TaskAnalysisRepository.class),
                mock(TaskStatusHistoryRepository.class), mock(TaskAttachmentRepository.class),
                new AttachmentStorage(root.toString(), 10, 20, 50), mock(TaskStageUsageRepository.class),
                qaRepo, new InterviewWorkPaths(tmp.resolve("interviews").toString()));
    }

    private InterviewSession session(long id, InterviewStatus st, String worker, int seq) {
        InterviewSession s = InterviewSession.createQuestion("owner/repo", "main", "T", "d", "u1",
                List.of(), "claude-opus-4-8", "high");
        ReflectionTestUtils.setField(s, "id", id);
        s.setStatus(st);
        s.setWorkerId(worker);
        s.setClaimSeq(seq);
        when(sessionRepo.findActiveById(id)).thenReturn(Optional.of(s));
        when(sessionRepo.findByIdForUpdate(id)).thenReturn(Optional.of(s));
        return s;
    }

    private Path file(String rel, String body) throws IOException {
        Path p = root.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, body);
        return p;
    }

    /** 슬라이드 2장·그림 1장을 가진 첨부(id 7). */
    private Path attachmentWithSlides(long sid, Integer turnSeq) throws IOException {
        String base = "question-" + sid + "/create/1-a.pptx";
        file(base, "orig");
        file(base + ".render/slide-001.png", "s1");
        Path s2 = file(base + ".render/slide-002.png", "s2");
        file(base + ".render/media/img1.png", "m1");
        AttachmentRendition r = AttachmentRendition.of(com.hamonsoft.netismaker.entity.RenderStatus.NONE, null);
        r.markDone(base + ".render", 2, 2, 1);
        QuestionAttachment a = QuestionAttachment.create(sid, turnSeq, "a.pptx", base, "application/octet-stream",
                4, null, "u1", r);
        ReflectionTestUtils.setField(a, "id", 7L);
        if (turnSeq == null) when(qaRepo.findBySessionIdAndTurnSeqIsNullOrderByIdAsc(sid)).thenReturn(List.of(a));
        else when(qaRepo.findBySessionIdAndTurnSeqIsNotNullOrderByIdAsc(sid)).thenReturn(List.of(a));
        return s2;
    }

    private static void assertStatus(Runnable r, HttpStatus st) {
        assertThatThrownBy(r::run).isInstanceOfSatisfying(TaskException.class, e -> assertThat(e.getStatus()).isEqualTo(st));
    }

    @Test
    void attachmentFile_returns_slide_path() throws IOException {
        session(1L, InterviewStatus.RUNNING, "w1", 3);
        Path s2 = attachmentWithSlides(1L, null);
        assertThat(service.attachmentFile(1L, "w1", 3, 7L, "slide-2")).isEqualTo(s2);
        assertThat(service.attachmentFile(1L, "w1", 3, 7L, "original").getFileName().toString()).isEqualTo("1-a.pptx");
        assertThat(service.attachmentFile(1L, "w1", 3, 7L, "media-1").getFileName().toString()).isEqualTo("img1.png");
    }

    @Test
    void attachmentFile_returns_follow_up_turn_attachment_and_text() throws IOException {
        session(1L, InterviewStatus.RUNNING, "w1", 3);
        attachmentWithSlides(1L, 4);
        assertThat(service.attachmentFile(1L, "w1", 3, 7L, "original")).exists();
        assertStatus(() -> service.attachmentFile(1L, "w1", 3, 7L, "text"), HttpStatus.NOT_FOUND);
    }

    @Test
    void attachmentFile_other_session_is_404() throws IOException {
        session(1L, InterviewStatus.RUNNING, "w1", 3);
        attachmentWithSlides(2L, null);   // 세션 2의 첨부 id 7
        assertStatus(() -> service.attachmentFile(1L, "w1", 3, 7L, "original"), HttpStatus.NOT_FOUND);
    }

    @Test
    void attachmentFile_wrong_claim_seq_is_409() throws IOException {
        session(1L, InterviewStatus.RUNNING, "w1", 3);
        attachmentWithSlides(1L, null);
        assertStatus(() -> service.attachmentFile(1L, "w1", 2, 7L, "original"), HttpStatus.CONFLICT);
        assertStatus(() -> service.attachmentFile(1L, "w2", 3, 7L, "original"), HttpStatus.CONFLICT);
    }

    @Test
    void attachmentFile_not_running_is_409() throws IOException {
        session(1L, InterviewStatus.AWAITING_INPUT, "w1", 3);
        attachmentWithSlides(1L, null);
        assertStatus(() -> service.attachmentFile(1L, "w1", 3, 7L, "original"), HttpStatus.CONFLICT);
    }

    @Test
    void attachmentFile_out_of_range_is_404() throws IOException {
        session(1L, InterviewStatus.RUNNING, "w1", 3);
        attachmentWithSlides(1L, null);
        for (String part : new String[]{"slide-3", "slide-0", "media-0", "media-2", "slide-x", "slide--1", "nope", "", "slide-01x"}) {
            assertStatus(() -> service.attachmentFile(1L, "w1", 3, 7L, part), HttpStatus.NOT_FOUND);
        }
    }

    @Test
    void attachmentFile_missing_file_is_404() throws IOException {
        session(1L, InterviewStatus.RUNNING, "w1", 3);
        Path s2 = attachmentWithSlides(1L, null);
        Files.delete(s2);
        assertStatus(() -> service.attachmentFile(1L, "w1", 3, 7L, "slide-2"), HttpStatus.NOT_FOUND);
    }

    @Test
    void attachmentFile_path_outside_attachment_root_is_404() throws IOException {
        session(1L, InterviewStatus.RUNNING, "w1", 3);
        Path outside = tmp.resolve("secret.txt");
        Files.writeString(outside, "x");
        QuestionAttachment a = QuestionAttachment.create(1L, null, "a.txt", "question-1/create/1-a.txt", "text/plain", 1,
                outside.toString(), "u1");   // 추출본 경로가 루트 밖 절대경로
        ReflectionTestUtils.setField(a, "id", 7L);
        file("question-1/create/1-a.txt", "ok");
        when(qaRepo.findBySessionIdAndTurnSeqIsNullOrderByIdAsc(1L)).thenReturn(List.of(a));
        // 저장소가 claim 계산 단계에서 루트 밖 경로를 거부하므로 어떤 part든 404
        assertStatus(() -> service.attachmentFile(1L, "w1", 3, 7L, "original"), HttpStatus.NOT_FOUND);
        assertStatus(() -> service.attachmentFile(1L, "w1", 3, 7L, "text"), HttpStatus.NOT_FOUND);
    }

    @Test
    void storage_refuses_paths_outside_root_directories_and_missing() throws IOException {
        AttachmentStorage st = new AttachmentStorage(root.toString(), 10, 20, 50);
        Path in = file("question-1/a.txt", "x");
        Path outside = tmp.resolve("secret.txt");
        Files.writeString(outside, "x");
        assertThat(st.isRegularFileUnderRoot(in)).isTrue();
        assertThat(st.isRegularFileUnderRoot(outside)).isFalse();
        assertThat(st.isRegularFileUnderRoot(root.resolve("question-1/../../secret.txt"))).isFalse();
        assertThat(st.isRegularFileUnderRoot(root.resolve("question-1"))).isFalse();
        assertThat(st.isRegularFileUnderRoot(root.resolve("nope"))).isFalse();
    }

    @Test
    void attachmentFile_directory_is_404() throws IOException {
        session(1L, InterviewStatus.RUNNING, "w1", 3);
        Files.createDirectories(root.resolve("question-1/create/dir"));
        QuestionAttachment a = QuestionAttachment.create(1L, null, "a", "question-1/create/dir", "x", 1, null, "u1");
        ReflectionTestUtils.setField(a, "id", 7L);
        when(qaRepo.findBySessionIdAndTurnSeqIsNullOrderByIdAsc(1L)).thenReturn(List.of(a));
        assertStatus(() -> service.attachmentFile(1L, "w1", 3, 7L, "original"), HttpStatus.NOT_FOUND);
    }

    @Test
    void attachmentFile_unknown_session_is_404() {
        when(sessionRepo.findActiveById(9L)).thenReturn(Optional.empty());
        when(sessionRepo.findByIdForUpdate(9L)).thenReturn(Optional.empty());
        assertStatus(() -> service.attachmentFile(9L, "w1", 3, 7L, "original"), HttpStatus.NOT_FOUND);
    }

    // ---- cleanupCandidates ----

    private record Row(Long id, InterviewStatus status, OffsetDateTime lastActivityAt, String pinnedWorkerId)
            implements InterviewSessionRepository.RemoteCleanupState {
        public Long getId() { return id; }
        public InterviewStatus getStatus() { return status; }
        public OffsetDateTime getLastActivityAt() { return lastActivityAt; }
        public String getPinnedWorkerId() { return pinnedWorkerId; }
    }

    @Test
    void cleanupCandidates_filters_by_planner_and_handles_empty_and_chunks() {
        service.setClock(Clock.fixed(Instant.parse("2026-12-18T00:00:00Z"), ZoneOffset.UTC));
        OffsetDateTime old = OffsetDateTime.parse("2026-12-01T00:00:00Z");
        when(sessionRepo.findMaxId()).thenReturn(1000L);
        when(sessionRepo.findRemoteCleanupStates(anyCollection())).thenAnswer(inv -> {
            java.util.Collection<Long> ids = inv.getArgument(0);
            assertThat(ids.size()).isLessThanOrEqualTo(500);
            return ids.stream().filter(i -> i <= 3)
                    .map(i -> i == 1 ? new Row(1L, InterviewStatus.RUNNING, old, "w1")
                            : i == 2 ? new Row(2L, InterviewStatus.CANCELLED, old, "w1")
                            : new Row(3L, InterviewStatus.RUNNING, old, "w2")).toList();
        });
        assertThat(service.cleanupCandidates("w1", List.of())).isEmpty();
        assertThat(service.cleanupCandidates("w1", null)).isEmpty();
        assertThat(service.cleanupCandidates("w1", List.of(1L, 2L, 3L, 4L, 2000L))).containsExactly(2L, 3L, 4L);
        List<Long> many = new java.util.ArrayList<>();
        for (long i = 1; i <= 1000; i++) many.add(i);
        assertThat(service.cleanupCandidates("w1", many)).doesNotContain(1L).contains(2L, 3L, 4L, 1000L);
    }

    @Test
    void cleanupCandidates_over_1000_is_400() {
        List<Long> many = new java.util.ArrayList<>();
        for (long i = 1; i <= 1001; i++) many.add(i);
        assertStatus(() -> service.cleanupCandidates("w1", many), HttpStatus.BAD_REQUEST);
    }
}
