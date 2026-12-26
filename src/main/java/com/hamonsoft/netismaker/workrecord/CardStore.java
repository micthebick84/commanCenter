package com.hamonsoft.netismaker.workrecord;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 규칙이 쓰는 저장소. 돌려준 것은 사본이라 고친 뒤 저장해야 남고, 저장한 값은 다음 조회에 바로 보인다.
 * 카드와 세션은 부른 쪽이 연 한 트랜잭션 안에서 읽고 쓴다.
 */
public interface CardStore {

    /** 그 사용자의 그 레포에서 열려 있는 직접 작업 카드, id 순. */
    List<Card> openCards(String userId, long catalogId);

    /**
     * 그 줄을 마지막으로 적은 직접 작업 카드. 끝난 것과 지운 것도 본다.
     * id가 가장 큰 카드가 아니라 카드에 적힌 그 줄의 seq가 가장 큰 카드다(같으면 id가 큰 것).
     * 먼저 만든 인터뷰 카드가 나중 카드의 자리를 이어받으면 둘이 다르다.
     */
    Optional<Card> lastCardWithLine(String userId, long catalogId, LineKey k);

    /** 직접 작업 카드 한 장. 끝난 것과 지운 것도 준다. 보통 작업의 번호면 없다. */
    Optional<Card> find(long taskId);

    /**
     * 새 카드를 만들고 이력 첫 줄을 남긴다. 만든 시각은 카드의 lastSignalAt이다.
     *
     * @return taskId가 채워진 카드
     */
    Card create(Card c, String reason);

    /** 상태가 바뀌었거나 이유가 있으면 이력 한 줄을 남긴다. */
    void save(Card c, String reasonOrNull);

    /** 처음 보는 세션이면 빈 것. */
    SessionState session(long deviceId, String sessionId);

    void save(SessionState s);

    /** 그 작업에 붙어 있는 세션. 다른 PC의 것도 준다. */
    List<SessionState> sessionsOf(long taskId);

    /** 심포니가 맡은 보통 작업. 끝난 것과 지운 것도 준다. 직접 작업 카드의 번호면 없다. */
    Optional<LiveTask> symphonyTask(long taskId);

    /** 보통 작업에 이어 둔 줄. 그 작업이 끝나거나 지워진 뒤에도 준다. */
    Optional<CardLine> linkedLine(long taskId, LineKey k);

    void saveLinkedLine(long taskId, CardLine line);

    /** 그 시각부터 만든 직접 작업 카드의 수. 지운 것도 센다. */
    int createdSince(String userId, OffsetDateTime from);

    /** @param alive 지우지 않았고 끝나거나 취소되지도 않았다 */
    record LiveTask(long id, String ownerRepo, String gitUrl, boolean alive) {}
}
