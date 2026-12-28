package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.entity.TitleSource;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/** 규칙 시험이 함께 쓰는 시각과 카드. */
final class CardFixtures {

    static final CardRepo REPO =
            new CardRepo(1, "알파", "group/alpha", "https://git.example.com/group/alpha.git", "main");

    private CardFixtures() {}

    /** 시험이 세는 분을 시각으로 바꾼다. */
    static OffsetDateTime at(int minute) {
        return OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC).plusMinutes(minute);
    }

    /** 기본 브랜치에서 고치기 시작한 카드. 줄은 시험이 적는다. */
    static Card implementingCard() {
        Card card = new Card("user1", REPO);
        card.key = "c:1:X";
        card.status = TaskStatus.IMPLEMENTING;
        card.title = "(알파) 직접 작업";
        card.titleSource = TitleSource.FALLBACK;
        card.lastSignalAt = at(0);
        return card;
    }

    static CardLine committed(Card card, LineKey key, int minute) {
        CardLine line = card.lines.computeIfAbsent(key, CardLine::new);
        line.ownSha = "c" + minute;
        line.ownAt = at(minute);
        line.dirty = false;
        return line;
    }

    static CardLine edited(Card card, LineKey key, int minute) {
        CardLine line = card.lines.computeIfAbsent(key, CardLine::new);
        line.editedAt = at(minute);
        line.dirty = true;
        return line;
    }
}
