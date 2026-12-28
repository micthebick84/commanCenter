package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.MrState;
import com.hamonsoft.netismaker.entity.RemovedReason;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.entity.TitleSource;
import com.hamonsoft.netismaker.entity.WorkActivity;
import com.hamonsoft.netismaker.workrecord.CompletionRule.Decision;
import com.hamonsoft.netismaker.workrecord.LandingState.Kind;
import com.hamonsoft.netismaker.workrecord.LandingState.Mr;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static com.hamonsoft.netismaker.entity.TaskStatus.CLOSED;
import static com.hamonsoft.netismaker.entity.TaskStatus.DESIGNING;
import static com.hamonsoft.netismaker.entity.TaskStatus.IMPLEMENTING;
import static com.hamonsoft.netismaker.entity.TaskStatus.INTERVIEWING;
import static com.hamonsoft.netismaker.entity.TaskStatus.PR_CREATED;
import static com.hamonsoft.netismaker.workrecord.CardFixtures.at;
import static com.hamonsoft.netismaker.workrecord.CardFixtures.committed;
import static com.hamonsoft.netismaker.workrecord.CardFixtures.edited;
import static org.assertj.core.api.Assertions.assertThat;

class CompletionRuleTest {

    private static final LineKey X = new LineKey(1, "X", "main");
    private static final LineKey Y = new LineKey(1, "Y", "main");
    private static final LineKey FIX_A = new LineKey(1, "X", "fix/a");
    private static final LineKey FIX_B = new LineKey(1, "X", "fix/b");

    private static final LandingState NOT_PUSHED = new LandingState(Kind.NOT_PUSHED, null, null);
    private static final LandingState NOT_LANDED = new LandingState(Kind.NOT_LANDED, null, null);
    private static final LandingState LANDED = new LandingState(Kind.LANDED, "main", null);
    private static final LandingState UNKNOWN = new LandingState(Kind.UNKNOWN, null, null);

    private static final Decision UNCHANGED = new Decision(false, null);

    private static final int HOUR = 60;
    private static final int DAY = 24 * HOUR;

    private final InMemoryCardStore store = new InMemoryCardStore();
    private final Map<LineKey, LandingState> landing = new HashMap<>();
    private final List<SessionState> attached = new ArrayList<>();
    private final Card card = store.create(CardFixtures.implementingCard(), "시험");

    // ---- 올라갔는지 ----

    @Test
    void 알_수_없는_줄이_있으면_안_끝난다() {
        committed(card, X, 10);
        committed(card, Y, 20);
        landing.putAll(Map.of(X, LANDED, Y, UNKNOWN));
        check(1000);
        assertThat(card.status).isEqualTo(IMPLEMENTING);
        assertThat(card.lines.get(X).landedBranch).as("아는 줄은 적는다").isEqualTo("main");

        landing.remove(Y);
        check(1005);
        assertThat(card.status).as("답이 빠진 줄도 모르는 줄").isEqualTo(IMPLEMENTING);

        landing.put(Y, LANDED);
        check(1010);
        assertThat(card.status).isEqualTo(CLOSED);
    }

    @Test
    void 올라간_것으로_알던_줄도_지금_모르면_안_끝난다() {
        committed(card, X, 10);
        landing.put(X, LANDED);
        check(20);
        landing.put(X, UNKNOWN);

        assertThat(check(1000)).isEqualTo(UNCHANGED);

        assertThat(card.status).isEqualTo(IMPLEMENTING);
        assertThat(card.lines.get(X).landedAt).as("알던 것은 그대로 둔다").isEqualTo(at(20));
    }

    @Test
    void 하나도_모르면_단계도_그대로다() {
        committed(card, FIX_A, 10);
        card.mrIid = 3;
        card.mrState = MrState.OPEN;
        landing.put(FIX_A, UNKNOWN);

        assertThat(check(1000)).isEqualTo(UNCHANGED);

        assertThat(card.status).isEqualTo(IMPLEMENTING);
    }

