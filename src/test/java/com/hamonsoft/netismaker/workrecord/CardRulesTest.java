package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.RemovedReason;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.entity.TitleSource;
import com.hamonsoft.netismaker.entity.WorkActivity;
import com.hamonsoft.netismaker.workrecord.CardRules.Outcome;
import com.hamonsoft.netismaker.workrecord.CardStore.LiveTask;
import com.hamonsoft.netismaker.workrecord.InMemoryCardStore.History;
import com.hamonsoft.netismaker.workrecord.InMemoryCardStore.State;
import com.hamonsoft.netismaker.workrecord.wire.IngestReply.Code;
import com.hamonsoft.netismaker.workrecord.wire.Snapshot.Item;
import com.hamonsoft.netismaker.workrecord.wire.Snapshot.LineSignal;
import com.hamonsoft.netismaker.workrecord.wire.Snapshot.SessionSignal;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import static com.hamonsoft.netismaker.entity.TaskStatus.CLOSED;
import static com.hamonsoft.netismaker.entity.TaskStatus.DESIGNING;
import static com.hamonsoft.netismaker.entity.TaskStatus.IMPLEMENTING;
import static com.hamonsoft.netismaker.entity.TaskStatus.INTERVIEWING;
import static com.hamonsoft.netismaker.entity.TaskStatus.PR_CREATED;
import static com.hamonsoft.netismaker.workrecord.CardFixtures.at;
import static org.assertj.core.api.Assertions.assertThat;

class CardRulesTest {

    private static final String USER = "user1";
    private static final long PC = 1;

    /** 레포 표시(해시) 대신 쓰는 이름. */
    private static final String ALPHA = "alpha";
    private static final String BETA = "beta";

    private static final long SYMPHONY = 12;
    private static final String SYMPHONY_BRANCH = "netismaker/task-12-login";

    private final Map<String, CardRepo> catalog = new HashMap<>(Map.of(
            ALPHA, CardFixtures.REPO,
            BETA, new CardRepo(2, "베타", "group/beta", "https://git.example.com/group/beta.git", "main")));
    private final InMemoryCardStore store = new InMemoryCardStore();
    private final CardRules rules = new CardRules(store, hash -> Optional.ofNullable(catalog.get(hash)), 30);
    private long seq;

    // ---- 순번과 되풀이 ----

    @Test
    void 같은_신호를_두_번_받아도_카드와_이력이_그대로() {
        Session s1 = new Session("S1");
        Session s2 = new Session("S2");
        Line x = new Line("X", "main");
        Line y = new Line("Y", "fix/a");

        sendRepeatedly(10, s1.plan(10, "로그인 개선"));
        sendRepeatedly(20, s2.exec(20));
        sendRepeatedly(30, s2, x.edited("S2", 30));
        sendRepeatedly(40, s2.report(40, "로그인 오류 수정", "문구를 고침"), x.committed(40, "fix: 로그인"));
        sendRepeatedly(50, s2.newJob(50, null, null));
        sendRepeatedly(60, s2, x, y.edited("S2", 60));
        sendRepeatedly(70, s1.interview(70), x, y);

        assertThat(store.cards()).extracting(c -> c.key).containsExactly("c:1:X", "b:fix/a", "s:1:S1");
    }

    /** 한 번 받은 뒤, 똑같은 토막과 순번만 커진 같은 값을 다시 받는다. */
    private void sendRepeatedly(int t, Session session, Line... lines) {
        Item item = item(t, session, lines);
        apply(item, t);
        State once = store.state();

        apply(item, t);
        assertThat(store.state()).usingRecursiveComparison().isEqualTo(once);

        apply(item(t, session, lines), t);
        assertThat(store.state()).usingRecursiveComparison().ignoringFieldsMatchingRegexes(".*\\bseq").isEqualTo(once);
    }

    @Test
    void 순번이_작은_줄은_버리고_활동은_그대로() {
        Session s1 = new Session("S1");
        Line x = new Line("X", "main").edited("S1", 20);
        apply(new Item(10, s1.signal(20), List.of(x.signal(10))), 20);

        s1.activity = WorkActivity.IDLE;
        x.dirty = false;
        apply(new Item(5, s1.signal(15), List.of(x.signal(5))), 30);
        apply(new Item(6, s1.signal(16), List.of(x.edited("S1", 25).signal(6))), 31);

        assertThat(card(1).lines.values()).singleElement().satisfies(line -> {
            assertThat(line.seq).isEqualTo(10);
            assertThat(line.dirty).isTrue();
            assertThat(line.editedAt).isEqualTo(at(20));
        });
        assertThat(session("S1").activity).isEqualTo(WorkActivity.WORKING);
        assertThat(session("S1").activityAt).isEqualTo(at(20));
        assertThat(session("S1").seq).isEqualTo(10);
    }

    @Test
    void 다른_세션_건에_든_옛_줄은_무시() {
        Line x = new Line("X", "main").edited("S1", 10);
        LineSignal old = x.signal(1);
        apply(new Item(8, new Session("S1").signal(20), List.of(x.committed(20, "fix: 로그인").signal(7))), 20);

        apply(new Item(9, new Session("S2").signal(12), List.of(old)), 30);

        assertThat(card(1).lines.values()).singleElement().satisfies(line -> {
            assertThat(line.seq).isEqualTo(7);
            assertThat(line.dirty).isFalse();
            assertThat(line.ownAt).isEqualTo(at(20));
        });
    }

    /** 아무것도 안 한 카드는 마지막 신호에서 14일이 지나면 지워진다. */
    @Test
    void 활동만_와도_카드의_마지막_신호가_올라간다() {
        Session s1 = new Session("S1").interview(10);
        send(11, s1);
        assertThat(card(1).lastSignalAt).as("만들 때").isEqualTo(at(11));
        send(20, s1);
        assertThat(card(1).lastSignalAt).as("붙은 세션의 활동").isEqualTo(at(20));

        Line x = new Line("X", "main").edited("S1", 30);
        send(30, s1, x);
        send(40, new Session("S2"), x);
        assertThat(card(1).lastSignalAt).as("다른 세션이 본 줄").isEqualTo(at(40));
    }

    // ---- 심포니 작업 브랜치 ----

    @Test
    void 살아_있는_심포니_작업_브랜치는_카드를_안_만들고_세션만_붙는다() {
        // 주소의 모양이 달라도 같은 레포다
        symphonyTask("git@git.example.com:group/alpha.git", true);
        Session s1 = new Session("S1");
        Line x = new Line("X", SYMPHONY_BRANCH).edited("S1", 10);
        send(10, s1, x);

        assertThat(store.cards()).isEmpty();
        assertThat(attached("S1")).isEqualTo(SYMPHONY);
        assertThat(store.linkedLine(SYMPHONY, new LineKey(PC, "X", SYMPHONY_BRANCH))).hasValueSatisfying(line -> {
            assertThat(line.editedAt).isEqualTo(at(10));
            assertThat(line.sessionId).isEqualTo("S1");
        });

        // 다른 폴더에서 새 일을 하다가 이미 아는 값을 또 봐도 그 작업으로 되돌아가지 않는다
        send(30, s1.interview(20), new Line("Y", "main").edited("S1", 30));
        send(40, s1, x);
        assertThat(attached("S1")).isEqualTo(card(1).taskId);
    }

    @Test
    void 살아_있는_심포니_작업_브랜치의_빈_카드는_합침() {
        symphonyTask(true);
        Session s1 = new Session("S1").interview(10);
        send(10, s1);
        Session s2 = new Session("S2").in(BETA).interview(11);
        send(11, s2);

        send(20, s1, new Line("X", SYMPHONY_BRANCH).edited("S1", 20));
        send(21, s2, new Line("Y", SYMPHONY_BRANCH).edited("S2", 21));

        assertMerged(card(1), SYMPHONY);
        assertThat(attached("S1")).isEqualTo(SYMPHONY);
        assertThat(card(2).open()).as("다른 레포의 빈 카드").isTrue();
        assertThat(attached("S2")).isEqualTo(SYMPHONY);
    }

    /** 커밋한 턴에 이어서 새 인터뷰를 시작하면 커밋과 인터뷰가 한 건으로 온다. */
    @Test
    void 심포니_작업_브랜치에_커밋하고_시작한_새_인터뷰는_합치지_않는다() {
        symphonyTask(true);
        Session s1 = new Session("S1");
        Line x = new Line("X", SYMPHONY_BRANCH).edited("S1", 10);
        send(10, s1, x);

        send(21, s1.interview(21), x.committed(20, "fix: 로그인"));
        assertThat(card(1).open()).isTrue();
        assertThat(attached("S1")).isEqualTo(card(1).taskId);
        assertThat(linked(x).ownAt).as("커밋은 그 작업에").isEqualTo(at(20));

        // 인터뷰를 하고도 그 브랜치를 고치면 그 작업을 이어 하는 것이다
        send(30, s1, x.edited("S1", 30));
        assertMerged(card(1), SYMPHONY);
        assertThat(attached("S1")).isEqualTo(SYMPHONY);
    }

    @Test
    void 심포니_작업에_이어_둔_줄도_작은_순번은_버린다() {
        symphonyTask(true);
        Line x = new Line("X", SYMPHONY_BRANCH).edited("S1", 10);
        LineSignal late = x.committed(20, "fix: 로그인").signal(5);
        // 커밋을 버려 근거 시각이 뒤로 갔다
        x.ownAt = null;
        apply(new Item(9, new Session("S1").interview(15).signal(30), List.of(x.signal(8))), 30);

        apply(new Item(6, new Session("S2").signal(25), List.of(late)), 31);

        assertThat(linked(x).seq).isEqualTo(8);
        assertThat(card(1).open()).isTrue();
        assertThat(attached("S1")).isEqualTo(card(1).taskId);

        // 새로 고친 것 없이 본 값에도 순번이 있다. 그보다 먼저 본 체크 수가 늦게 와도 되돌리지 않는다
        apply(new Item(21, new Session("S2").signal(40), List.of(x.steps(3, 7, 39).signal(20))), 40);
        apply(new Item(16, new Session("S3").signal(38), List.of(x.steps(2, 7, 37).signal(15))), 41);
        assertThat(linked(x).stepsDone).isEqualTo(3);
    }

    @Test
    void 끝난_심포니_작업에_이어_둔_줄도_작은_순번은_버린다() {
        symphonyTask(true);
        Line x = new Line("X", SYMPHONY_BRANCH).edited("S1", 10);
        LineSignal late = x.committed(20, "fix: 로그인").signal(10);
        // 커밋을 버려 근거 시각이 뒤로 갔다
        x.ownAt = null;
        apply(new Item(21, new Session("S1").signal(30), List.of(x.signal(20))), 30);
        symphonyTask(false);

        CardLine before = linked(x);
        apply(new Item(11, new Session("S2").signal(25), List.of(late)), 40);

        assertThat(store.cards()).isEmpty();
        assertThat(linked(x)).usingRecursiveComparison().isEqualTo(before);

        // 그 뒤에 만든 카드에 더 나중 값이 있으면 그보다 작은 순번도 버린다
        LineSignal dropped = x.edited("S2", 50).committed(60, "feat: 검색").signal(25);
        x.ownAt = null;
        x.dirty = true;
        apply(new Item(31, new Session("S2").signal(70), List.of(x.signal(30))), 70);
        apply(new Item(26, new Session("S3").signal(61), List.of(dropped)), 71);
        assertThat(line(1, x).ownAt).isNull();
    }

