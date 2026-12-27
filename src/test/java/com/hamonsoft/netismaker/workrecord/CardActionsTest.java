package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.MrState;
import com.hamonsoft.netismaker.entity.RemovedReason;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.entity.TitleSource;
import com.hamonsoft.netismaker.service.TaskException;
import com.hamonsoft.netismaker.workrecord.LandingState.Kind;
import com.hamonsoft.netismaker.workrecord.LandingState.Mr;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.HttpStatus;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.hamonsoft.netismaker.entity.TaskStatus.CLOSED;
import static com.hamonsoft.netismaker.entity.TaskStatus.DESIGNING;
import static com.hamonsoft.netismaker.entity.TaskStatus.IMPLEMENTING;
import static com.hamonsoft.netismaker.entity.TaskStatus.INTERVIEWING;
import static com.hamonsoft.netismaker.workrecord.CardFixtures.at;
import static com.hamonsoft.netismaker.workrecord.CardFixtures.committed;
import static com.hamonsoft.netismaker.workrecord.CardFixtures.edited;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CardActionsTest {

    private static final LineKey X = new LineKey(1, "X", "main");
    private static final LineKey Y = new LineKey(1, "Y", "main");
    private static final LineKey OTHER_PC = new LineKey(2, "X", "main");
    private static final LineKey FIX = new LineKey(1, "X", "fix/a");

    private static final LandingState NOT_PUSHED = new LandingState(Kind.NOT_PUSHED, null, null);
    private static final LandingState NOT_LANDED = new LandingState(Kind.NOT_LANDED, null, null);
    private static final LandingState LANDED = new LandingState(Kind.LANDED, "main", null);

    private static final int DAY = 24 * 60;

    private final InMemoryCardStore store = new InMemoryCardStore();
    private final Card card = store.create(CardFixtures.implementingCard(), "시험");

    // ---- 단계와 끝냄 ----

    @ParameterizedTest
    @EnumSource(value = TaskStatus.class, names = {"INTERVIEWING", "DESIGNING", "IMPLEMENTING"})
    void 단계를_바꾸면_그_단계로_고정한다(TaskStatus to) {
        CardActions.stage(card, to, Map.of(), at(100));

        assertThat(card.status).isEqualTo(to);
        assertThat(card.stagePinned).isTrue();
        assertThat(card.handAdjusted).isTrue();
        assertThat(card.key).as("자리는 그대로").isEqualTo("c:1:X");
    }

    @Test
    void 인터뷰중_디자인중_구현중이_아닌_단계로는_못_바꾼다() {
        for (TaskStatus to : EnumSet.complementOf(EnumSet.of(INTERVIEWING, DESIGNING, IMPLEMENTING))) {
            assertRejected(HttpStatus.BAD_REQUEST, "단계는 인터뷰중·디자인중·구현중으로만 바꿀 수 있습니다",
                    () -> CardActions.stage(card, to, Map.of(), at(100)));
        }
    }

    @Test
    void 단계를_바꾸면_올라간_줄의_커밋만_지난_일이_된다() {
        committed(card, X, 10);
        committed(card, Y, 20);
        committed(card, OTHER_PC, 30);
        committed(card, FIX, 40);

        CardActions.stage(card, INTERVIEWING, Map.of(X, LANDED, Y, NOT_PUSHED, OTHER_PC, NOT_LANDED), at(100));

        assertThat(card.lines.get(X).baseAt).isEqualTo(at(10));
        assertThat(card.ownLine(X)).isEmpty();
        assertThat(card.lines.values()).filteredOn(line -> !line.key.equals(X))
                .allSatisfy(line -> assertThat(card.ownLine(line.key)).as("안 올렸거나 모르는 커밋은 잊지 않는다").isPresent());
    }

    @Test
    void 줄의_기준_시각은_낮추지_않는다() {
        committed(card, X, 10).baseAt = at(30);

        CardActions.stage(card, INTERVIEWING, Map.of(X, LANDED), at(100));

        assertThat(card.lines.get(X).baseAt).isEqualTo(at(30));
    }

    @Test
    void 단계를_바꾸면_그때_물은_MR을_적은_뒤에_고정한다() {
        committed(card, FIX, 10);
        card.mrIid = 3;
        card.mrState = MrState.OPEN;
        Mr merged = new Mr(3, "https://git.example.com/group/alpha/-/merge_requests/3", MrState.MERGED, "main",
                "MR 3의 제목");

        CardActions.stage(card, DESIGNING, Map.of(FIX, new LandingState(Kind.LANDED, "main", merged)), at(100));

        assertThat(card.mrState).as("지난 일이 된 줄은 다시 묻지 않는다").isEqualTo(MrState.MERGED);
        assertThat(card.ownLine(FIX)).isEmpty();
        assertThat(card.status).isEqualTo(DESIGNING);
        assertThat(card.stagePinned).isTrue();
    }

    @Test
    void 끝내면_closedAt을_적고_자리를_비운다() {
        edited(card, X, 10);

        CardActions.finish(card, at(100));

        assertThat(card.status).isEqualTo(CLOSED);
        assertThat(card.closedAt).isEqualTo(at(100));
        assertThat(card.key).isNull();
    }

    @Test
    void 끝난_카드는_단계를_바꾸거나_다시_끝낼_수_없다() {
        committed(card, X, 10);
        CardActions.finish(card, at(100));

        assertRejected(HttpStatus.CONFLICT, "이미 작업종료인 작업입니다",
                () -> CardActions.stage(card, INTERVIEWING, Map.of(X, LANDED), at(110)));
        assertRejected(HttpStatus.CONFLICT, "이미 작업종료인 작업입니다", () -> CardActions.finish(card, at(110)));
    }

    // ---- 다시 열기 ----

    @Test
    void 다시_열면_구현중이고_자리를_되찾는다() {
        committed(card, X, 10);
        CardActions.finish(card, at(100));

        CardActions.reopen(card, Optional.empty(), Map.of(), at(110));

        assertThat(card.status).isEqualTo(IMPLEMENTING);
        assertThat(card.closedAt).isNull();
        assertThat(card.key).isEqualTo("c:1:X");
        assertThat(card.stagePinned).isTrue();
        assertThat(card.handAdjusted).isTrue();
    }

    @Test
    void 다시_연_카드는_올라간_커밋으로_다시_끝나지_않는다() {
        committed(card, X, 10);
        CompletionRule.apply(card, Map.of(X, LANDED), List.of(), at(100));
        assertThat(card.status).isEqualTo(CLOSED);

        CardActions.reopen(card, Optional.empty(), Map.of(X, LANDED), at(110));
        CompletionRule.apply(card, Map.of(X, LANDED), List.of(), at(1000));
        assertThat(card.status).isEqualTo(IMPLEMENTING);

        committed(card, X, 1010);
        CompletionRule.apply(card, Map.of(X, LANDED), List.of(), at(2000));
        assertThat(card.status).as("다시 연 뒤의 커밋이 올라가면").isEqualTo(CLOSED);
    }

    @Test
    void 끝난_카드만_다시_연다() {
        assertRejected(HttpStatus.CONFLICT, "작업종료 상태에서만 다시 열 수 있습니다 (현재: 구현중)",
                () -> CardActions.reopen(card, Optional.empty(), Map.of(), at(100)));
    }

    @Test
    void 자리에_열린_카드가_있으면_다시_열지_않는다() {
        committed(card, X, 10);
        CardActions.finish(card, at(100));
        store.save(card, null);
        Card holder = store.create(CardFixtures.implementingCard(), "시험");

        assertRejected(HttpStatus.CONFLICT, "같은 자리에 열린 작업 #" + holder.taskId + "이 있습니다",
                () -> CardActions.reopen(card, Optional.of(holder), Map.of(X, LANDED), at(110)));
    }

    @Test
    void 줄이_없는_카드도_다시_열린다() {
        CardActions.finish(card, at(100));

        assertThat(CardActions.keyOf(card)).isEmpty();
        CardActions.reopen(card, Optional.empty(), Map.of(), at(110));

        assertThat(card.status).isEqualTo(IMPLEMENTING);
        assertThat(card.key).isNull();
    }

    @Test
    void 자리는_가장_최근_줄이_정한다() {
        CardLine blank = new CardLine(OTHER_PC);
        card.lines.put(OTHER_PC, blank);
        assertThat(CardActions.keyOf(card)).as("한 일이 없는 줄이라도 있으면 그 줄").contains("c:2:X");

        committed(card, X, 10);
        assertThat(CardActions.keyOf(card)).as("커밋한 줄").contains("c:1:X");
        edited(card, FIX, 20);
        assertThat(CardActions.keyOf(card)).as("그 뒤에 고친 줄").contains("b:fix/a");
        committed(card, Y, 20);
        assertThat(CardActions.keyOf(card)).as("같은 때면 먼저 적힌 줄").contains("b:fix/a");
        committed(card, Y, 21);
        assertThat(CardActions.keyOf(card)).as("그 뒤에 커밋한 줄").contains("c:1:Y");
    }

    // ---- 제목과 지우기 ----

    @Test
    void 사람이_적은_제목은_어느_출처보다_높고_다시_고칠_수_있다() {
        card.title = "기록 도구의 제목";
        card.titleSource = TitleSource.TOOL;

        CardActions.rename(card, "로그인 개선");
        assertThat(card.title).isEqualTo("로그인 개선");
        assertThat(card.titleSource).isEqualTo(TitleSource.HUMAN);

        CardActions.rename(card, "로그인 문구 수정");
        assertThat(card.title).isEqualTo("로그인 문구 수정");
    }

    @Test
    void 지운_뒤_세션마다_기억이_남는다() {
        SessionState here = attached(1, "S1");
        SessionState there = attached(2, "S8");
        there.removedAt = at(10);
        there.removedLiftedAt = at(20);
        there.removedCatalogId = 9L;
        there.removedTaskId = 99L;

        List<SessionState> changed = CardActions.remove(card, List.of(here, there), at(100));

        assertThat(card.removed).isTrue();
        assertThat(card.removedReason).isEqualTo(RemovedReason.USER);
        assertThat(card.key).isNull();
        assertThat(changed).containsExactly(here, there).allSatisfy(session -> {
            assertThat(session.removedAt).isEqualTo(at(100));
            assertThat(session.removedCatalogId).isEqualTo(card.repo.catalogId());
            assertThat(session.removedTaskId).isEqualTo(card.taskId);
            assertThat(session.removedLiftedAt).as("앞서 지운 카드에서 풀린 때는 지난 이야기").isNull();
        });
    }

    @Test
    void 끝난_카드도_지운다() {
        CardActions.finish(card, at(100));

        CardActions.remove(card, List.of(), at(110));

        assertThat(card.removed).isTrue();
        assertThat(card.closedAt).as("끝난 때는 그대로").isEqualTo(at(100));
    }

    @Test
    void 손댄_카드는_14일이_지나도_안_지워진다() {
        CardActions.stage(card, DESIGNING, Map.of(), at(10));

        CompletionRule.expire(card, at(100 * DAY));

        assertThat(card.removed).isFalse();
    }

    // ---- 도우미 ----

    private SessionState attached(long deviceId, String sessionId) {
        SessionState session = new SessionState(deviceId, sessionId);
        session.taskId = card.taskId;
        return session;
    }

    /** 거절하면 카드의 어느 칸도 바뀌지 않는다. */
    private void assertRejected(HttpStatus status, String message, ThrowingCallable action) {
        store.save(card, null);
        assertThatThrownBy(action).isInstanceOfSatisfying(TaskException.class,
                e -> assertThat(e.getStatus()).isEqualTo(status)).hasMessage(message);
        assertThat(card).usingRecursiveComparison().isEqualTo(store.find(card.taskId).orElseThrow());
    }
}