    @Test
    void 아직_안_올린_줄이_있으면_안_끝난다() {
        committed(card, X, 10);
        committed(card, Y, 20);
        landing.putAll(Map.of(X, LANDED, Y, NOT_PUSHED));
        check(1000);
        assertThat(card.status).as("push 안 함").isEqualTo(IMPLEMENTING);

        landing.put(Y, NOT_LANDED);
        check(1005);
        assertThat(card.status).as("push만 함").isEqualTo(IMPLEMENTING);
    }

    @Test
    void 내_커밋이_없으면_안_끝난다() {
        card.baseAt = at(10);
        committed(card, X, 10);
        landing.put(X, LANDED);

        assertThat(check(1000)).isEqualTo(UNCHANGED);

        assertThat(card.status).as("기준 시각까지의 커밋은 앞일의 것").isEqualTo(IMPLEMENTING);
    }

    @Test
    void 올라간_때는_처음_안_때이고_아니라는_답이_오면_비운다() {
        committed(card, X, 10);
        landing.put(X, LANDED);
        check(20);
        check(25);
        assertThat(card.lines.get(X).landedAt).isEqualTo(at(20));

        committed(card, X, 30);
        landing.put(X, NOT_PUSHED);
        check(35);
        assertThat(card.lines.get(X).landedAt).isNull();
        assertThat(card.lines.get(X).landedBranch).isNull();
    }

    @Test
    void 병합된_MR의_대상이_기본_브랜치가_아니어도_끝난다() {
        committed(card, FIX_A, 10);
        landing.put(FIX_A, new LandingState(Kind.LANDED, "site/a", mr(3, MrState.MERGED, "site/a")));

        assertThat(check(1000)).isEqualTo(new Decision(true, "커밋이 모두 site/a에 들어감"));

        assertThat(card.status).isEqualTo(CLOSED);
        assertThat(card.mrState).isEqualTo(MrState.MERGED);
        assertThat(card.mrTarget).isEqualTo("site/a");
    }

    // ---- 나머지 조건 ----

    @Test
    void 끝나면_closedAt과_빈_열쇠() {
        committed(card, X, 10);
        landing.put(X, LANDED);

        assertThat(check(1000)).isEqualTo(new Decision(true, "커밋이 모두 main에 들어감"));

        assertThat(card.status).isEqualTo(CLOSED);
        assertThat(card.closedAt).isEqualTo(at(1000));
        assertThat(card.key).isNull();
    }

    @Test
    void _59분은_안_끝나고_60분은_끝난다() {
        committed(card, X, 100);
        landing.put(X, LANDED);

        check(159);
        assertThat(card.status).isEqualTo(IMPLEMENTING);
        check(160);
        assertThat(card.status).isEqualTo(CLOSED);
    }

    @Test
    void 조용한_시간은_내_커밋이_없는_줄의_수정부터도_센다() {
        committed(card, X, 100);
        edited(card, Y, 130).dirty = false;
        landing.put(X, LANDED);

        check(189);
        assertThat(card.status).isEqualTo(IMPLEMENTING);
        check(190);
        assertThat(card.status).isEqualTo(CLOSED);
    }

    @Test
    void 자리를_내준_카드는_60분을_기다리지_않는다() {
        committed(card, X, 100);
        landing.put(X, LANDED);
        card.key = null;

        check(101);
        assertThat(card.status).isEqualTo(CLOSED);
    }

    @Test
    void 커밋_안_한_수정이_있으면_안_끝난다() {
        committed(card, X, 10);
        edited(card, Y, 20);
        landing.put(X, LANDED);
        check(1000);
        assertThat(card.status).isEqualTo(IMPLEMENTING);

        card.key = null;
        check(1005);
        assertThat(card.status).as("자리를 내준 카드도").isEqualTo(IMPLEMENTING);
    }