    @Test
    void 심포니_작업에_이어_적은_일은_그_작업이_끝나도_새_카드가_안_된다() {
        symphonyTask(true);
        Line x = new Line("X", SYMPHONY_BRANCH).edited("S1", 10).steps(3, 7, 15).committed(20, "fix: 로그인");
        send(20, new Session("S1"), x);
        symphonyTask(false);

        Session s2 = new Session("S2");
        send(30, s2, x);
        assertThat(store.cards()).as("구경만").isEmpty();

        // 새로 고치면 새 카드다. 앞서 한 커밋과 진행 수는 그 작업의 것이다
        send(40, s2, x.edited("S2", 40));
        assertThat(card(1).baseAt).isEqualTo(at(20));
        assertThat(line(1, x).stepsBaseAt).isEqualTo(at(15));

        // 그 카드까지 끝나면 카드에 적힌 것이 더 나중이다
        send(50, s2, x.steps(5, 7, 45));
        close(1, 100);
        send(110, s2, x);
        assertThat(store.cards()).hasSize(1).noneMatch(Card::open);
        send(120, s2, x.edited("S2", 120));
        assertThat(line(2, x).stepsBaseAt).isEqualTo(at(45));
    }

    /** 커밋을 알린 뒤에 계획의 체크만 바뀌면 새로 고친 것도 커밋한 것도 없이 온다. */
    @Test
    void 심포니_작업에_이어_적은_뒤_바뀐_체크_수도_새_카드로_안_온다() {
        symphonyTask(true);
        Session s1 = new Session("S1");
        Line x = new Line("X", SYMPHONY_BRANCH).edited("S1", 10);
        send(10, s1, x);
        send(20, s1, x.committed(20, "fix: 로그인"));
        send(25, s1, x.steps(3, 7, 22));
        assertThat(linked(x).stepsDone).isEqualTo(3);
        assertThat(linked(x).stepsTotal).isEqualTo(7);
        symphonyTask(false);

        send(40, new Session("S2"), x.edited("S2", 40));

        assertThat(line(1, x).stepsAt).isEqualTo(at(22));
        assertThat(line(1, x).stepsBaseAt).isEqualTo(at(22));
    }

    @Test
    void 끝난_심포니_작업에_이어_둔_줄의_진행_수는_더_안_고친다() {
        symphonyTask(true);
        Line x = new Line("X", SYMPHONY_BRANCH).edited("S1", 10).steps(3, 7, 15).committed(20, "fix: 로그인");
        send(20, new Session("S1"), x);
        symphonyTask(false);

        CardLine before = linked(x);
        Session s2 = new Session("S2");
        send(30, s2, x.steps(4, 7, 28));
        assertThat(linked(x)).usingRecursiveComparison().isEqualTo(before);

        send(40, s2, x.edited("S2", 40));
        assertThat(line(1, x).stepsBaseAt).isEqualTo(at(15));
    }

    @Test
    void 진행_기록을_지우면_심포니_작업에_이어_둔_줄에서도_비운다() {
        symphonyTask(true);
        Session s1 = new Session("S1");
        Line x = new Line("X", SYMPHONY_BRANCH).edited("S1", 10).steps(3, 7, 15);
        send(15, s1, x);

        send(20, s1, x.noSteps());

        assertThat(linked(x).stepsDone).isNull();
        assertThat(linked(x).stepsTotal).isNull();
        assertThat(linked(x).stepsAt).isNull();
    }

    /** 커밋을 버렸다 되살리면 이미 셈한 커밋이 다시 온다. */
    @Test
    void 심포니_작업에_이어_둔_줄은_버린_커밋도_셈한_것으로_기억한다() {
        symphonyTask(true);
        Session s1 = new Session("S1");
        Line x = new Line("X", SYMPHONY_BRANCH).edited("S1", 10).committed(20, "fix: 로그인");
        send(20, s1, x);
        x.ownAt = null;
        send(30, s1, x.steps(3, 7, 25));
        assertThat(linked(x).stepsAt).isEqualTo(at(25));
        symphonyTask(false);

        x.ownAt = at(20);
        send(40, new Session("S2"), x);

        assertThat(store.cards()).isEmpty();
    }

    @Test
    void 다른_레포의_같은_번호는_연결하지_않는다() {
        symphonyTask("https://git.example.org/group/alpha.git", true);
        send(10, new Session("S1"), new Line("X", SYMPHONY_BRANCH).edited("S1", 10));

        assertThat(card(1).key).isEqualTo("b:" + SYMPHONY_BRANCH);
        assertThat(card(1).continuedFrom).isNull();
        assertThat(attached("S1")).isEqualTo(card(1).taskId);
    }

    @Test
    void 끝난_작업_브랜치는_새_카드와_이어짐_번호() {
        symphonyTask(false);
        Session s1 = new Session("S1");
        Line x = new Line("X", SYMPHONY_BRANCH);
        send(10, s1, x.edited("S1", 10));
        send(20, s1, x.committed(20, "fix: 로그인"));

        assertThat(card(1).key).isEqualTo("b:" + SYMPHONY_BRANCH);
        assertThat(card(1).status).isEqualTo(IMPLEMENTING);
        assertThat(card(1).continuedFrom).isEqualTo(SYMPHONY);
        assertThat(store.history()).containsExactly(
                new History(card(1).taskId, null, IMPLEMENTING, "작업 #12에서 이어짐"));

        // 인터뷰로 이미 만든 카드가 그 브랜치로 옮겨 가도 번호가 남는다
        Session s2 = new Session("S2").interview(30);
        send(30, s2);
        send(40, s2, new Line("Y", "netismaker/task-12").edited("S2", 40));
        assertThat(card(2).continuedFrom).isEqualTo(SYMPHONY);
        assertThat(reasons(2)).last().isEqualTo("작업 #12에서 이어짐");
    }

    @Test
    void 심포니_작업에_붙은_세션이_보고해도_카드가_안_생긴다() {
        symphonyTask(true);
        Session s1 = new Session("S1");
        send(10, s1, new Line("X", SYMPHONY_BRANCH).edited("S1", 10));
        send(20, s1.plan(20, "로그인 개선"));
        send(30, s1.approve(30));
        send(40, s1.report(40, "로그인 오류 수정", "문구를 고침"));
        assertThat(store.cards()).isEmpty();
        assertThat(attached("S1")).isEqualTo(SYMPHONY);

        // 새 일은 그 작업의 것이 아니다
        send(50, s1.interview(50));
        assertThat(store.cards()).hasSize(1);
        assertThat(attached("S1")).isEqualTo(card(1).taskId);
    }

    @Test
    void 끝난_심포니_작업에_붙어_있던_세션이_보고하면_카드가_생긴다() {
        symphonyTask(true);
        Session s1 = new Session("S1");
        send(10, s1, new Line("X", SYMPHONY_BRANCH).edited("S1", 10));
        symphonyTask(false);

        send(20, s1.report(20, "로그인 오류 수정", null));

        assertThat(attached("S1")).isEqualTo(card(1).taskId);
    }

    @Test
    void 심포니_작업에_붙은_세션은_남의_계획_카드를_안_가져간다() {
        symphonyTask(true);
        Session s1 = new Session("S1");
        send(10, s1, new Line("X", SYMPHONY_BRANCH).edited("S1", 10));
        send(20, new Session("S2").plan(20, "검색 개선"));

        send(30, s1.exec(30));

        assertThat(card(1).key).isEqualTo("s:1:S2");
        assertThat(attached("S1")).isEqualTo(SYMPHONY);
        assertThat(attached("S2")).isEqualTo(card(1).taskId);
    }

    // ---- 단계 ----

    @Test
    void 디자인_도구를_부르면_디자인중이고_수정하면_구현중() {
        Session s1 = new Session("S1").interview(10);
        send(10, s1);
        assertThat(card(1).status).isEqualTo(INTERVIEWING);

        send(20, s1.design(20));
        assertThat(card(1).status).isEqualTo(DESIGNING);
        assertThat(card(1).designed).isTrue();

        send(30, s1, new Line("X", "main").edited("S1", 30));
        assertThat(card(1).status).isEqualTo(IMPLEMENTING);
        assertThat(store.history()).extracting(History::to).containsExactly(INTERVIEWING, DESIGNING, IMPLEMENTING);
    }

    @Test
    void 단계는_뒤로_가지_않는다() {
        Session s1 = new Session("S1");
        Line x = new Line("X", "fix/a").edited("S1", 10);
        send(10, s1, x);

        send(20, s1.design(20));
        assertThat(card(1).status).isEqualTo(IMPLEMENTING);
        assertThat(card(1).designed).isTrue();

        change(1, card -> card.status = PR_CREATED);
        send(30, s1.design(30), x.edited("S1", 30));
        assertThat(card(1).status).isEqualTo(PR_CREATED);
    }

    @Test
    void 고쳤다가_되돌린_것은_한_일이_아니고_다시_고치면_같은_카드() {
        Session s1 = new Session("S1").interview(10);
        Line x = new Line("X", "main").edited("S1", 20);
        x.dirty = false;
        send(20, s1, x);
        assertThat(card(1).key).isEqualTo("c:1:X");
        assertThat(card(1).status).isEqualTo(INTERVIEWING);

        send(30, s1, x.edited("S1", 30));
        assertThat(store.cards()).hasSize(1);
        assertThat(card(1).status).isEqualTo(IMPLEMENTING);

        // 인터뷰 없이 고쳤으면 되돌린 뒤에 처음 알려 와도 구현중이다
        Line y = new Line("Y", "main").edited("S2", 40);
        y.dirty = false;
        send(40, new Session("S2"), y);
        assertThat(card(2).empty()).isTrue();
        assertThat(card(2).status).isEqualTo(IMPLEMENTING);
    }

    @Test
    void 내_커밋은_카드와_줄의_기준보다_늦은_것만_센다() {
        send(20, new Session("S1"), new Line("X", "main").edited("S1", 10).committed(20, "fix: 로그인"));
        LineKey x = new LineKey(PC, "X", "main");
        Card card = card(1);
        assertThat(card.ownLine(x)).isPresent();
        assertThat(card.empty()).isFalse();

        card.baseAt = at(20);
        assertThat(card.ownLine(x)).as("앞 카드에 셈한 커밋").isEmpty();

        card.baseAt = null;
        card.lines.get(x).baseAt = at(20);
        assertThat(card.ownLine(x)).as("사람이 바로잡을 때 이미 들어가 있던 커밋").isEmpty();
        assertThat(card.empty()).isTrue();
        card.handAdjusted = true;
        assertThat(card.empty()).as("사람이 손댄 카드").isFalse();
    }

