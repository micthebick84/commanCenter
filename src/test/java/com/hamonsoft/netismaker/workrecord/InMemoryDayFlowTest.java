package com.hamonsoft.netismaker.workrecord;

import java.util.Map;

/** 하루 흐름을 메모리 저장소로 돌린다. 규칙만 본다. */
class InMemoryDayFlowTest extends DayFlowSuite {

    @Override
    Env env(String flow) {
        return new Env(new InMemoryCardStore(), "user1", CardFixtures.REPO, Map.of("A", 1L, "B", 2L));
    }
}