    @ParameterizedTest
    @EnumSource(value = WorkActivity.class, names = {"WORKING", "ASKING"})
    void _12시간_넘은_작업_중은_무시한다(WorkActivity activity) {
        committed(card, X, 10);
        landing.put(X, LANDED);
        SessionState session = attach(activity, 20);

        check(20 + 12 * HOUR);
        assertThat(card.status).as("꼭 12시간은 넘지 않은 것").isEqualTo(IMPLEMENTING);
        session.activityAt = null;
        check(20 + 12 * HOUR + 1);
        assertThat(card.status).as("언제인지 모르면 넘었는지도 모른다").isEqualTo(IMPLEMENTING);
        session.activityAt = at(20);
        check(20 + 12 * HOUR + 1);
        assertThat(card.status).isEqualTo(CLOSED);
    }

    @Test
    void 쉬는_세션은_막지_않는다() {
        committed(card, X, 10);
        landing.put(X, LANDED);
        attach(WorkActivity.IDLE, 999);

        check(1000);
        assertThat(card.status).isEqualTo(CLOSED);
    }

    @Test
    void 진행_수를_알면_다_차야_끝난다() {
        CardLine line = committed(card, X, 10);
        landing.put(X, LANDED);
        steps(line, 3, 7, 20);
        check(1000);
        assertThat(card.status).isEqualTo(IMPLEMENTING);

        steps(line, 7, 7, 20);
        check(1005);
        assertThat(card.status).isEqualTo(CLOSED);
    }

    @Test
    void 앞일의_진행_수는_덜_차도_끝난다() {
        CardLine line = committed(card, X, 30);
        landing.put(X, LANDED);
        steps(line, 3, 7, 20);
        line.stepsBaseAt = at(20);

        check(1000);
        assertThat(card.status).isEqualTo(CLOSED);
    }

    @Test
    void 카드와_줄이_세기_시작한_뒤의_진행_수만_센다() {
        assertThat(CompletionRule.countsSteps(at(20), null, null)).isTrue();
        assertThat(CompletionRule.countsSteps(at(20), at(19), at(19))).isTrue();
        assertThat(CompletionRule.countsSteps(at(20), at(20), null)).as("카드와 같은 때").isFalse();
        assertThat(CompletionRule.countsSteps(at(20), null, at(20))).as("줄과 같은 때").isFalse();
        assertThat(CompletionRule.countsSteps(null, null, null)).as("진행 수가 없음").isFalse();
    }

    // ---- MR과 단계 ----

    @ParameterizedTest
    @EnumSource(value = TaskStatus.class, names = {"INTERVIEWING", "DESIGNING", "IMPLEMENTING"})
    void 열린_MR이_있으면_PR생성이고_MR을_적는다(TaskStatus before) {
        card.status = before;
        committed(card, FIX_A, 10);
        landing.put(FIX_A, notLanded(mr(3, MrState.OPEN, "main")));

        assertThat(check(100)).isEqualTo(new Decision(true, "MR !3 열림"));

        assertThat(card.status).isEqualTo(PR_CREATED);
        assertThat(card.mrIid).isEqualTo(3);
        assertThat(card.mrUrl).isEqualTo("https://git.example.com/group/alpha/-/merge_requests/3");
        assertThat(card.mrTarget).isEqualTo("main");
        assertThat(card.mrState).isEqualTo(MrState.OPEN);
        assertThat(card.title).isEqualTo("MR 3의 제목");
        assertThat(card.titleSource).isEqualTo(TitleSource.MR);
        assertThat(check(105)).as("같은 답").isEqualTo(UNCHANGED);
    }

    @Test
    void MR_제목은_더_높은_출처의_제목을_덮지_않는다() {
        card.title = "사람이 적은 제목";
        card.titleSource = TitleSource.HUMAN;
        committed(card, FIX_A, 10);
        landing.put(FIX_A, notLanded(mr(3, MrState.OPEN, "main")));

        check(100);
        assertThat(card.title).isEqualTo("사람이 적은 제목");
    }