    @Test
    void 사람이_고정한_단계는_새_커밋이_와야_풀린다() {
        Session s1 = new Session("S1");
        Line x = new Line("X", "main").edited("S1", 10);
        send(10, s1, x);
        pin(1, INTERVIEWING);

        send(20, s1.design(20), x.edited("S1", 20));
        assertThat(card(1).status).isEqualTo(INTERVIEWING);

        // git은 커밋 시각을 초까지만 적어서 방금 한 수정보다 이르게 보일 수 있다
        x.committed(20, "fix: 로그인").ownAt = at(20).minusSeconds(1);
        send(21, s1, x);
        assertThat(card(1).stagePinned).isFalse();
        assertThat(card(1).status).isEqualTo(IMPLEMENTING);

        // 그 뒤에 또 바로잡으면 이미 온 커밋으로는 안 풀린다
        pin(1, DESIGNING);
        send(30, s1, x.edited("S1", 30));
        assertThat(card(1).stagePinned).isTrue();
        assertThat(card(1).status).isEqualTo(DESIGNING);
    }

    /** PC가 끊겨 있던 동안 고치고 커밋하면 그 줄이 처음 올 때 커밋도 함께 온다. */
    @Test
    void 사람이_고정한_카드에_처음_온_줄의_커밋도_고정을_푼다() {
        Session s1 = new Session("S1").interview(10);
        send(10, s1);
        pin(1, DESIGNING);

        send(30, s1, new Line("X", "main").edited("S1", 20).committed(30, "fix: 로그인"));

        assertThat(card(1).stagePinned).isFalse();
        assertThat(card(1).status).isEqualTo(IMPLEMENTING);
    }

    @Test
    void 사람이_고정한_단계는_앞_카드의_커밋으로는_안_풀린다() {
        Line x = new Line("X", "main").edited("S1", 10).committed(20, "fix: 로그인");
        send(20, new Session("S1"), x);
        close(1, 90);
        Session s2 = new Session("S2").interview(100);
        send(100, s2);
        pin(2, DESIGNING);

        send(110, s2, x.edited("S2", 110));

        assertThat(card(2).key).isEqualTo("c:1:X");
        assertThat(card(2).stagePinned).isTrue();
        assertThat(card(2).status).isEqualTo(DESIGNING);
    }

    @Test
    void 바로잡을_때_이미_들어가_있던_커밋은_버렸다_되살려도_고정을_안_푼다() {
        Session s1 = new Session("S1");
        Line x = new Line("X", "main").edited("S1", 10).committed(20, "fix: 로그인");
        send(20, s1, x);
        pin(1, INTERVIEWING);
        change(1, card -> card.lines.get(x.key()).baseAt = at(20));

        x.ownAt = null;
        send(30, s1, x);
        x.ownAt = at(20);
        send(40, s1, x);

        assertThat(line(1, x).ownAt).isEqualTo(at(20));
        assertThat(card(1).stagePinned).isTrue();
        assertThat(card(1).status).isEqualTo(INTERVIEWING);
    }

    // ---- 제목과 설명 ----

    @Test
    void 사람이_고친_제목은_도구와_커밋이_못_바꾼다() {
        Session s1 = new Session("S1").interview(10);
        send(10, s1);
        change(1, card -> {
            card.title = "사람이 쓴 제목";
            card.titleSource = TitleSource.HUMAN;
        });

        send(20, s1.report(20, "로그인 오류 수정", "문구를 고침"),
                new Line("X", "main").edited("S1", 19).committed(20, "fix: 로그인"));

        assertTitle(card(1), "사람이 쓴 제목", TitleSource.HUMAN);
        assertThat(card(1).description).isEqualTo("문구를 고침");
    }

    @Test
    void 도구_제목은_문서_제목보다_앞선다() {
        Session s1 = new Session("S1");
        send(10, s1.plan(10, "첫 문서"));
        assertTitle(card(1), "첫 문서", TitleSource.DOC);
        send(20, s1.plan(20, "고친 문서"));
        assertTitle(card(1), "고친 문서", TitleSource.DOC);

        send(30, s1.report(30, "로그인 오류 수정", null));
        send(40, s1.plan(40, "또 고친 문서"));
        assertTitle(card(1), "로그인 오류 수정", TitleSource.TOOL);
    }

    @Test
    void 새_일을_알리며_준_제목과_요약을_적는다() {
        send(10, new Session("S1").newJob(10, "검색 개선", "속도를 고침"));
        assertTitle(card(1), "검색 개선", TitleSource.TOOL);
        assertThat(card(1).description).isEqualTo("속도를 고침");
    }

    @Test
    void 제목이_없으면_별칭_직접_작업() {
        Session s1 = new Session("S1");
        Line x = new Line("X", "main").edited("S1", 10);
        send(10, s1, x);
        assertTitle(card(1), "알파 직접 작업", TitleSource.FALLBACK);

        send(20, s1, x.committed(20, "fix: 로그인"));
        assertTitle(card(1), "fix: 로그인", TitleSource.COMMIT);
        send(30, s1, x.committed(30, "fix: 오타"));
        assertTitle(card(1), "fix: 로그인", TitleSource.COMMIT);
    }

    /** PC는 세션 값을 쌓아 두고 신호마다 통째로 보낸다. */
    @Test
    void 제목은_함께_온_신호가_새것일_때만_적는다() {
        Session s1 = new Session("S1").plan(10, "로그인 개선").report(11, "로그인 오류 수정", "문구를 고침");
        Line x = new Line("X", "main").edited("S1", 12).committed(13, "fix: 로그인");
        send(13, s1, x);
        close(1, 100);

        // 앞일의 제목이 다음 일로 넘어가지 않는다
        send(200, s1.interview(200), x);
        assertTitle(card(2), "알파 직접 작업", TitleSource.FALLBACK);
        assertThat(card(2).description).isEqualTo("직접 작업 기록입니다.");

        // 앞일의 커밋 제목도 마찬가지다
        send(210, s1, x.edited("S1", 210));
        assertTitle(card(2), "알파 직접 작업", TitleSource.FALLBACK);

        // 한 카드에 붙은 두 세션의 활동 신호가 서로의 제목을 되돌리지 않는다
        send(220, s1.report(220, "검색 개선", null));
        Session s2 = new Session("S2");
        send(230, s2, x.edited("S2", 230));
        send(231, s2.report(231, "검색 속도 개선", null));
        send(240, s1);
        assertTitle(card(2), "검색 속도 개선", TitleSource.TOOL);
    }

    @Test
    void 요약이_없으면_기본_설명() {
        Session s1 = new Session("S1").interview(10);
        send(10, s1);
        send(11, new Session("S2").plan(11, null));
        send(12, new Session("S3"), new Line("X", "main").edited("S3", 12));
        assertThat(store.cards()).hasSize(3).extracting(c -> c.description).containsOnly("직접 작업 기록입니다.");

        send(20, s1.report(20, null, "문구를 고침"));
        assertThat(card(1).description).isEqualTo("문구를 고침");
        send(30, s1.report(30, "로그인 오류 수정", null));
        assertThat(card(1).description).isEqualTo("문구를 고침");
    }

    // ---- 카드를 만들 때와 안 만들 때 ----

    @Test
    void 계획_작성만으로도_카드가_생기고_이미_붙어_있으면_안_생긴다() {
        Session s1 = new Session("S1");
        send(10, s1.plan(10, null));
        assertThat(store.cards()).singleElement().satisfies(card -> {
            assertThat(card.key).isEqualTo("s:1:S1");
            assertThat(card.status).isEqualTo(INTERVIEWING);
            assertThat(card.planWrittenAt).isEqualTo(at(10));
            assertThat(card.signalAt).isNull();
        });

        send(20, s1.approve(20));
        send(30, s1.report(30, null, null));
        send(40, s1.plan(40, null));
        assertThat(store.cards()).hasSize(1);
        assertThat(card(1).planWrittenAt).isEqualTo(at(40));

        send(50, new Session("S2").approve(50));
        send(60, new Session("S3").report(60, null, null));
        assertThat(store.cards()).extracting(c -> c.key).containsExactly("s:1:S1", "s:1:S2", "s:1:S3");
    }

    /** 레포가 카탈로그에 오르기 전에 보낸 신호들은 나중에 한꺼번에 새 신호가 된다. */
    @Test
    void 인터뷰와_새_일이_한꺼번에_오면_늦은_쪽부터_센다() {
        send(20, new Session("S1").interview(10).newJob(15, null, null));
        assertThat(card(1).signalAt).isEqualTo(at(15));
        assertThat(reasons(1)).containsExactly("새 일 시작");

        send(40, new Session("S2").newJob(30, null, null).interview(35));
        assertThat(card(2).signalAt).isEqualTo(at(35));
        assertThat(reasons(2)).containsExactly("인터뷰 시작");
    }

    @Test
    void 아직_아무것도_안_했으면_새_일을_또_알려도_한_카드() {
        Session s1 = new Session("S1").interview(10);
        send(10, s1);
        send(20, s1.newJob(20, null, null));
        send(30, s1.interview(30));
        assertThat(store.cards()).hasSize(1);
    }

    @Test
    void 사람이_끝낸_카드에는_더_적지_않고_다음_일은_새_카드다() {
        Session s1 = new Session("S1").interview(10);
        send(10, s1);
        close(1, 20);

        send(30, s1.design(30));
        assertThat(card(1).designed).isFalse();
        assertThat(card(1).released()).as("열쇠가 비었어도 끝났으면 놓은 카드가 아니다").isFalse();

        send(40, s1.interview(40));
        assertThat(card(1).status).isEqualTo(CLOSED);
        assertThat(attached("S1")).isEqualTo(card(2).taskId);
    }

    @Test
    void 새_카드의_이력에는_생긴_까닭이_적힌다() {
        send(10, new Session("S1").interview(10));
        send(11, new Session("S2").newJob(11, null, null));
        send(12, new Session("S3").plan(12, null));
        send(13, new Session("S4").approve(13));
        send(14, new Session("S5").report(14, null, null));
        send(15, new Session("S6"), new Line("X", "main").edited("S6", 15));

        assertThat(store.history()).extracting(History::reason)
                .containsExactly("인터뷰 시작", "새 일 시작", "계획 작성", "계획 승인", "작업 보고", "코드 수정");
    }

    /** PC가 끊겨 있던 동안의 신호는 카드가 끝난 뒤에 온다. */
    @Test
    void 끝나기_전에_고친_것이_늦게_오면_그_카드를_다시_연다() {
        Session s1 = new Session("S1");
        Line x = new Line("X", "main").edited("S1", 10).committed(20, "fix: 로그인");
        send(20, s1, x);
        close(1, 100);

        send(110, s1, x.edited("S1", 90));

        assertThat(store.cards()).hasSize(1);
        assertThat(card(1).status).isEqualTo(IMPLEMENTING);
        assertThat(card(1).closedAt).isNull();
        assertThat(card(1).key).isEqualTo("c:1:X");
        assertThat(reasons(1)).last().isEqualTo("끝나기 전의 일이 늦게 도착해 다시 엶");
    }

    @Test
    void 자리를_옮긴_카드에는_옮기기_전에_고친_것이_늦게_와도_새_카드가_안_생긴다() {
        Session s1 = new Session("S1").interview(10);
        Line x = new Line("X", "main").edited("S1", 20);
        x.dirty = false;
        send(20, s1, x);
        Line y = new Line("Y", "main").edited("S2", 30).committed(40, "fix: 로그인");
        send(40, new Session("S2"), y);
        send(50, s1, y.edited("S1", 50));
        assertThat(card(1).key).isEqualTo("c:1:Y");
        assertThat(card(1).baseAt).isEqualTo(at(40));
        State moved = store.state();

        send(60, s1, x.edited("S1", 30));
        assertThat(store.cards()).hasSize(2);
        assertThat(card(1).lines.get(new LineKey(PC, "X", "main")).editedAt).isEqualTo(at(30));

        // 끝난 카드면 그 기준을 보지 않는다. 끝나기 전의 일이라 다시 연다
        store.restore(moved);
        close(1, 100);
        send(110, s1, x);
        assertThat(card(1).open()).isTrue();
        assertThat(card(1).key).isEqualTo("c:1:X");
    }

