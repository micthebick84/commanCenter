package com.hamonsoft.netismaker.workrecord;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.hamonsoft.netismaker.entity.MrState;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.entity.WorkActivity;
import com.hamonsoft.netismaker.workrecord.CompletionRule.Decision;
import com.hamonsoft.netismaker.workrecord.FakePc.Folder;
import com.hamonsoft.netismaker.workrecord.FakePc.Signal;
import com.hamonsoft.netismaker.workrecord.wire.IngestReply;
import com.hamonsoft.netismaker.workrecord.wire.Snapshot;
import com.hamonsoft.netismaker.workrecord.wire.Snapshot.Item;
import com.hamonsoft.netismaker.workrecord.wire.SnapshotParser;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.hamonsoft.netismaker.workrecord.CardFixtures.at;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 하루 흐름 표를 한 줄씩 따라가고 끝에 남은 카드의 단계를 표의 기대와 견준다.
 * PC와 GitLab만 가짜이고 그 뒤는 진짜 길이다 — 토막을 JSON으로 적어 SnapshotParser와 CardRules에 넣고,
 * 확인은 CompletionRule, 사람의 동작은 CardActions가 한다. 카드를 어디에 두는지는 이어받는 시험이 정한다.
 */
abstract class DayFlowSuite {

    /** @param devices PC 이름("A"·"B") → 기기 id */
    record Env(CardStore store, String userId, CardRepo repo, Map<String, Long> devices) {}

    private record Flow(String name, String sentences, String expected) {}

    /** 폴더 하나. 앞에 PC가 없으면 A의 폴더다. */
    private static final String PLACE = "(B:)?[XY]";

