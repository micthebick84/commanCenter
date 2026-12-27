package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.MrState;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.entity.TitleSource;
import com.hamonsoft.netismaker.repository.TaskRepository;
import com.hamonsoft.netismaker.service.GitLabProjectClient;
import com.hamonsoft.netismaker.service.TaskException;
import com.hamonsoft.netismaker.workrecord.LandingChecker.Answer;
import com.hamonsoft.netismaker.workrecord.LandingState.Kind;
import com.hamonsoft.netismaker.workrecord.LandingState.Mr;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.ThrowingSupplier;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InOrder;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static com.hamonsoft.netismaker.workrecord.CardFixtures.at;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class WorkRecordActionServiceTest {

    private static final long ID = 7;
    private static final LineKey LINE = new LineKey(1, "X", "fix/a");
    private static final Mr MERGED = new Mr(3, "https://git.example.com/group/alpha/-/merge_requests/3",
            MrState.MERGED, "main", "제목");

    private final TaskRepository tasks = mock(TaskRepository.class);
    private final JpaCardStore store = mock(JpaCardStore.class);
    private final WorkRecordLocks locks = mock(WorkRecordLocks.class);
    private final LandingChecker checker = mock(LandingChecker.class);
    private final GitLabProjectClient gitlab = mock(GitLabProjectClient.class);
    private final PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
    private final WorkRecordActionService service = new WorkRecordActionService(tasks, store, locks, checker, gitlab,
            txManager, Clock.fixed(at(100).toInstant(), ZoneOffset.UTC));

    /** 저장소가 읽을 때마다 주는 카드의 모양. 시험이 고친다. */
    private Consumer<Card> shape = card -> CardFixtures.committed(card, LINE, 10);
    /** 잠근 뒤에 읽는 카드만 더 고친다 — 묻는 사이에 일어난 일. */
    private Consumer<Card> meanwhile = card -> { };
    private Card locked;

    @BeforeEach
    void setUp() {
        when(txManager.getTransaction(any())).thenAnswer(i -> new SimpleTransactionStatus());
        task(Task.createDirectWork(1L, "알파", "group/alpha", CardFixtures.REPO.gitUrl(), "main", "제목", null,
                "user1", TaskStatus.IMPLEMENTING, OffsetDateTime.now()));
        when(store.findAny(ID)).thenAnswer(i -> Optional.of(card()));
        when(locks.lockCard(ID)).thenAnswer(i -> {
            locked = card();
            meanwhile.accept(locked);
            return Optional.of(locked);
        });
        when(gitlab.configured()).thenReturn(true);
        when(checker.canAsk(any())).thenReturn(true);
        answers(Kind.NOT_LANDED, null);
    }

    private void task(Task t) {
        ReflectionTestUtils.setField(t, "id", ID);
        when(tasks.findActiveById(ID)).thenReturn(Optional.of(t));
    }

    private Card card() {
        Card card = CardFixtures.implementingCard();
        card.taskId = ID;
        shape.accept(card);
        return card;
    }

    private void answers(Kind kind, Mr mr) {
        when(checker.ask(any(), anyCollection(), any())).thenReturn(new Answer(
                Map.of(LINE, new LandingState(kind, kind == Kind.LANDED ? "main" : null, mr)),
                kind == Kind.UNKNOWN ? "GitLab 응답 500" : null));
    }

    private static void assertRefused(ThrowingSupplier<?> call, HttpStatus status, String message) {
        assertThatThrownBy(call::get).isInstanceOfSatisfying(TaskException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(status);
            assertThat(e.getMessage()).isEqualTo(message);
        });
    }

    private static ThrowingSupplier<?> run(Runnable action) {
        return () -> {
            action.run();
            return null;
        };
    }

    private void nothingSaved() {
        verify(store, never()).save(any(Card.class), any(), any(), any());
    }

    // ── 제목 ──────────────────────────────────────────────────

    @Test
    void 제목을_바꾸면_사람의_제목이_되고_이력이_한_줄_남는다() {
        service.rename(ID, "  새 제목  ", "user1", false);

        assertThat(locked.title).isEqualTo("새 제목");
        assertThat(locked.titleSource).isEqualTo(TitleSource.HUMAN);
        verify(store).save(locked, "제목 바꿈", "user", "user1");
        verifyNoInteractions(checker);
    }

    @Test
    void 같은_제목이면_이력을_남기지_않는다() {
        shape = card -> card.title = "그대로";

        service.rename(ID, "그대로", "user1", false);

        assertThat(locked.titleSource).isEqualTo(TitleSource.HUMAN);
        verify(store).save(eq(locked), isNull(), eq("user"), eq("user1"));
    }

    @Test
    void 빈_제목은_400() {
        for (String blank : new String[] {null, "", "  \u3000 "}) {
            assertRefused(run(() -> service.rename(ID, blank, "user1", false)), HttpStatus.BAD_REQUEST, "제목을 입력해 주세요");
        }
        nothingSaved();
    }

    @Test
    void 제목은_코드포인트로_500자까지이고_501자는_400() {
        service.rename(ID, "😀".repeat(500), "user1", false);
        assertThat(locked.title).hasSize(1000);

        assertRefused(run(() -> service.rename(ID, "가".repeat(501), "user1", false)),
                HttpStatus.BAD_REQUEST, "제목은 500자까지입니다");
    }

    // ── 권한 ──────────────────────────────────────────────────

    private List<Runnable> actions(String actor, boolean admin) {
        return List.of(
                () -> service.rename(ID, "새 제목", actor, admin),
                () -> service.stage(ID, TaskStatus.INTERVIEWING, actor, admin),
                () -> service.finish(ID, actor, admin),
                () -> service.reopen(ID, actor, admin));
    }

    @Test
    void 남의_카드는_일반_사용자가_못_바꾼다() {
        actions("user2", false).forEach(action ->
                assertRefused(run(action), HttpStatus.FORBIDDEN, "권한이 없습니다"));
        verifyNoInteractions(locks, checker, store);
    }

    @Test
    void 관리자는_남의_카드도_바꾸고_이력에는_관리자가_남는다() {
        service.finish(ID, "admin1", true);

        verify(store).save(locked, "끝났다고 표시", "user", "admin1");
    }

    @Test
    void 없는_작업은_404_직접_작업이_아니면_409() {
        when(tasks.findActiveById(ID)).thenReturn(Optional.empty());
        actions("user1", false).forEach(action ->
                assertRefused(run(action), HttpStatus.NOT_FOUND, "작업을 찾을 수 없습니다"));

        task(Task.create("group/alpha", "main", "보통", "d", "user1", 3, List.of(), "claude-opus-5-6", "high"));
        actions("user1", false).forEach(action ->
                assertRefused(run(action), HttpStatus.CONFLICT, "직접 작업 기록에만 쓸 수 있는 기능입니다"));
        verifyNoInteractions(locks, checker, store);
    }

    @Test
    void 잠그기_전에_지워진_카드는_404() {
        when(locks.lockCard(ID)).thenReturn(Optional.empty());

        actions("user1", false).subList(0, 3).forEach(action ->
                assertRefused(run(action), HttpStatus.NOT_FOUND, "작업을 찾을 수 없습니다"));
        nothingSaved();
    }

    @Test
    void 잠근_카드가_지운_것이면_404() {
        meanwhile = card -> card.removed = true;

        assertRefused(run(() -> service.finish(ID, "user1", false)), HttpStatus.NOT_FOUND, "작업을 찾을 수 없습니다");
        nothingSaved();
    }

    @Test
    void 잠근_뒤에_주인이_다르면_403() {
        task(Task.createDirectWork(1L, "알파", "group/alpha", CardFixtures.REPO.gitUrl(), "main", "제목", null,
                "user2", TaskStatus.IMPLEMENTING, OffsetDateTime.now()));

        assertRefused(run(() -> service.finish(ID, "user2", false)), HttpStatus.FORBIDDEN, "권한이 없습니다");
        nothingSaved();
    }

    // ── 끝냄 ──────────────────────────────────────────────────

    @Test
    void 끝났다고_표시하면_작업종료가_되고_GitLab에_묻지_않는다() {
        service.finish(ID, "user1", false);

        assertThat(locked.status).isEqualTo(TaskStatus.CLOSED);
        assertThat(locked.closedAt).isEqualTo(at(100));
        verify(store).save(locked, "끝났다고 표시", "user", "user1");
        verifyNoInteractions(checker);
    }

    // ── 단계·다시 열기 ────────────────────────────────────────

    @Test
    void 인터뷰중으로_되돌리면_올라간_커밋은_지난_일이_된다() {
        answers(Kind.LANDED, MERGED);

        service.stage(ID, TaskStatus.INTERVIEWING, "user1", false);

        assertThat(locked.status).isEqualTo(TaskStatus.INTERVIEWING);
        assertThat(locked.stagePinned).isTrue();
        assertThat(locked.lines.get(LINE).baseAt).isEqualTo(at(10));
        assertThat(locked.ownLine(LINE)).isEmpty();
        assertThat(locked.mrState).isEqualTo(MrState.MERGED);
        verify(store).save(locked, "단계 바꿈", "user", "user1");
    }

    @Test
    void GitLab은_트랜잭션_밖에서_묻고_그_뒤에_잠근다() {
        service.stage(ID, TaskStatus.DESIGNING, "user1", false);

        InOrder order = inOrder(txManager, checker, locks);
        order.verify(txManager).getTransaction(any());
        order.verify(txManager).commit(any());
        order.verify(checker).ask(any(), anyCollection(), isNull());
        order.verify(txManager).getTransaction(any());
        order.verify(locks).lockCard(ID);
        order.verify(txManager).commit(any());
    }

    @Test
    void 카드에_적힌_MR_번호를_함께_묻는다() {
        shape = card -> {
            CardFixtures.committed(card, LINE, 10);
            card.mrIid = 9;
        };

        service.stage(ID, TaskStatus.DESIGNING, "user1", false);

        verify(checker).ask(any(), anyCollection(), eq(9));
    }

    @Test
    void 같은_단계로_이미_고정돼_있으면_이력을_남기지_않는다() {
        shape = card -> card.stagePinned = true;

        service.stage(ID, TaskStatus.IMPLEMENTING, "user1", false);

        verify(store).save(eq(locked), isNull(), eq("user"), eq("user1"));
    }

    @ParameterizedTest
    @EnumSource(value = TaskStatus.class, names = {"PR_CREATED", "CLOSED", "APPROVED"})
    void 고를_수_없는_단계는_400이고_GitLab에_묻지_않는다(TaskStatus to) {
        assertRefused(run(() -> service.stage(ID, to, "user1", false)),
                HttpStatus.BAD_REQUEST, "단계는 인터뷰중·디자인중·구현중으로만 바꿀 수 있습니다");
        verifyNoInteractions(checker, locks);
    }

    @Test
    void 단계를_안_고르면_400() {
        assertRefused(run(() -> service.stage(ID, null, "user1", false)),
                HttpStatus.BAD_REQUEST, "단계는 인터뷰중·디자인중·구현중으로만 바꿀 수 있습니다");
    }

    @Test
    void 끝난_카드의_단계는_409_열린_카드의_다시_열기도_409이고_GitLab에_묻지_않는다() {
        assertRefused(run(() -> service.reopen(ID, "user1", false)),
                HttpStatus.CONFLICT, "작업종료 상태에서만 다시 열 수 있습니다 (현재: 구현중)");
        shape = card -> card.status = TaskStatus.CLOSED;
        assertRefused(run(() -> service.stage(ID, TaskStatus.INTERVIEWING, "user1", false)),
                HttpStatus.CONFLICT, "이미 작업종료인 작업입니다");
        verifyNoInteractions(checker, locks);
    }

    @Test
    void GitLab에_물을_수_없으면_503이고_아무것도_안_바뀐다() {
        answers(Kind.UNKNOWN, null);

        assertRefused(run(() -> service.stage(ID, TaskStatus.INTERVIEWING, "user1", false)),
                HttpStatus.SERVICE_UNAVAILABLE, "GitLab에 확인하지 못했습니다. 잠시 뒤 다시 시도해 주세요");
        shape = card -> {
            CardFixtures.committed(card, LINE, 10);
            card.status = TaskStatus.CLOSED;
        };
        assertRefused(run(() -> service.reopen(ID, "user1", false)),
                HttpStatus.SERVICE_UNAVAILABLE, "GitLab에 확인하지 못했습니다. 잠시 뒤 다시 시도해 주세요");
        verifyNoInteractions(locks);
        nothingSaved();
    }

    @Test
    void GitLab이_설정되지_않았으면_올라간_것이_없다고_본다() {
        when(gitlab.configured()).thenReturn(false);

        service.stage(ID, TaskStatus.INTERVIEWING, "user1", false);

        assertThat(locked.lines.get(LINE).baseAt).isNull();
        verifyNoInteractions(checker);
    }

    @Test
    void 물을_수_없는_레포면_묻지_않고_바꾼다() {
        when(checker.canAsk(any())).thenReturn(false);

        service.stage(ID, TaskStatus.INTERVIEWING, "user1", false);

        assertThat(locked.status).isEqualTo(TaskStatus.INTERVIEWING);
        verify(checker, never()).ask(any(), anyCollection(), any());
    }

    @Test
    void 커밋이_있는_줄이_없으면_묻지_않는다() {
        shape = card -> CardFixtures.edited(card, LINE, 10);

        service.stage(ID, TaskStatus.INTERVIEWING, "user1", false);

        verify(checker, never()).ask(any(), anyCollection(), any());
    }

    @Test
    void 묻는_사이에_새_커밋이_온_줄의_답은_쓰지_않는다() {
        answers(Kind.LANDED, MERGED);
        meanwhile = card -> CardFixtures.committed(card, LINE, 50);

        service.stage(ID, TaskStatus.INTERVIEWING, "user1", false);

        // 옛 답을 쓰면 새 커밋까지 지난 일이 되어 사라진다
        assertThat(locked.lines.get(LINE).baseAt).isNull();
        assertThat(locked.ownLine(LINE)).isPresent();
        assertThat(locked.mrIid).isNull();
    }

    @Test
    void 다시_열면_구현중이_되고_열쇠를_되찾는다() {
        shape = card -> {
            CardFixtures.committed(card, LINE, 10);
            card.status = TaskStatus.CLOSED;
            card.key = null;
        };

        service.reopen(ID, "user1", false);

        assertThat(locked.status).isEqualTo(TaskStatus.IMPLEMENTING);
        assertThat(locked.key).isEqualTo("b:fix/a");
        verify(store).save(locked, "다시 열기", "user", "user1");
    }

    @Test
    void 다시_열_자리가_찼으면_409와_번호() {
        shape = card -> {
            CardFixtures.committed(card, LINE, 10);
            card.status = TaskStatus.CLOSED;
            card.key = null;
        };
        Card holder = CardFixtures.implementingCard();
        holder.taskId = 12L;
        holder.key = "b:fix/a";
        when(store.openCards(anyString(), eq(1L))).thenReturn(List.of(holder));

        assertRefused(run(() -> service.reopen(ID, "user1", false)),
                HttpStatus.CONFLICT, "같은 자리에 열린 작업 #12이 있습니다");
        verifyNoInteractions(checker, locks);
        nothingSaved();
    }
}