    /** 인터뷰를 먼저 시작했으면, 번호가 작은 카드가 그 줄을 마지막으로 적은 카드일 수 있다. */
    @Test
    void 먼저_만든_카드가_나중_카드의_자리에서_일하고_끝나면_구경만으로_새_카드가_안_생긴다() {
        Session s1 = new Session("S1").interview(10);
        send(10, s1);
        Line x = new Line("X", "main").edited("S2", 12).committed(20, "fix: 로그인");
        send(20, new Session("S2"), x);
        close(2, 90);
        send(110, s1, x.edited("S1", 100).committed(110, "feat: 검색"));
        assertThat(card(1).key).isEqualTo("c:1:X");
        close(1, 180);

        send(310, new Session("S3"), x);

        assertThat(store.cards()).hasSize(2).noneMatch(Card::open);
    }

    @Test
    void 먼저_만든_카드에_자리를_넘기고_끝난_카드는_구경만으로_다시_안_열린다() {
        Session s1 = new Session("S1").interview(10);
        send(10, s1);
        Line x = new Line("X", "main").edited("S2", 12).committed(20, "fix: 로그인");
        send(20, new Session("S2"), x);
        send(75, s1, x.edited("S1", 70).committed(75, "feat: 검색"));
        assertThat(card(2).released()).isTrue();
        close(2, 80);
        close(1, 140);

        send(310, new Session("S3"), x);

        assertThat(store.cards()).hasSize(2).noneMatch(Card::open);
    }

    @Test
    void 자리를_옮긴_카드에는_그_자리에서_일한_다음_카드의_커밋이_안_적힌다() {
        Session s1 = new Session("S1").interview(10);
        Line x = new Line("X", "main").edited("S1", 20);
        x.dirty = false;
        send(20, s1, x);
        send(30, s1, new Line("Y", "main").edited("S1", 30));
        send(50, new Session("S2"), x.edited("S2", 40).committed(50, "fix: 로그인"));
        assertThat(store.cards()).extracting(c -> c.key).containsExactly("c:1:Y", "c:1:X");
        close(2, 120);

        send(130, new Session("S3"), x);

        assertThat(line(1, x).ownAt).isNull();
        assertThat(line(1, x).editedAt).isEqualTo(at(20));
    }

    /** 진행 기록을 지웠다가 되살리면 예전 시각 그대로 다시 온다. */
    @Test
    void 떠났던_줄로_돌아온_빈_카드의_진행_수_기준은_뒤로_안_간다() {
        Line x = new Line("X", "main").edited("S1", 10).committed(20, "fix: 로그인").steps(3, 7, 30);
        send(30, new Session("S1"), x);
        // S2는 앞일의 자리에서도 다른 브랜치에서도 고쳤다가 되돌리기만 했다
        Session s2 = new Session("S2").interview(40);
        x.edited("S2", 50);
        x.dirty = false;
        send(50, s2, x);
        assertThat(line(2, x).stepsBaseAt).isEqualTo(at(30));
        Line away = new Line("X", "fix/a").edited("S2", 60);
        away.dirty = false;
        send(60, s2, x.noSteps(), away);
        assertThat(card(2).key).isEqualTo("b:fix/a");
        State left = store.state();

        send(70, s2, x.edited("S2", 70));
        send(80, s2, x.steps(3, 7, 30));
        assertThat(card(2).key).isEqualTo("c:1:X");
        assertThat(line(2, x).stepsAt).isEqualTo(at(30));
        assertThat(line(2, x).stepsBaseAt).isEqualTo(at(30));

        // 떠난 사이에 다른 카드가 거기서 일했으면 그때까지가 앞일이다
        store.restore(left);
        send(110, new Session("S3"), x.edited("S3", 90).steps(5, 7, 100).committed(110, "feat: 검색"));
        send(120, s2, x.edited("S2", 120));
        assertThat(card(2).key).isEqualTo("c:1:X");
        assertThat(line(2, x).stepsBaseAt).isEqualTo(at(100));
    }

    @Test
    void 열쇠를_놓았거나_끝난_카드의_줄은_더_안_고친다() {
        Session s1 = new Session("S1");
        Line x = new Line("X", "fix/a").edited("S1", 10).committed(20, "fix: 로그인");
        send(20, s1, x);
        // 다음 일이 같은 브랜치를 다른 폴더에서 이어 한다
        send(40, new Session("S2").interview(30), new Line("Y", "fix/a").edited("S2", 40));
        assertThat(card(1).released()).isTrue();

        // 커밋을 버렸다. 적으면 셈한 커밋을 잊어, 되살렸을 때 새로 한 일로 보인다
        x.ownAt = null;
        send(50, s1, x);
        assertThat(line(1, x).ownAt).isEqualTo(at(20));

        close(1, 100);
        send(110, s1, x);
        assertThat(line(1, x).ownAt).isEqualTo(at(20));
    }

    @Test
    void 하루_30장을_넘으면_CARD_LIMIT이고_그_건은_아무것도_안_바꾼다() {
        for (int i = 1; i <= 30; i++) {
            assertThat(send(i, new Session("S" + i).interview(i)).code()).isEqualTo(Code.OK);
        }
        State full = store.state();

        // 첫 줄은 S1의 카드로 가고, 둘째 줄이 새 카드를 만들다 막힌다
        Item item = item(100, new Session("S1").interview(1),
                new Line("X", "main").edited("S1", 98), new Line("Y", "main").edited("S1", 99));
        assertThat(apply(item, 100).code()).isEqualTo(Code.CARD_LIMIT);
        assertThat(store.state()).usingRecursiveComparison().isEqualTo(full);

        assertThat(apply("user2", 2, item, 100).code()).as("다른 사용자").isEqualTo(Code.OK);

        // 날짜가 바뀌어도 24시간이 안 지났으면 그대로고, 첫 카드가 그보다 오래되면 같은 건을 받는다
        assertThat(apply(item, 24 * 60).code()).isEqualTo(Code.CARD_LIMIT);
        assertThat(apply(item, 24 * 60 + 2).code()).isEqualTo(Code.OK);
        assertThat(card(1).key).isEqualTo("c:1:X");
        assertThat(store.cards()).last().satisfies(card -> assertThat(card.key).isEqualTo("c:1:Y"));
    }

    @Test
    void 다른_사용자의_같은_브랜치에는_붙지_않는다() {
        apply(USER, 1, item(10, new Session("S1"), new Line("X", "fix/a").edited("S1", 10)), 10);
        apply("user2", 2, item(20, new Session("S2"), new Line("X", "fix/a").edited("S2", 20)), 20);
        assertThat(store.cards()).extracting(c -> c.userId).containsExactly(USER, "user2");

        // 같은 사용자의 다른 PC면 한 카드다
        apply(USER, 3, item(30, new Session("S3"), new Line("X", "fix/a").edited("S3", 30)), 30);
        assertThat(store.cards()).hasSize(2);
        assertThat(card(1).lines).hasSize(2);
    }

    @Test
    void 인터뷰와_기본_브랜치의_열쇠는_PC마다_다르다() {
        apply(USER, 3, item(10, new Session("S1").interview(10)), 10);
        apply(USER, 3, item(20, new Session("S2"), new Line("X", "main").edited("S2", 20)), 20);
        assertThat(store.cards()).extracting(c -> c.key).containsExactly("s:3:S1", "c:3:X");
    }

    // ---- 이미 있는 카드로 들어온 줄 ----

    /** 두 PC나 두 폴더가 한 브랜치를 쓰면, 앞 카드에 적혀 있던 줄이 다음 카드로 들어온다. */
    @Test
    void 다른_카드에서_온_줄의_커밋과_진행_수는_이_카드의_것이_아니다() {
        Line x = nextCardElsewhere();
        Session s1 = new Session("S1");

        send(120, s1, x.edited("S1", 120));
        assertTitle(card(2), "알파 직접 작업", TitleSource.FALLBACK);
        assertThat(line(2, x).baseAt).isEqualTo(at(20));
        assertThat(line(2, x).stepsBaseAt).isEqualTo(at(15));

        send(130, s1, x.committed(130, "feat: 검색"));
        assertTitle(card(2), "feat: 검색", TitleSource.COMMIT);
    }

    @Test
    void 사람이_고정한_단계는_다른_카드에서_온_커밋으로도_안_풀린다() {
        Line x = nextCardElsewhere();
        pin(2, DESIGNING);

        send(120, new Session("S1"), x.edited("S1", 120));

        assertThat(card(2).stagePinned).isTrue();
        assertThat(card(2).status).isEqualTo(DESIGNING);
    }

    @Test
    void 고쳤다가_되돌리기만_한_카드는_다른_카드에서_온_커밋이_있어도_비어_있다() {
        Line x = nextCardElsewhere();
        Session s1 = new Session("S1");
        send(120, s1, x.edited("S1", 120));

        Line y = new Line("Y", "fix/a").edited("S2", 100);
        x.dirty = false;
        y.dirty = false;
        send(125, s1, x, y);

        assertThat(card(2).ownLine(x.key())).isEmpty();
        assertThat(card(2).empty()).isTrue();
    }

    /** 그 카드에 옛 줄이 남아 있어도, 그 뒤에 다른 카드에 적힌 일은 그 카드의 것이다. */
    @Test
    void 다른_카드에_갔다_돌아온_줄에서_그동안의_일은_안_센다() {
        Line x = firstCardBackInSeat();

        send(210, new Session("S3"), x.edited("S3", 210));

        assertThat(line(1, x).baseAt).isEqualTo(at(110));
        assertThat(line(1, x).stepsBaseAt).isEqualTo(at(105));
        assertThat(card(1).ownLine(x.key())).isEmpty();
    }

    @Test
    void 다른_카드에_갔다_돌아온_줄의_기준은_뒤로_안_간다() {
        Line x = firstCardBackInSeat();
        // 이 카드에서 세기 시작한 때가 그동안의 일보다 늦다
        change(1, card -> {
            card.lines.get(x.key()).baseAt = at(150);
            card.lines.get(x.key()).stepsBaseAt = at(150);
        });

        send(210, new Session("S3"), x.edited("S3", 210));

        assertThat(line(1, x).baseAt).isEqualTo(at(150));
        assertThat(line(1, x).stepsBaseAt).isEqualTo(at(150));
    }

    @Test
    void 앞_카드가_끝나지_않았어도_거기서_한_커밋은_이_카드의_것이_아니다() {
        Session s1 = new Session("S1");
        Line x = new Line("X", "fix/a").edited("S1", 10).committed(35, "fix: 로그인");
        Line y = new Line("Y", "fix/a").edited("S2", 20).committed(40, "fix: 오타");
        send(40, s1, x, y);
        send(110, s1.newJob(100, null, null), x.edited("S1", 110));
        assertThat(card(1).released()).isTrue();
        assertThat(card(2).key).isEqualTo("b:fix/a");

        send(120, new Session("S2"), y.edited("S2", 120));

        assertThat(line(2, y).baseAt).isEqualTo(at(40));
        assertThat(card(2).ownLine(y.key())).isEmpty();
    }

