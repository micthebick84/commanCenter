package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.TaskStatus;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * 시험용 저장소. 넣을 때도 꺼낼 때도 깊은 복사를 해서, 고치고 저장을 잊은 규칙이 통과하지 않는다.
 * 열쇠가 겹치면 저장하는 그 순간에 던진다 — DB의 유니크 인덱스도 저장할 때마다 검사한다.
 */
class InMemoryCardStore implements CardStore {

    /** 심포니 작업의 번호와 섞이지 않게 떨어뜨린다. */
    private static final long FIRST_ID = 101;

    /** 이력 한 줄. 새 카드의 첫 줄은 from이 비어 있다. */
    record History(long taskId, TaskStatus from, TaskStatus to, String reason) {}

    record SessionKey(long deviceId, String sessionId) {}

    record LinkedKey(long taskId, LineKey line) {}

    /** 저장된 것 전부. 견주거나, 부른 쪽의 트랜잭션처럼 되돌리는 데 쓴다. */
    record State(Map<Long, Card> cards, Map<Long, OffsetDateTime> createdAt, Map<SessionKey, SessionState> sessions,
                 Map<LinkedKey, CardLine> linkedLines, List<History> history) {

        private State() {
            this(new TreeMap<>(), new TreeMap<>(), new HashMap<>(), new HashMap<>(), new ArrayList<>());
        }

        private State copy() {
            State copy = new State();
            cards.forEach((id, card) -> copy.cards.put(id, copyOf(card)));
            copy.createdAt.putAll(createdAt);
            sessions.forEach((key, session) -> copy.sessions.put(key, copyOf(session)));
            linkedLines.forEach((key, line) -> copy.linkedLines.put(key, copyOf(line)));
            copy.history.addAll(history);
            return copy;
        }
    }

    private State saved = new State();
    private final Map<Long, LiveTask> symphonyTasks = new HashMap<>();

    State state() {
        return saved.copy();
    }

    void restore(State before) {
        saved = before.copy();
    }

    /** 지운 것까지 모두, 만든 순서대로. */
    List<Card> cards() {
        return saved.cards.values().stream().map(InMemoryCardStore::copyOf).toList();
    }

    List<History> history() {
        return List.copyOf(saved.history);
    }

    void addSymphonyTask(LiveTask task) {
        symphonyTasks.put(task.id(), task);
    }

    @Override
    public List<Card> openCards(String userId, long catalogId) {
        return cardsOf(userId, catalogId).filter(Card::open).map(InMemoryCardStore::copyOf).toList();
    }

    @Override
    public Optional<Card> lastCardWithLine(String userId, long catalogId, LineKey k) {
        return cardsOf(userId, catalogId).filter(c -> c.lines.containsKey(k))
                .max(Comparator.<Card>comparingLong(c -> c.lines.get(k).seq).thenComparing(c -> c.taskId))
                .map(InMemoryCardStore::copyOf);
    }

    private Stream<Card> cardsOf(String userId, long catalogId) {
        return saved.cards.values().stream()
                .filter(c -> c.userId.equals(userId) && c.repo.catalogId() == catalogId);
    }

    @Override
    public Optional<Card> find(long taskId) {
        return Optional.ofNullable(saved.cards.get(taskId)).map(InMemoryCardStore::copyOf);
    }

    @Override
    public Card create(Card c, String reason) {
        if (c.taskId != null) throw new IllegalStateException("이미 만든 카드: " + c.taskId);
        Card created = copyOf(c);
        created.taskId = FIRST_ID + saved.cards.size();
        put(created);
        saved.createdAt.put(created.taskId, created.lastSignalAt);
        saved.history.add(new History(created.taskId, null, created.status, reason));
        return copyOf(created);
    }

    @Override
    public void save(Card c, String reasonOrNull) {
        Card before = Objects.requireNonNull(saved.cards.get(c.taskId), "만들지 않은 카드");
        put(copyOf(c));
        if (before.status != c.status || reasonOrNull != null) {
            saved.history.add(new History(c.taskId, before.status, c.status, reasonOrNull));
        }
    }

    private void put(Card card) {
        cardsOf(card.userId, card.repo.catalogId())
                .filter(other -> card.key != null && card.key.equals(other.key) && !other.taskId.equals(card.taskId))
                .findAny().ifPresent(other -> {
                    throw new IllegalStateException("열쇠 " + card.key + "가 겹침: " + other.taskId + ", " + card.taskId);
                });
        saved.cards.put(card.taskId, card);
    }

    @Override
    public SessionState session(long deviceId, String sessionId) {
        SessionState session = saved.sessions.get(new SessionKey(deviceId, sessionId));
        return session == null ? new SessionState(deviceId, sessionId) : copyOf(session);
    }

    @Override
    public void save(SessionState s) {
        saved.sessions.put(new SessionKey(s.deviceId, s.sessionId), copyOf(s));
    }

    @Override
    public List<SessionState> sessionsOf(long taskId) {
        return saved.sessions.values().stream().filter(s -> Objects.equals(s.taskId, taskId))
                .map(InMemoryCardStore::copyOf).toList();
    }

    @Override
    public Optional<LiveTask> symphonyTask(long taskId) {
        return Optional.ofNullable(symphonyTasks.get(taskId));
    }

    @Override
    public Optional<CardLine> linkedLine(long taskId, LineKey k) {
        return Optional.ofNullable(saved.linkedLines.get(new LinkedKey(taskId, k))).map(InMemoryCardStore::copyOf);
    }

    @Override
    public void saveLinkedLine(long taskId, CardLine line) {
        saved.linkedLines.put(new LinkedKey(taskId, line.key), copyOf(line));
    }

    @Override
    public int createdSince(String userId, OffsetDateTime from) {
        return (int) saved.createdAt.entrySet().stream()
                .filter(e -> saved.cards.get(e.getKey()).userId.equals(userId) && !e.getValue().isBefore(from))
                .count();
    }

    private static Card copyOf(Card card) {
        Card copy = copyFields(card, new Card(card.userId, card.repo));
        card.lines.forEach((key, line) -> copy.lines.put(key, copyOf(line)));
        return copy;
    }

    private static CardLine copyOf(CardLine line) {
        return copyFields(line, new CardLine(line.key));
    }

    private static SessionState copyOf(SessionState session) {
        SessionState copy = copyFields(session, new SessionState(session.deviceId, session.sessionId));
        copy.handled.putAll(session.handled);
        return copy;
    }

    /** 바꿀 수 있는 칸을 모두 옮긴다. 이름을 적지 않아 칸이 늘어도 빠지지 않는다. */
    private static <T> T copyFields(T from, T to) {
        try {
            for (Field field : from.getClass().getDeclaredFields()) {
                if ((field.getModifiers() & (Modifier.STATIC | Modifier.FINAL)) == 0) field.set(to, field.get(from));
            }
            return to;
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }
}