    /** 플러그인처럼 값이 없는 칸은 빼고 시각은 밀리초로 적는다. */
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATE_TIMESTAMPS_AS_NANOSECONDS)
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);

    /** 흐름 하나가 쓸 자리. 다른 흐름의 카드가 보이지 않아야 한다. */
    abstract Env env(String flow);

    /** 규칙을 부르거나 카드를 읽는 일은 모두 여기를 지난다. DB에 두는 시험은 한 번마다 트랜잭션을 연다. */
    protected <T> T inTransaction(Supplier<T> work) {
        return work.get();
    }

    @Test
    void 표의_줄을_모두_읽는다() {
        assertThat(flows("day-flows.txt")).hasSize(61);
        assertThat(flows("day-flows-more.txt")).hasSize(39);
    }

    @TestFactory
    Stream<DynamicTest> 하루_흐름() {
        return Stream.of("day-flows.txt", "day-flows-more.txt").flatMap(file -> flows(file).stream())
                .map(flow -> DynamicTest.dynamicTest(flow.name(), () ->
                        assertThat(new Day(env(flow.name())).run(flow.sentences()))
                                .as(flow.sentences()).isEqualTo(flow.expected())));
    }

    private static List<Flow> flows(String file) {
        try (InputStream in = DayFlowSuite.class.getResourceAsStream("/workrecord/" + file)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().map(line -> {
                String[] cells = line.split("\\|");
                assertThat(cells).as(line).hasSize(3);
                return new Flow(cells[0].strip(), cells[1].strip(), cells[2].strip());
            }).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 흐름 하나. 문장에 때가 없으면 앞 문장의 때다. */
    private final class Day {

        private final Env env;
        private final List<Long> created = new ArrayList<>();
        private final CardStore store;
        private final CardRules rules;
        private final Map<String, FakePc> pcs = new TreeMap<>();
        private final FakeGitLab gitLab;
        private boolean online = true;
        private OffsetDateTime now = at(0);

        Day(Env env) {
            this.env = env;
            store = remembering(env.store(), created);
            String repo = WorkRecordDeviceService.sha256Hex(RepoKeys.normalize(env.repo().gitUrl()));
            // 하루 한도는 이 흐름들이 보지 않는다
            rules = new CardRules(store, hash -> hash.equals(repo) ? Optional.of(env.repo()) : Optional.empty(),
                    Integer.MAX_VALUE);
            env.devices().keySet().forEach(name -> pcs.put(name, new FakePc(name, repo)));
            gitLab = new FakeGitLab(env.repo());
        }

        /** 모르는 낱말이나 남는 낱말이 있으면 던진다. 건너뛰면 다른 흐름을 시험하게 된다. */
        String run(String sentences) {
            for (String sentence : sentences.split(";")) {
                Deque<String> words = new ArrayDeque<>(List.of(sentence.strip().split("\\s+")));
                try {
                    follow(words);
                    if (!words.isEmpty()) throw new IllegalArgumentException("남은 낱말 " + words);
                } catch (RuntimeException e) {
                    throw new IllegalStateException("따라가지 못한 문장: " + sentence.strip(), e);
                }
            }
            return inTransaction(() -> created.stream().map(id -> shown(store.find(id).orElseThrow()))
                    .collect(Collectors.joining(", ")));
        }

        private void follow(Deque<String> words) {
            if (words.element().matches("\\d+")) now = at(Integer.parseInt(words.remove()));
            String first = words.remove();
            switch (first) {
                case "offline" -> online = false;
                case "online" -> {
                    online = true;
                    send();
                }
                case "undo" -> folder(words.remove()).undo();
                case "drop" -> folder(words.remove()).drop();
                case "steps" -> {
                    Folder folder = folder(words.remove());
                    String[] steps = words.remove().split("/");
                    folder.steps(Integer.parseInt(steps[0]), Integer.parseInt(steps[1]), now);
                }
                case "switch" -> folder(words.remove()).switchTo(words.remove());
                case "push" -> gitLab.push(folder(words.remove()).commits());
                case "mr" -> {
                    String branch = words.remove();
                    gitLab.mergeRequest(branch, MrState.valueOf(words.remove().toUpperCase(Locale.ROOT)),
                            pcs.values().stream().flatMap(pc -> pc.commitsOn(branch).stream()).toList());
                }
                case "check" -> {
                    String[] range = words.remove().split("-");
                    for (int t = Integer.parseInt(range[0]); t <= Integer.parseInt(range[1]); t += 5) {
                        now = at(t);
                        check();
                    }
                }
                case "stage", "finish", "reopen", "delete" ->
                        byHand(first, created.get(Integer.parseInt(words.remove()) - 1), words);
                case "-" -> {
                    if (!words.remove().equals("commit")) throw new IllegalArgumentException("세션 없이 하는 것은 commit뿐");
                    folder(words.remove()).commit(now);
                }
                default -> signal(first, words);
            }
        }

        /** 자리가 있으면 그 폴더의 줄이 함께 가고, 없으면 PC A의 세션 값만 간다. */
        private void signal(String session, Deque<String> words) {
            if (!session.matches("S\\d+")) throw new IllegalArgumentException("모르는 말 " + session);
            String act = words.remove();
            String place = nextIf(words, PLACE);
            String activity = nextIf(words, "asking|working");
            Folder folder = place == null ? null : folder(place);
            Signal signal = Signal.LOOK;
            switch (act) {
                case "edit" -> folder.edit(session, now);
                case "commit" -> folder.commit(now);
                default -> signal = Signal.valueOf(act.toUpperCase(Locale.ROOT));
            }
            FakePc pc = place == null ? pcs.get("A") : pc(place);
            pc.signal(now, session, signal, activity == null ? WorkActivity.IDLE
                    : WorkActivity.valueOf(activity.toUpperCase(Locale.ROOT)), folder);
            send();
        }

        /** 쌓인 토막을 PC마다 만들어진 순서로 보낸다. */
        private void send() {
            if (!online) return;
            pcs.forEach((name, pc) -> {
                List<Item> items = pc.drain();
                for (int from = 0; from < items.size(); from += WorkRecordLimits.MAX_ITEMS) {
                    send(env.devices().get(name),
                            items.subList(from, Math.min(from + WorkRecordLimits.MAX_ITEMS, items.size())));
                }
            });
        }

        private void send(long deviceId, List<Item> items) {
            SnapshotParser.Parsed body;
            try {
                body = SnapshotParser.parse(JSON.writeValueAsBytes(new Snapshot(1, "0.0.0", items, null)));
            } catch (JsonProcessingException e) {
                throw new UncheckedIOException(e);
            }
            assertThat(body.badItems()).isEmpty();
            for (Item item : body.snapshot().items()) {
                assertThat(inTransaction(() -> rules.apply(env.userId(), deviceId, item, now)))
                        .isEqualTo(new CardRules.Outcome(IngestReply.Code.OK, Set.of()));
            }
        }

        /** 5분마다 도는 확인 한 번. */
        private void check() {
            inTransaction(() -> {
                for (Card card : openCards()) {
                    Decision landed = CompletionRule.apply(card, landing(card), store.sessionsOf(card.taskId), now);
                    Decision expired = CompletionRule.expire(card, now);
                    if (landed.changed() || expired.changed()) {
                        store.save(card, expired.changed() ? expired.reason() : landed.reason());
                    }
                }
                return null;
            });
        }

        private void byHand(String act, long taskId, Deque<String> words) {
            inTransaction(() -> {
                Card card = store.find(taskId).filter(c -> !c.removed).orElseThrow();
                switch (act) {
                    case "stage" -> CardActions.stage(card, TaskStatus.fromDb(words.remove()), landing(card), now);
                    case "finish" -> CardActions.finish(card, now);
                    case "reopen" -> {
                        Optional<Card> holder = CardActions.keyOf(card).flatMap(key ->
                                openCards().stream().filter(other -> key.equals(other.key)).findFirst());
                        CardActions.reopen(card, holder, landing(card), now);
                    }
                    case "delete" -> CardActions.remove(card, store.sessionsOf(taskId), now).forEach(store::save);
                }
                store.save(card, "사람이 바꿈");
                return null;
            });
        }

        private List<Card> openCards() {
            return store.openCards(env.userId(), env.repo().catalogId());
        }

        /** 진짜 확인처럼 내 커밋이 있는 줄만 묻는다. */
        private Map<LineKey, LandingState> landing(Card card) {
            Map<LineKey, LandingState> answers = new HashMap<>();
            card.lines.keySet().forEach(key ->
                    card.ownLine(key).ifPresent(line -> answers.put(key, gitLab.landing(line, card.mrIid))));
            return answers;
        }

        private FakePc pc(String place) {
            return pcs.get(place.startsWith("B:") ? "B" : "A");
        }

        private Folder folder(String place) {
            if (!place.matches(PLACE)) throw new IllegalArgumentException("모르는 자리 " + place);
            return pc(place).folder(place.substring(place.length() - 1));
        }
    }

    private static String nextIf(Deque<String> words, String pattern) {
        return !words.isEmpty() && words.element().matches(pattern) ? words.remove() : null;
    }

    private static String shown(Card card) {
        if (!card.removed) return card.status.dbValue();
        return switch (card.removedReason) {
            case MERGED -> "삭제(합침)";
            case USER -> "삭제(사람)";
            case EXPIRED -> "삭제(14일)";
        };
    }

    /** 표의 n은 카드를 만든 차례다. 저장소에는 지운 카드까지 차례로 주는 조회가 없어 만들 때 적어 둔다. */
    private static CardStore remembering(CardStore store, List<Long> created) {
        return (CardStore) Proxy.newProxyInstance(CardStore.class.getClassLoader(), new Class<?>[]{CardStore.class},
                (proxy, method, args) -> {
                    try {
                        Object result = method.invoke(store, args);
                        if (method.getName().equals("create")) created.add(((Card) result).taskId);
                        return result;
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }
}