    @Test
    void 고정한_단계는_열린_MR이_그대로면_안_바뀐다() {
        committed(card, FIX_A, 10);
        landing.put(FIX_A, notLanded(mr(3, MrState.OPEN, "main")));
        check(100);
        card.status = DESIGNING;
        card.stagePinned = true;

        assertThat(check(105)).isEqualTo(UNCHANGED);

        assertThat(card.status).isEqualTo(DESIGNING);
        assertThat(card.stagePinned).isTrue();
    }

    @Test
    void MR_상태가_바뀌면_고정이_풀린다() {
        committed(card, FIX_A, 10);
        landing.put(FIX_A, NOT_PUSHED);
        card.stagePinned = true;
        check(100);
        assertThat(card.stagePinned).as("MR이 없음").isTrue();

        landing.put(FIX_A, notLanded(mr(3, MrState.OPEN, "main")));
        check(105);
        assertThat(card.stagePinned).as("MR이 열림").isFalse();
        assertThat(card.status).isEqualTo(PR_CREATED);

        card.status = DESIGNING;
        card.stagePinned = true;
        landing.put(FIX_A, notLanded(mr(3, MrState.CLOSED, "main")));
        check(110);
        assertThat(card.stagePinned).as("MR이 닫힘").isFalse();
        assertThat(card.status).as("사람이 PR생성에서 옮겨 둔 단계").isEqualTo(DESIGNING);
    }

    @Test
    void 고정이어도_끝난다() {
        committed(card, X, 10);
        landing.put(X, LANDED);
        card.status = INTERVIEWING;
        card.stagePinned = true;

        check(1000);
        assertThat(card.status).isEqualTo(CLOSED);
    }

    @Test
    void MR이_닫히면_구현중으로_돌아온다() {
        committed(card, FIX_A, 10);
        landing.put(FIX_A, notLanded(mr(3, MrState.OPEN, "main")));
        check(100);
        landing.put(FIX_A, notLanded(mr(3, MrState.CLOSED, "main")));

        assertThat(check(105)).isEqualTo(new Decision(true, "MR !3 닫힘(병합 안 됨)"));

        assertThat(card.status).isEqualTo(IMPLEMENTING);
    }

    /** 그 MR이 GitLab에서 지워졌거나, 그 줄이 지난 일이 되어 더 묻지 않으면 이렇게 된다. */
    @Test
    void 적힌_MR이_열림이어도_이번_답에_MR이_없으면_PR생성으로_옮기지_않는다() {
        committed(card, FIX_A, 10);
        card.mrIid = 3;
        card.mrState = MrState.OPEN;
        landing.put(FIX_A, NOT_LANDED);

        assertThat(check(100)).isEqualTo(UNCHANGED);
        assertThat(card.status).isEqualTo(IMPLEMENTING);

        card.status = PR_CREATED;
        assertThat(check(105)).as("이미 PR생성인 카드").isEqualTo(UNCHANGED);
    }

    /** 수정을 되돌리고 떠난 브랜치의 커밋이, 그 카드가 다른 브랜치의 일로 끝난 뒤에 도착하면 이렇게 된다. */
    @Test
    void MR이_둘이면_열린_것을_적고_다음_확인에서도_그대로다() {
        committed(card, FIX_A, 10);
        committed(card, FIX_B, 20);
        landing.put(FIX_A, notLanded(mr(3, MrState.OPEN, "main")));
        landing.put(FIX_B, new LandingState(Kind.LANDED, "main", mr(5, MrState.MERGED, "main")));
        check(1000);
        assertThat(card.status).isEqualTo(PR_CREATED);
        assertThat(card.mrIid).isEqualTo(3);

        card.status = IMPLEMENTING;
        card.stagePinned = true;
        assertThat(check(1005)).as("고정이 저절로 풀리지 않는다").isEqualTo(UNCHANGED);

        landing.put(FIX_A, new LandingState(Kind.LANDED, "main", mr(3, MrState.MERGED, "main")));
        check(1010);
        assertThat(card.mrIid).as("둘 다 병합됐으면 번호가 큰 것").isEqualTo(5);
        assertThat(card.status).isEqualTo(CLOSED);
    }