    @Test
    void 끝난_심포니_작업에_이어_두었던_줄의_일도_이_카드의_것이_아니다() {
        symphonyTask(true);
        Session s1 = new Session("S1");
        Line x = new Line("X", SYMPHONY_BRANCH).edited("S1", 10).steps(3, 7, 15).committed(20, "fix: 로그인");
        send(20, s1, x);
        symphonyTask(false);
        send(100, new Session("S2"), new Line("Y", SYMPHONY_BRANCH).edited("S2", 100));

        send(120, s1, x.edited("S1", 120));

        assertThat(line(1, x).baseAt).isEqualTo(at(20));
        assertThat(line(1, x).stepsBaseAt).isEqualTo(at(15));
    }

    @Test
    void 섞인_자리에_합치며_적는_줄도_앞일의_커밋과_진행_수는_안_센다() {
        Line x = nextCardElsewhere();
        Session s1 = new Session("S1").interview(105);
        send(105, s1);

        send(120, s1, x.edited("S1", 120));

        assertMerged(card(3), card(2).taskId);
        assertThat(line(2, x).baseAt).isEqualTo(at(20));
        assertThat(line(2, x).stepsBaseAt).isEqualTo(at(15));
    }

    @Test
    void 반영됨_표시는_새_커밋이_오면_지워진다() {
        Session s1 = new Session("S1");
        Line x = new Line("X", "fix/a").edited("S1", 10).committed(20, "fix: 로그인");
        send(20, s1, x);
        change(1, card -> {
            card.lines.get(x.key()).landedAt = at(30);
            card.lines.get(x.key()).landedBranch = "main";
        });

        send(40, s1, x.edited("S1", 40));
        assertThat(line(1, x).landedAt).as("같은 커밋").isEqualTo(at(30));
        assertThat(line(1, x).landedBranch).as("같은 커밋").isEqualTo("main");

        send(50, s1, x.committed(50, "fix: 오타"));
        assertThat(line(1, x).landedAt).as("새 커밋").isNull();
        assertThat(line(1, x).landedBranch).as("새 커밋").isNull();
    }

    @Test
    void 이_카드에_마지막으로_적은_줄이면_여기서_한_일을_계속_센다() {
        Session s1 = new Session("S1");
        Line x = new Line("X", "fix/a").edited("S1", 10).steps(3, 7, 15).committed(20, "fix: 로그인");
        send(20, s1, x);

        send(30, s1, x.edited("S1", 30));
        assertCountsAll(card(1), x);

        // 새로 시작한 일이 이 자리에 섞여 합쳐질 때도 같다
        send(40, s1.interview(40));
        send(50, s1, x.edited("S1", 50));
        assertMerged(card(2), card(1).taskId);
        assertCountsAll(card(1), x);
    }

    private static void assertCountsAll(Card card, Line line) {
        assertThat(card.lines.get(line.key()).baseAt).isNull();
        assertThat(card.lines.get(line.key()).stepsBaseAt).isNull();
        assertThat(card.ownLine(line.key())).isPresent();
    }

    /**
     * S1이 X에서 한 일(진행 수 15분, 커밋 20분)이 끝난 뒤, S2가 같은 브랜치를 Y에서 고쳐 둘째 카드가 생겼다.
     *
     * @return 앞일의 줄 X
     */
    private Line nextCardElsewhere() {
        Line x = new Line("X", "fix/a").edited("S1", 10).steps(3, 7, 15).committed(20, "fix: 로그인");
        send(20, new Session("S1"), x);
        close(1, 30);
        send(100, new Session("S2"), new Line("Y", "fix/a").edited("S2", 100));
        return x;
    }

    /**
     * S1과 S2가 고쳤다가 되돌린 첫 카드의 자리에서 S3이 X를 이어 해(진행 수 105분, 커밋 110분) 둘째 카드가 생겼고,
     * S2가 Y를 다시 고쳐 첫 카드가 그 자리로 돌아왔다.
     *
     * @return 두 카드에 모두 적힌 줄 X
     */
    private Line firstCardBackInSeat() {
        Session s2 = new Session("S2");
        Line x = new Line("X", "fix/a").edited("S1", 10);
        Line y = new Line("Y", "fix/a").edited("S2", 20);
        send(20, s2, x, y);
        x.dirty = false;
        y.dirty = false;
        send(30, s2, x, y);
        send(110, new Session("S3"), x.edited("S3", 100).steps(3, 7, 105).committed(110, "fix: 로그인"));
        send(200, s2, y.edited("S2", 200));
        assertThat(store.cards()).extracting(c -> c.key).containsExactly("b:fix/a", null);
        return x;
    }

    // ---- 레포 ----

    @Test
    void 모르는_레포는_알려_주고_나머지_줄은_처리한다() {
        Outcome outcome = send(10, new Session("S1"),
                new Line("Z", "main").in("other1").edited("S1", 8),
                new Line("X", "main").edited("S1", 9),
                new Line("W", "main").in("other2").edited("S1", 10));

        assertThat(outcome).isEqualTo(new Outcome(Code.OK, Set.of("other1", "other2")));
        assertThat(store.cards()).extracting(c -> c.key).containsExactly("c:1:X");
    }

    @Test
    void 모르는_레포의_세션_신호는_나중에_다시_처리된다() {
        CardRepo alpha = catalog.remove(ALPHA);
        Session s1 = new Session("S1").interview(10);
        assertThat(send(10, s1)).isEqualTo(new Outcome(Code.OK, Set.of(ALPHA)));
        assertThat(store.cards()).isEmpty();
        assertOnlyActivity("S1", 10);

        catalog.put(ALPHA, alpha);
        assertThat(send(20, s1)).isEqualTo(new Outcome(Code.OK, Set.of()));
        assertThat(card(1).signalAt).isEqualTo(at(10));
    }

    @Test
    void 레포가_없는_세션_신호는_활동만_적는다() {
        assertThat(send(10, new Session("S1").in(null).interview(10))).isEqualTo(new Outcome(Code.OK, Set.of()));
        assertThat(store.cards()).isEmpty();
        assertOnlyActivity("S1", 10);
    }

    private void assertOnlyActivity(String sessionId, int t) {
        SessionState session = session(sessionId);
        assertThat(session.activity).isEqualTo(WorkActivity.WORKING);
        assertThat(session.activityAt).isEqualTo(at(t));
        assertThat(session.handled).isEmpty();
        assertThat(session.taskId).isNull();
    }

    @Test
    void 기본_브랜치는_레포마다_다르다() {
        catalog.put("gamma",
                new CardRepo(3, "감마", "group/gamma", "https://git.example.com/group/gamma.git", "develop"));
        send(10, new Session("S1"),
                new Line("X", "develop").in("gamma").edited("S1", 8),
                new Line("Y", "main").in("gamma").edited("S1", 9));

        assertThat(store.cards()).extracting(c -> c.key).containsExactly("c:1:X", "b:main");
    }

    @Test
    void 다른_레포를_고친_세션이_처음_레포에서_새_인터뷰를_해도_열쇠가_겹치지_않는다() {
        Session s1 = new Session("S1").interview(10);
        send(10, s1);
        send(20, s1, new Line("Y", "main").in(BETA).edited("S1", 20));
        assertThat(attached("S1")).isEqualTo(card(2).taskId);

        send(30, s1.interview(30));

        assertThat(store.cards()).extracting(c -> c.key).containsExactly(null, "c:1:Y", "s:1:S1");
        assertThat(card(1).released()).isTrue();
        assertThat(reasons(1)).last().isEqualTo("다음 일로 넘어감");
        assertThat(attached("S1")).isEqualTo(card(3).taskId);
    }

    // ---- 사람이 지운 뒤 ----

    @Test
    void 지우기_전에_시작한_새_일은_그_레포에서만_무시한다() {
        Session s1 = new Session("S1").interview(10);
        send(10, s1);
        removeByUser(1, 30);

        send(40, s1.interview(20));
        assertThat(store.cards()).hasSize(1);

        send(41, s1.in(BETA).newJob(25, null, null));
        assertThat(store.cards()).hasSize(2);
    }

    @Test
    void 지운_기억은_같은_레포의_새_카드만_막는다() {
        Session s1 = new Session("S1").interview(10);
        send(10, s1);
        removeByUser(1, 20);

        send(30, s1, new Line("Y", "main").in(BETA).edited("S1", 30));
        assertThat(attached("S1")).as("다른 레포").isEqualTo(card(2).taskId);

        Line x = new Line("X", "main");
        send(40, new Session("S2"), x.edited("S2", 40));
        send(50, s1, x.edited("S1", 50));
        assertThat(attached("S1")).as("다른 세션이 일하는 자리").isEqualTo(card(3).taskId);
    }

    @Test
    void 지운_기억은_처음_푼_때부터_풀려_있다() {
        Session s1 = new Session("S1").interview(10);
        send(10, s1);
        removeByUser(1, 20);
        send(30, s1.interview(30));
        send(40, s1, new Line("X", "main").edited("S1", 40));
        send(60, s1.interview(60));

        // 두 번째 인터뷰보다 먼저 고친 것이 늦게 왔다
        send(70, s1, new Line("Y", "main").edited("S1", 50));

        assertThat(store.cards()).extracting(c -> c.key).containsExactly(null, "c:1:X", "s:1:S1", "c:1:Y");
    }

    @Test
    void 사람이_지운_카드는_늦게_온_일로_되살아나지_않는다() {
        Line x = new Line("X", "main").edited("S1", 10).committed(20, "fix: 로그인");
        send(20, new Session("S1"), x);
        close(1, 100);
        removeByUser(1, 105);

        send(110, new Session("S2"), x.edited("S2", 90));

        assertThat(card(1).key).isNull();
        assertThat(attached("S2")).isEqualTo(card(2).taskId);
    }

    @Test
    void 다른_레포의_지운_기억은_약한_시작을_안_막는다() {
        Session s1 = new Session("S1").in(BETA).interview(10);
        send(10, s1);
        removeByUser(1, 20);

        send(30, s1.plan(30, null));
        assertThat(store.cards()).as("지운 카드의 레포").hasSize(1);

        send(40, s1.in(ALPHA).plan(40, null));
        assertThat(store.cards()).hasSize(2);
        assertThat(card(2).repo.alias()).isEqualTo("알파");
    }

    @Test
    void 지운_뒤_다른_레포에서_시작한_새_일도_기억을_푼다() {
        Session s1 = new Session("S1").interview(10);
        Line x = new Line("X", "main");
        send(10, s1);
        removeByUser(1, 20);
        send(25, s1, x.edited("S1", 25));
        assertThat(store.cards()).as("지운 일을 이어 고친 것").hasSize(1);

        send(30, s1.in(BETA).interview(30));
        send(40, s1, x.edited("S1", 40));

        assertThat(store.cards()).extracting(c -> c.repo.alias()).containsExactly("알파", "베타", "알파");
        assertThat(attached("S1")).isEqualTo(card(3).taskId);
    }

