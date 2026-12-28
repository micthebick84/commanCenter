package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.Task;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;

/** 사람이 지운 직접 작업의 기록 정리 — 열쇠를 풀고, 붙어 있던 세션이 그 일로 카드를 다시 만들지 않게 한다. */
@Component
@Profile("api")
@Transactional(propagation = Propagation.MANDATORY)
public class WorkRecordRemoval {

    private final JpaCardStore store;

    public WorkRecordRemoval(JpaCardStore store) {
        this.store = store;
    }

    /**
     * 부르기 전에 주인({@link WorkRecordLocks#lockOwnerOf})과 작업 행을 차례로 잠그고, 작업을 지운 것으로 표시해 둔다.
     * 삭제 이력도 부르는 쪽이 남긴다.
     */
    public void removeByUser(Task task, OffsetDateTime now) {
        store.findAny(task.getId()).ifPresent(card -> {
            CardActions.remove(card, store.sessionsOf(card.taskId), now).forEach(store::save);
            store.save(card, null);
        });
    }
}