    @Test
    void 병합된_MR이_닫힌_MR보다_먼저다() {
        committed(card, FIX_A, 10);
        committed(card, FIX_B, 20);
        landing.put(FIX_A, new LandingState(Kind.LANDED, "main", mr(3, MrState.MERGED, "main")));
        landing.put(FIX_B, notLanded(mr(5, MrState.CLOSED, "main")));

        check(100);
        assertThat(card.mrIid).isEqualTo(3);
        assertThat(card.mrState).isEqualTo(MrState.MERGED);
    }

    @Test
    void 알던_MR이_닫히면_병합된_다른_MR이_있어도_구현중으로_돌아온다() {
        committed(card, FIX_A, 10);
        committed(card, FIX_B, 20);
        landing.put(FIX_A, notLanded(mr(3, MrState.OPEN, "main")));
        landing.put(FIX_B, new LandingState(Kind.LANDED, "main", mr(5, MrState.MERGED, "main")));
        check(100);
        landing.put(FIX_A, notLanded(mr(3, MrState.CLOSED, "main")));

        assertThat(check(105)).isEqualTo(new Decision(true, "MR !3 닫힘(병합 안 됨)"));

        assertThat(card.status).isEqualTo(IMPLEMENTING);
        assertThat(card.mrIid).as("카드에는 병합된 것을 적는다").isEqualTo(5);
    }

    @Test
    void 알던_MR이_닫혀도_다른_MR이_열려_있으면_PR생성이다() {
        committed(card, FIX_A, 10);
        committed(card, FIX_B, 20);
        landing.putAll(Map.of(FIX_A, NOT_PUSHED, FIX_B, notLanded(mr(5, MrState.OPEN, "main"))));
        check(100);
        landing.put(FIX_A, notLanded(mr(3, MrState.OPEN, "main")));
        landing.put(FIX_B, notLanded(mr(5, MrState.CLOSED, "main")));

        assertThat(check(105)).isEqualTo(new Decision(true, null));

        assertThat(card.status).isEqualTo(PR_CREATED);
        assertThat(card.mrIid).isEqualTo(3);
    }

    @ParameterizedTest
    @CsvSource({"MERGED, DESIGNING, true", "CLOSED, PR_CREATED, false"})
    void 알던_MR을_묻지_못했으면_다른_줄의_MR로_바꾸지_않는다(MrState other, TaskStatus stage, boolean pinned) {
        committed(card, FIX_A, 10);
        committed(card, FIX_B, 20);
        landing.putAll(Map.of(FIX_A, notLanded(mr(3, MrState.OPEN, "main")), FIX_B, NOT_PUSHED));
        check(100);
        card.status = stage;
        card.stagePinned = pinned;
        landing.putAll(Map.of(FIX_A, UNKNOWN, FIX_B, new LandingState(Kind.LANDED, "main", mr(5, other, "main"))));

        Decision decision = check(1000);

        assertThat(card.status).isEqualTo(stage);
        assertThat(card.stagePinned).isEqualTo(pinned);
        assertThat(card.mrIid).isEqualTo(3);
        assertThat(card.mrState).isEqualTo(MrState.OPEN);
        assertThat(card.lines.get(FIX_B).landedBranch).as("아는 줄은 적는다").isEqualTo("main");
        assertThat(decision).isEqualTo(new Decision(true, null));
    }

    @Test
    void 알던_MR의_답이_왔으면_모르는_줄이_있어도_따라간다() {
        committed(card, FIX_A, 10);
        committed(card, FIX_B, 20);
        landing.putAll(Map.of(FIX_A, notLanded(mr(3, MrState.OPEN, "main")), FIX_B, UNKNOWN));
        assertThat(check(100)).as("아직 적힌 MR이 없음").isEqualTo(new Decision(true, "MR !3 열림"));

        landing.put(FIX_A, notLanded(mr(3, MrState.CLOSED, "main")));
        assertThat(check(105)).isEqualTo(new Decision(true, "MR !3 닫힘(병합 안 됨)"));
    }