    @Test
    void 지운_일을_이어_고친_것은_남의_빈_카드_자리에서도_버리고_그_자리는_그대로_둔다() {
        Session s1 = editThenRemoved();
        Session s2 = new Session("S2");
        Line x = new Line("X", "main").edited("S2", 20);
        x.dirty = false;
        send(25, s2, x);

        send(40, s1, x.edited("S1", 40));
        assertThat(store.cards()).hasSize(2);
        assertThat(card(2).key).isEqualTo("c:1:X");
        assertThat(card(2).empty()).isTrue();

        send(60, s2, x.edited("S2", 60));
        assertThat(store.cards()).hasSize(2);
        assertThat(card(2).empty()).isFalse();
    }

    @Test
    void 지운_기억이_있어도_붙어_일하던_카드는_새_브랜치로_따라간다() {
        Session s1 = editThenRemoved();
        Line y = new Line("Y", "main");
        send(20, new Session("S2"), y.edited("S2", 20));
        send(30, s1, y.edited("S1", 30));
        assertThat(attached("S1")).isEqualTo(card(2).taskId);

        // 커밋하지 않은 수정을 들고 옮겨 앞 브랜치에는 남은 것이 없다
        y.editedAt = null;
        y.dirty = false;
        send(40, s1, y, new Line("Y", "fix/n").edited("S1", 40));

        assertThat(store.cards()).hasSize(2);
        assertThat(card(2).key).isEqualTo("b:fix/n");
    }

    @Test
    void 지운_기억이_있어도_끝나기_전의_일이_늦게_오면_그_카드를_다시_연다() {
        Session s1 = new Session("S1");
        Line x = new Line("X", "main").edited("S1", 10).committed(20, "fix: 로그인");
        send(20, s1, x);
        send(22, s1.interview(22));
        removeByUser(2, 23);
        close(1, 80);

        send(105, s1, x.edited("S1", 30));

        assertThat(card(1).open()).isTrue();
        assertThat(store.cards()).hasSize(2);
    }

    @Test
    void 지운_뒤에_이어받은_계획의_일은_이어받은_카드에_적힌다() {
        Session s1 = editThenRemoved();
        send(22, new Session("S0").interview(20).plan(22, null));
        send(30, s1.exec(30));

        Line x = new Line("X", "main").edited("S1", 40).committed(50, "fix: 로그인");
        send(50, s1, x);

        assertThat(store.cards()).hasSize(2);
        assertThat(card(2).key).isEqualTo("c:1:X");
        assertThat(card(2).ownLine(x.key())).isPresent();
    }

    @Test
    void 남의_계획을_이어받으면_지운_기억이_풀린다() {
        Session s1 = editThenRemoved();
        send(22, new Session("S0").plan(22, null));
        send(30, s1.exec(30));
        send(50, s1, new Line("X", "main").edited("S1", 40).committed(50, "fix: 로그인"));

        send(310, s1, new Line("X", "fix/b").edited("S1", 310));

        assertThat(store.cards()).hasSize(3);
        assertThat(attached("S1")).isEqualTo(card(3).taskId);
    }

    @Test
    void 다른_레포의_지운_기억도_지운_뒤에_이어받으면_풀린다() {
        Session s1 = new Session("S1").in(BETA).interview(10);
        send(10, s1);
        removeByUser(1, 15);
        Line y = new Line("Y", "main").in(BETA);

        // 지우기 전의 실행이 늦게 왔다. 이어받아도 지운 일은 그대로 지운 일이다
        send(20, new Session("S0").plan(11, null));
        send(21, s1.in(ALPHA).exec(12));
        assertThat(attached("S1")).isEqualTo(card(2).taskId);
        send(25, s1, y.edited("S1", 25));
        assertThat(store.cards()).hasSize(2);

        close(2, 26);
        send(28, new Session("S2").plan(28, null));
        send(30, s1.exec(30));
        assertThat(attached("S1")).isEqualTo(card(3).taskId);
        send(40, s1, y.edited("S1", 40));
        assertThat(attached("S1")).isEqualTo(card(4).taskId);
    }

    @Test
    void 지운_뒤_이어받기_전에_고친_것은_이어받은_카드로_안_간다() {
        Session s1 = editThenRemoved();
        send(22, new Session("S0").interview(20).plan(22, null));

        // 고친 것이 실행 신호와 함께 왔다
        send(35, s1.exec(30), new Line("X", "main").edited("S1", 25));

        assertThat(store.cards()).hasSize(2);
        assertThat(card(2).key).isEqualTo("s:1:S1");
        assertThat(card(2).lines).isEmpty();
    }

    @Test
    void 지운_뒤에_쓴_내_계획을_실행하면_남의_계획을_안_이어받는다() {
        Session s1 = editThenRemoved();
        send(20, s1.plan(20, null));
        assertThat(store.cards()).as("지운 일의 계획").singleElement()
                .satisfies(card -> assertThat(card.planWrittenAt).isNull());
        send(22, new Session("S0").plan(22, null));

        send(30, s1.exec(30));

        assertThat(card(2).key).isEqualTo("s:1:S0");
        assertThat(attached("S1")).isEqualTo(card(1).taskId);
    }

    @Test
    void 지운_뒤에_쓴_내_계획과_실행이_한_건에_와도_남의_계획을_안_이어받는다() {
        Session s1 = editThenRemoved();
        send(22, new Session("S0").plan(22, null));

        send(30, s1.plan(20, null).exec(30));
        assertThat(card(2).key).isEqualTo("s:1:S0");
        assertThat(attached("S1")).isEqualTo(card(1).taskId);

        send(40, s1.plan(40, null).exec(40));
        assertThat(card(2).key).as("쓰자마자 실행").isEqualTo("s:1:S0");
    }

    /** 레포가 없는 폴더에서 쓴 계획은 늦게 온다. 지우기 전에 썼어도 지운 카드에 적힌 적이 없다. */
    @Test
    void 지우기_전에_쓴_내_계획이_실행과_함께_늦게_와도_남의_계획을_안_이어받는다() {
        Session s1 = editThenRemoved();
        send(22, new Session("S0").plan(22, null));

        send(30, s1.plan(12, null).exec(30));

        assertThat(card(2).key).isEqualTo("s:1:S0");
    }

    @Test
    void 지운_뒤에_새_일을_시작했으면_지운_일의_계획은_이어받기를_안_막는다() {
        Session s1 = editThenRemoved();
        send(20, s1.plan(20, null));
        send(25, s1.newJob(25, null, null));
        send(27, new Session("S0").plan(27, null));

        send(30, s1.exec(30));

        assertMerged(card(2), card(3).taskId);
        assertThat(attached("S1")).isEqualTo(card(3).taskId);
    }

    @Test
    void 지운_카드에_적힌_계획과_실행한_뒤에_쓴_계획은_이어받기를_안_막는다() {
        Session s1 = new Session("S1").plan(10, null);
        send(10, s1);
        removeByUser(1, 15);
        send(22, new Session("S0").plan(22, null));
        send(30, s1.exec(30));
        assertThat(attached("S1")).as("지운 카드에 적힌 계획").isEqualTo(card(2).taskId);

        Session s2 = new Session("S2").in(BETA).interview(40);
        send(40, s2);
        removeByUser(3, 45);
        send(52, new Session("S3").in(BETA).plan(52, null));
        send(70, s2.exec(60).plan(70, null));
        assertThat(attached("S2")).as("실행한 뒤에 쓴 계획").isEqualTo(card(4).taskId);
    }

    @Test
    void 지우기_전의_실행이_늦게_오면_남의_계획을_안_이어받는다() {
        Session s1 = new Session("S1");
        Session s2 = new Session("S2");
        Line x = new Line("X", "main");
        send(10, s1, x.edited("S1", 10));
        send(11, s2, x.edited("S2", 11));
        send(12, new Session("S0").plan(12, null));
        removeByUser(1, 16);

        send(20, s1.exec(14));
        assertThat(card(2).key).isEqualTo("s:1:S0");

        // 그 뒤에 시작한 새 일로 지운 기억이 풀렸어도, 지운 때까지의 실행은 지운 일의 것이다
        send(21, s2.exec(16).newJob(18, null, null));
        assertThat(card(2).key).isEqualTo("s:1:S0");
        assertThat(attached("S2")).isEqualTo(card(3).taskId);
    }

    /** S1이 X를 고쳐 생긴 카드를 사람이 15분에 지웠다. */
    private Session editThenRemoved() {
        Session s1 = new Session("S1");
        send(10, s1, new Line("X", "main").edited("S1", 10));
        removeByUser(1, 15);
        return s1;
    }

    // ---- 지운 뒤에도 이어서 한 일 ----

    /** 카드로 만들지 않더라도 적어는 둔다. 잊으면 그 줄로 생기는 다음 카드가 지운 일의 커밋을 제 것으로 센다. */
    @Test
    void 지운_일의_커밋은_같은_세션의_다음_카드로_안_온다() {
        Session s1 = editThenRemoved();
        Line x = commitAfterRemoval(s1);

        send(40, s1.interview(40));
        send(50, s1, x.edited("S1", 50));

        assertLeftoverNotCounted(card(2), x);
    }

    @Test
    void 지운_일의_커밋은_같은_폴더를_고친_다른_세션의_카드로도_안_온다() {
        Line x = commitAfterRemoval(editThenRemoved());

        send(40, new Session("S2"), x.edited("S2", 40));

        assertLeftoverNotCounted(card(2), x);
    }

    @Test
    void 지운_일의_커밋은_이어받은_남의_계획_카드로도_안_온다() {
        Session s1 = editThenRemoved();
        Line x = commitAfterRemoval(s1);
        send(24, new Session("S0").interview(22).plan(24, null));
        send(30, s1.exec(30));

        send(40, s1, x.edited("S1", 40));

        assertLeftoverNotCounted(card(2), x);
    }

    @Test
    void 지운_일의_커밋은_그_자리에_앉은_남의_빈_카드로도_안_온다() {
        Session s1 = editThenRemoved();
        Session s2 = new Session("S2");
        Line x = new Line("X", "main").edited("S2", 20);
        x.dirty = false;
        send(25, s2, x);
        send(35, s1, x.edited("S1", 30).committed(35, "fix: 로그인"));

        send(50, s2, x.edited("S2", 50));

        assertLeftoverNotCounted(card(2), x);
    }

    /** 세션이 붙은 카드는 남의 것이고 그 줄은 처음 본다. 지운 카드의 번호를 기억해야 적을 곳을 안다. */
    @Test
    void 남의_카드에_붙은_뒤에_이어_한_지운_일의_커밋도_다음_카드로_안_온다() {
        Session s1 = editThenRemoved();
        Line y = new Line("Y", "main");
        send(20, new Session("S2"), y.edited("S2", 20));
        send(25, s1, y.edited("S1", 25));

        Line x = new Line("X", "fix/z").edited("S1", 28).committed(30, "fix: 로그인");
        send(30, s1, x);
        assertThat(store.cards()).hasSize(2);
        assertThat(attached("S1")).isEqualTo(card(2).taskId);
        assertThat(card(2).lines).doesNotContainKey(x.key());

        send(40, new Session("S3"), x.edited("S3", 40));

        assertLeftoverNotCounted(card(3), x);
    }