    @Test
    void 끝났거나_지운_카드는_그대로다() {
        committed(card, X, 10);
        landing.put(X, LANDED);
        check(1000);
        landing.put(X, NOT_PUSHED);
        assertThat(check(2000)).as("끝난 카드").isEqualTo(UNCHANGED);

        landing.put(X, LANDED);
        card.status = IMPLEMENTING;
        card.closedAt = null;
        card.removed = true;
        card.removedReason = RemovedReason.USER;
        assertThat(check(2005)).as("지운 카드").isEqualTo(UNCHANGED);
        assertThat(expire(100 * DAY)).as("지운 카드").isEqualTo(UNCHANGED);
    }

    // ---- 아무것도 하지 않은 카드 ----

    @Test
    void 빈_카드는_신호_없이_14일이_지나면_지워진다() {
        card.lastSignalAt = at(5);

        assertThat(expire(5 + 14 * DAY - 1)).isEqualTo(UNCHANGED);
        assertThat(expire(5 + 14 * DAY)).isEqualTo(new Decision(true, "14일 동안 신호 없음"));

        assertThat(card.removed).isTrue();
        assertThat(card.removedReason).isEqualTo(RemovedReason.EXPIRED);
        assertThat(card.key).isNull();
    }

    @Test
    void 한_일이_있는_카드는_14일이_지나도_남는다() {
        committed(card, X, 10);
        assertThat(expire(100 * DAY)).isEqualTo(UNCHANGED);

        card.baseAt = at(10);
        edited(card, Y, 20);
        assertThat(expire(100 * DAY)).as("커밋 안 한 수정").isEqualTo(UNCHANGED);
    }

    @Test
    void 사람이_제목을_바꾼_빈_카드는_14일이_지나도_남는다() {
        card.lastSignalAt = at(5);
        CardActions.rename(card, "다음 주에 할 일");
        assertThat(expire(100 * DAY)).isEqualTo(UNCHANGED);

        card.titleSource = TitleSource.TOOL;
        assertThat(expire(100 * DAY).changed()).as("사람이 쓴 제목이 아니면").isTrue();
    }

    // ---- 도우미 ----

    private static void steps(CardLine line, int done, int total, int t) {
        line.stepsDone = done;
        line.stepsTotal = total;
        line.stepsAt = at(t);
    }

    private SessionState attach(WorkActivity activity, int t) {
        SessionState session = new SessionState(1, "S" + attached.size());
        session.taskId = card.taskId;
        session.activity = activity;
        session.activityAt = at(t);
        attached.add(session);
        return session;
    }

    private static Mr mr(int iid, MrState state, String target) {
        return new Mr(iid, "https://git.example.com/group/alpha/-/merge_requests/" + iid, state, target,
                "MR " + iid + "의 제목");
    }

    private static LandingState notLanded(Mr mr) {
        return new LandingState(Kind.NOT_LANDED, null, mr);
    }

    private Decision check(int t) {
        return verified(() -> CompletionRule.apply(card, landing, attached, at(t)));
    }

    private Decision expire(int t) {
        return verified(() -> CompletionRule.expire(card, at(t)));
    }

    /** 고쳤다는 답이 실제로 고친 것과 맞는지 언제나 함께 본다. 틀리면 저장이 빠지거나 헛저장이 된다. */
    private Decision verified(Supplier<Decision> rule) {
        store.save(card, null);
        Card before = store.find(card.taskId).orElseThrow();
        Decision decision = rule.get();
        if (decision.changed()) assertThat(card).usingRecursiveComparison().isNotEqualTo(before);
        else assertThat(card).usingRecursiveComparison().isEqualTo(before);
        return decision;
    }
}