    @Test
    void 지운_일의_진행_수는_다음_카드로_안_온다() {
        Session s1 = editThenRemoved();
        Line x = new Line("X", "main").edited("S1", 10).steps(3, 7, 18).committed(20, "fix: 로그인");
        send(20, s1, x);

        Session s2 = new Session("S2");
        send(40, s2, x.edited("S2", 40));
        assertThat(line(2, x).stepsBaseAt).isEqualTo(at(18));

        // 다음 카드에서 커밋한 것은 그 카드의 것이다
        send(50, s2, x.committed(50, "feat: 검색"));
        assertTitle(card(2), "feat: 검색", TitleSource.COMMIT);
    }

    @Test
    void 지운_카드에는_그_줄만_적는다() {
        send(10, new Session("S1").interview(10));
        pin(1, INTERVIEWING);
        removeByUser(1, 15);
        assertOnlyLineWritten(1, new Line("X", "main").edited("S1", 20).committed(30, "fix: 로그인"));

        // 끝난 뒤에 지운 카드
        Line y = new Line("Y", "main").edited("S2", 40);
        send(40, new Session("S2"), y);
        close(2, 50);
        removeByUser(2, 55);
        assertOnlyLineWritten(2, y.edited("S2", 60).committed(70, "feat: 검색"));
    }

    @Test
    void 지운_카드를_찾을_수_없으면_아무_데도_안_적는다() {
        editThenRemoved();
        List<Card> before = store.cards();
        for (Long gone : Arrays.asList(null, 999L)) {
            SessionState session = session("S1");
            session.removedTaskId = gone;
            store.save(session);

            Outcome outcome = send(20, new Session("S2"), new Line("X", "main").edited("S1", 20));

            assertThat(outcome.code()).isEqualTo(Code.OK);
            assertThat(store.cards()).usingRecursiveComparison().isEqualTo(before);
        }
    }

    @Test
    void 두_번_지우면_나중에_지운_카드에_적고_그_전의_일은_앞일로_둔다() {
        Session s1 = new Session("S1");
        Line x = new Line("X", "main").edited("S1", 10).steps(1, 7, 8);
        send(10, s1, x);
        removeByUser(1, 15);
        send(20, s1.interview(20));
        removeByUser(2, 25);

        send(30, s1, x.steps(3, 7, 28).committed(30, "fix: 로그인"));

        assertThat(line(1, x).ownAt).isNull();
        assertThat(card(2).lines).containsKey(x.key());
        assertThat(line(2, x).ownAt).isEqualTo(at(30));
        assertThat(line(2, x).baseAt).isEqualTo(at(10));
        assertThat(line(2, x).stepsBaseAt).isEqualTo(at(8));

        // 또 커밋해도 앞일의 끝은 그대로다
        send(40, s1, x.committed(40, "fix: 로그아웃"));
        assertThat(line(2, x).ownAt).isEqualTo(at(40));
        assertThat(line(2, x).baseAt).isEqualTo(at(10));
        assertThat(line(2, x).stepsBaseAt).isEqualTo(at(8));
    }

    /** 카드를 지운 뒤인 20분에 S1이 X에서 이어서 커밋했다. */
    private Line commitAfterRemoval(Session s1) {
        Line x = new Line("X", "main").edited("S1", 10).committed(20, "fix: 로그인");
        send(20, s1, x);
        assertThat(store.cards()).hasSize(1);
        return x;
    }

    private static void assertLeftoverNotCounted(Card card, Line line) {
        assertThat(card.lines).containsKey(line.key());
        assertThat(card.ownLine(line.key())).isEmpty();
        assertTitle(card, "알파 직접 작업", TitleSource.FALLBACK);
    }

    /** 지운 세션이 이어 한 일을 다른 세션이 보고 보낸다. 지운 세션이 보내면 그 신호가 붙어 있는 카드에 적힌다. */
    private void assertOnlyLineWritten(int n, Line line) {
        Card before = card(n);
        SessionState session = session(line.session);
        List<History> history = store.history();

        send(90, new Session("S9"), line);

        assertThat(card(n).lines).containsKey(line.key());
        assertThat(line(n, line).ownAt).isEqualTo(line.ownAt);
        assertThat(line(n, line).baseAt).isNull();
        assertThat(card(n)).usingRecursiveComparison().ignoringFields("lines").isEqualTo(before);
        assertThat(session(line.session)).usingRecursiveComparison().isEqualTo(session);
        assertThat(store.history()).isEqualTo(history);
    }

    // ---- 계획을 이어받은 카드 ----

    @Test
    void 내_계획이_있으면_남의_계획을_안_이어받는다() {
        Session s1 = new Session("S1").plan(10, null);
        send(10, s1);
        send(20, s1.exec(20));
        assertThat(reasons(1)).as("내 계획을 내가 실행").containsExactly("계획 작성");

        send(30, new Session("S2").plan(30, null));
        send(40, s1.exec(40));
        assertThat(store.cards()).extracting(c -> c.key).containsExactly("s:1:S1", "s:1:S2");
        assertThat(attached("S1")).isEqualTo(card(1).taskId);

        // 내 계획이라도 이미 끝난 일의 것이면 막지 않는다
        close(1, 50);
        send(60, s1.exec(60));
        assertThat(attached("S1")).isEqualTo(card(2).taskId);
    }

    @Test
    void 어느_계획인지_알_수_없으면_안_이어받는다() {
        send(10, new Session("S1").plan(10, null));
        send(11, new Session("S2").plan(11, null));
        send(20, new Session("S3").exec(20));
        assertThat(attached("S3")).as("계획이 둘").isNull();

        send(30, new Session("S4").in(BETA).plan(30, null));
        send(31, new Session("S5").in(BETA).exec(30));
        assertThat(attached("S5")).as("실행보다 먼저 쓴 계획이 아님").isNull();
    }

    /** 레포가 없는 폴더에서 쓴 계획은 카드가 안 되고, 나중에 다른 신호와 함께 온다. */
    @Test
    void 내_계획과_실행이_한_건에_와도_남의_계획을_안_이어받는다() {
        send(12, new Session("S0").interview(10).plan(12, "검색 개선"));
        Session s1 = new Session("S1").interview(20);
        send(20, s1);

        send(40, s1.plan(30, "로그인 개선").exec(40));
        assertThat(store.cards()).extracting(c -> c.key).containsExactly("s:1:S0", "s:1:S1");
        assertThat(attached("S0")).isEqualTo(card(1).taskId);
        assertTitle(card(1), "검색 개선", TitleSource.DOC);
        assertTitle(card(2), "로그인 개선", TitleSource.DOC);
        assertThat(card(2).planWrittenAt).isEqualTo(at(30));

        send(50, new Session("S2").in(BETA).plan(50, null));
        send(60, new Session("S3").in(BETA).plan(60, null).exec(60));
        assertThat(attached("S3")).as("쓰자마자 실행").isEqualTo(card(4).taskId);
    }

    @Test
    void 이어받기_전에_고친_것은_이어받은_카드로_안_간다() {
        send(10, new Session("S0").plan(10, null));
        Session s1 = new Session("S1").exec(30);

        send(35, s1, new Line("X", "main").edited("S1", 25));

        assertThat(store.cards()).extracting(c -> c.key).containsExactly("s:1:S1", "c:1:X");
        assertThat(card(1).lines).isEmpty();
        assertThat(attached("S1")).isEqualTo(card(1).taskId);
    }

    @Test
    void 이어받은_카드의_새_일_시각은_앞으로_안_당겨진다() {
        send(36, new Session("S1").plan(10, null).interview(35));

        send(40, new Session("S2").exec(30));

        assertThat(attached("S2")).isEqualTo(card(1).taskId);
        assertThat(card(1).signalAt).isEqualTo(at(35));
    }

    @Test
    void 실행한_뒤에_쓴_계획은_한_건에_와도_이어받은_카드에_적힌다() {
        send(10, new Session("S0").plan(10, "첫 문서"));

        send(40, new Session("S1").exec(30).plan(40, "고친 문서"));

        assertMerged(card(2), card(1).taskId);
        assertThat(attached("S1")).isEqualTo(card(1).taskId);
        assertThat(card(1).planWrittenAt).isEqualTo(at(40));
        assertTitle(card(1), "고친 문서", TitleSource.DOC);
    }

    @Test
    void 자리를_잡은_계획_카드는_안_이어받는다() {
        Line x = new Line("X", "main").edited("S1", 20);
        x.dirty = false;
        send(20, new Session("S1").plan(10, null), x);
        assertThat(card(1).empty()).isTrue();

        send(30, new Session("S2").exec(30));

        assertThat(card(1).key).isEqualTo("c:1:X");
        assertThat(attached("S2")).isNull();
    }

    @Test
    void 계획을_넘긴_세션이_새_인터뷰를_하면_새_카드() {
        Session s1 = handOver(ALPHA, "S1", "S2", 10);

        send(20, s1.interview(20));

        assertThat(store.cards()).extracting(c -> c.key).containsExactly("s:1:S2", "s:1:S1");
        assertThat(attached("S1")).isEqualTo(card(2).taskId);
        assertThat(attached("S2")).isEqualTo(card(1).taskId);
    }

    @Test
    void 계획을_넘긴_세션의_수정은_이어받은_카드를_옮기지도_지우지도_않는다() {
        // 깨끗한 자리
        Session s1 = handOver(ALPHA, "S1", "S2", 10);
        send(20, s1, new Line("X", "main").edited("S1", 20));
        assertThat(attached("S1")).isEqualTo(card(2).taskId);

        // 남의 수정이 섞인 자리
        Session s3 = handOver(BETA, "S3", "S4", 30);
        Line y = new Line("Y", "main").in(BETA);
        send(40, new Session("S5").in(BETA), y.edited("S5", 40));
        send(50, s3, y.edited("S3", 50));
        assertThat(attached("S3")).isEqualTo(card(4).taskId);

        assertThat(store.cards()).allMatch(Card::open)
                .extracting(c -> c.key).containsExactly("s:1:S2", "c:1:X", "s:1:S4", "c:1:Y");
    }

    @Test
    void 계획을_넘긴_세션이_심포니_작업_브랜치를_고쳐도_이어받은_카드는_그대로() {
        symphonyTask(true);
        Session s1 = handOver(ALPHA, "S1", "S2", 10);

        send(20, s1, new Line("X", SYMPHONY_BRANCH).edited("S1", 20));

        assertThat(card(1).open()).isTrue();
        assertThat(attached("S1")).isEqualTo(SYMPHONY);
        assertThat(attached("S2")).isEqualTo(card(1).taskId);
    }

    @Test
    void 계획을_넘긴_세션이_다시_실행하면_되받는다() {
        Session s1 = handOver(ALPHA, "S1", "S2", 10);

        send(20, s1.exec(20));

        assertThat(store.cards()).singleElement().satisfies(card -> assertThat(card.key).isEqualTo("s:1:S1"));
        assertThat(attached("S1")).isEqualTo(card(1).taskId);
    }

    @Test
    void 계획을_넘긴_세션이_고쳐_쓴_계획과_실행이_한_건에_와도_되받는다() {
        Session s1 = handOver(ALPHA, "S1", "S2", 10);

        send(40, s1.plan(30, "고친 계획").exec(40));

        assertThat(store.cards()).singleElement().satisfies(card -> assertThat(card.key).isEqualTo("s:1:S1"));
        assertThat(card(1).planWrittenAt).isEqualTo(at(30));
        assertTitle(card(1), "고친 계획", TitleSource.DOC);
    }

    @Test
    void 다른_레포에_지운_기억이_있어도_되받는다() {
        send(5, new Session("S1").in(BETA).interview(5));
        removeByUser(1, 6);
        Session s1 = handOver(ALPHA, "S1", "S2", 10);

        send(20, s1.exec(20));

        assertThat(card(2).key).isEqualTo("s:1:S1");
    }

    @Test
    void 붙어_있던_카드에_적은_계획은_이어받은_카드에_또_안_적는다() {
        Session s1 = handOver(BETA, "S1", "S2", 10);
        send(20, new Session("S3").plan(20, "검색 개선"));

        send(40, s1.in(ALPHA).plan(30, "고친 계획").exec(40));

        assertThat(card(1).planWrittenAt).isEqualTo(at(30));
        assertThat(attached("S1")).isEqualTo(card(2).taskId);
        assertThat(card(2).planWrittenAt).isEqualTo(at(20));
        assertTitle(card(2), "검색 개선", TitleSource.DOC);
    }

    @Test
    void 계획을_넘긴_세션의_계획과_보고는_이어받은_카드에_적힌다() {
        Session s1 = handOver(ALPHA, "S1", "S2", 10);

        send(20, s1.plan(20, "고친 계획"));
        assertThat(card(1).planWrittenAt).isEqualTo(at(20));
        assertTitle(card(1), "고친 계획", TitleSource.DOC);

        send(30, s1.report(30, "로그인 오류 수정", "문구를 고침"));
        assertTitle(card(1), "로그인 오류 수정", TitleSource.TOOL);
        assertThat(card(1).description).isEqualTo("문구를 고침");
        assertThat(card(1).key).isEqualTo("s:1:S2");
        assertThat(store.cards()).hasSize(1);
    }

    @Test
    void 합치면_붙어_있던_다른_세션도_함께_간다() {
        // 계획을 이어받으며 내 빈 카드를 합칠 때
        Session s1 = new Session("S1").in(BETA).interview(10);
        send(10, s1);
        attach("S2", 1);
        send(11, new Session("S3").in(BETA).plan(11, null));
        Item exec = item(20, s1.exec(20));
        apply(exec, 20);
        assertMerged(card(1), card(2).taskId);
        assertThat(attached("S1")).isEqualTo(card(2).taskId);
        assertThat(attached("S2")).isEqualTo(card(2).taskId);
        assertThat(session("S1").seq).isEqualTo(exec.seq());
        assertThat(session("S1").activityAt).isEqualTo(at(20));
        assertThat(session("S1").handled).containsOnlyKeys("interviewAt", "planExecAt");

        // 살아 있는 심포니 작업의 브랜치를 고쳤을 때
        symphonyTask(true);
        handOver(ALPHA, "S4", "S5", 30);
        send(40, new Session("S5"), new Line("X", SYMPHONY_BRANCH).edited("S5", 40));
        assertMerged(card(3), SYMPHONY);
        assertThat(attached("S4")).isEqualTo(SYMPHONY);
        assertThat(attached("S5")).isEqualTo(SYMPHONY);

        // 남의 수정이 섞인 자리를 고쳤을 때
        Line y = new Line("Y", "main");
        handOver(ALPHA, "S6", "S7", 50);
        send(60, new Session("S8"), y.edited("S8", 60));
        send(70, new Session("S7"), y.edited("S7", 70));
        assertMerged(card(4), card(5).taskId);
        assertThat(attached("S6")).isEqualTo(card(5).taskId);
        assertThat(attached("S7")).isEqualTo(card(5).taskId);
    }

    /** planner가 계획을 쓰고 1분 뒤 executor가 그 계획을 실행한다. 아직 아무도 고치지 않았다. */
    private Session handOver(String repo, String planner, String executor, int t) {
        int before = store.cards().size();
        Session session = new Session(planner).in(repo).plan(t, null);
        send(t, session);
        Card plan = card(before + 1);
        send(t + 1, new Session(executor).in(repo).exec(t + 1));

        assertThat(store.find(plan.taskId)).hasValueSatisfying(c -> assertThat(c.key).isEqualTo("s:1:" + executor));
        assertThat(attached(planner)).isEqualTo(plan.taskId);
        assertThat(attached(executor)).isEqualTo(plan.taskId);
        return session;
    }

    // ---- 보내기 ----

    private Outcome send(int t, Session session, Line... lines) {
        return apply(item(t, session, lines), t);
    }

    private Item item(int t, Session session, Line... lines) {
        List<LineSignal> signals = Arrays.stream(lines).map(line -> line.signal(++seq)).toList();
        return new Item(++seq, session.signal(t), signals);
    }

    private Outcome apply(Item item, int t) {
        return apply(USER, PC, item, t);
    }

    /** 받는 쪽처럼, 한도에 걸린 토막이 한 일은 되돌린다. */
    private Outcome apply(String user, long device, Item item, int t) {
        State before = store.state();
        Outcome outcome = rules.apply(user, device, item, at(t));
        if (outcome.code() == Code.CARD_LIMIT) store.restore(before);
        return outcome;
    }

    /** 세션 하나. PC처럼 값이 쌓이고, 보낼 때마다 그때까지의 값이 모두 실린다. */
    private static final class Session {
        private final String id;
        private String repo = ALPHA;
        private WorkActivity activity = WorkActivity.WORKING;
        private OffsetDateTime interviewAt;
        private OffsetDateTime planWrittenAt;
        private OffsetDateTime planExecAt;
        private OffsetDateTime designAt;
        private OffsetDateTime planApprovedAt;
        private OffsetDateTime reportAt;
        private OffsetDateTime newJobAt;
        private String docTitle;
        private String reportTitle;
        private String reportSummary;

        private Session(String id) {
            this.id = id;
        }

        private Session in(String repo) {
            this.repo = repo;
            return this;
        }

        private Session interview(int t) {
            interviewAt = at(t);
            return this;
        }

        private Session newJob(int t, String title, String summary) {
            newJobAt = at(t);
            reportTitle = title;
            reportSummary = summary;
            return this;
        }

        private Session plan(int t, String title) {
            planWrittenAt = at(t);
            docTitle = title;
            return this;
        }

        private Session approve(int t) {
            planApprovedAt = at(t);
            return this;
        }

        private Session exec(int t) {
            planExecAt = at(t);
            return this;
        }

        private Session design(int t) {
            designAt = at(t);
            return this;
        }

        private Session report(int t, String title, String summary) {
            reportAt = at(t);
            reportTitle = title;
            reportSummary = summary;
            return this;
        }

        private SessionSignal signal(int t) {
            return new SessionSignal(id, repo, activity, at(t), interviewAt, planWrittenAt, planExecAt, designAt,
                    planApprovedAt, reportAt, newJobAt, docTitle, reportTitle, reportSummary);
        }
    }

    /** 체크아웃 폴더의 브랜치 하나. 보낼 때마다 지금 값이 실린다. */
    private static final class Line {
        private final String checkout;
        private final String branch;
        private String repo = ALPHA;
        private String session;
        private OffsetDateTime editedAt;
        private boolean dirty;
        private OffsetDateTime ownAt;
        private String ownTitle;
        private Integer stepsDone;
        private Integer stepsTotal;
        private OffsetDateTime stepsAt;

        private Line(String checkout, String branch) {
            this.checkout = checkout;
            this.branch = branch;
        }

        private LineKey key() {
            return new LineKey(PC, checkout, branch);
        }

        private Line in(String repo) {
            this.repo = repo;
            return this;
        }

        private Line edited(String session, int t) {
            this.session = session;
            editedAt = at(t);
            dirty = true;
            return this;
        }

        private Line committed(int t, String title) {
            ownAt = at(t);
            ownTitle = title;
            dirty = false;
            return this;
        }

        private Line steps(int done, int total, int t) {
            stepsDone = done;
            stepsTotal = total;
            stepsAt = at(t);
            return this;
        }

        private Line noSteps() {
            stepsDone = null;
            stepsTotal = null;
            stepsAt = null;
            return this;
        }

        private LineSignal signal(long seq) {
            return new LineSignal(seq, repo, checkout, branch, session, editedAt, dirty,
                    ownAt == null ? null : "c" + ownAt.toEpochSecond(), ownAt, ownTitle,
                    stepsDone, stepsTotal, stepsAt);
        }
    }

    // ---- 저장된 것 ----

    /** 만든 순서로 n번째 카드. */
    private Card card(int n) {
        List<Card> cards = store.cards();
        assertThat(cards).as("카드").hasSizeGreaterThanOrEqualTo(n);
        return cards.get(n - 1);
    }

    private CardLine line(int n, Line line) {
        return card(n).lines.get(line.key());
    }

    private CardLine linked(Line line) {
        return store.linkedLine(SYMPHONY, line.key()).orElseThrow();
    }

    private SessionState session(String sessionId) {
        return store.session(PC, sessionId);
    }

    private Long attached(String sessionId) {
        return session(sessionId).taskId;
    }

    private List<String> reasons(int n) {
        long taskId = card(n).taskId;
        return store.history().stream().filter(h -> h.taskId() == taskId).map(History::reason).toList();
    }

    private static void assertTitle(Card card, String title, TitleSource source) {
        assertThat(card.title).isEqualTo(title);
        assertThat(card.titleSource).isEqualTo(source);
    }

    private void assertMerged(Card card, long into) {
        assertThat(card.removed).isTrue();
        assertThat(card.removedReason).isEqualTo(RemovedReason.MERGED);
        assertThat(card.mergedInto).isEqualTo(into);
        assertThat(card.key).isNull();
        assertThat(store.history()).contains(
                new History(card.taskId, card.status, card.status, "작업 #" + into + "에 합침"));
    }

    // ---- 규칙 밖에서 일어나는 일 ----

    private void symphonyTask(boolean alive) {
        symphonyTask("https://git.example.com/group/alpha.git", alive);
    }

    private void symphonyTask(String gitUrl, boolean alive) {
        store.addSymphonyTask(new LiveTask(SYMPHONY, "group/alpha", gitUrl, alive));
    }

    private void change(int n, Consumer<Card> change) {
        Card card = card(n);
        change.accept(card);
        store.save(card, null);
    }

    /** 사람이 단계를 바로잡는다. */
    private void pin(int n, TaskStatus status) {
        change(n, card -> {
            card.status = status;
            card.stagePinned = true;
            card.handAdjusted = true;
        });
    }

    private void close(int n, int t) {
        change(n, card -> {
            card.status = CLOSED;
            card.closedAt = at(t);
            card.key = null;
        });
    }

    /** 사람이 카드를 지운다. 붙어 있던 세션은 지운 때를 기억한다. */
    private void removeByUser(int n, int t) {
        change(n, card -> {
            card.removed = true;
            card.removedReason = RemovedReason.USER;
            card.key = null;
        });
        for (SessionState session : store.sessionsOf(card(n).taskId)) {
            session.removedAt = at(t);
            session.removedLiftedAt = null;
            session.removedCatalogId = card(n).repo.catalogId();
            session.removedTaskId = card(n).taskId;
            store.save(session);
        }
    }

    private void attach(String sessionId, int n) {
        SessionState session = session(sessionId);
        session.taskId = card(n).taskId;
        store.save(session);
    }
}
