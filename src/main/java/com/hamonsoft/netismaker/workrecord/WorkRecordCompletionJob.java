package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.service.GitLabProjectClient;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 직접 작업 카드가 끝났는지 1분마다 본다. GitLab이 느리면 한 장에 십수 초가 걸려,
 * API의 공유 스케줄러(스레드 하나) 대신 전용 스레드에서 돈다.
 */
@Component
@Profile("api")
public class WorkRecordCompletionJob {

    private static final Logger log = LoggerFactory.getLogger(WorkRecordCompletionJob.class);

    static final String THREAD_NAME = "work-record-completion";
    private static final long STOP_SECONDS = 5;

    private final WorkRecordCompletionService service;
    private final GitLabProjectClient gitlab;
    private final WorkRecordProperties props;
    /** 꺼져 있으면 null. */
    private volatile ScheduledExecutorService executor;

    public WorkRecordCompletionJob(WorkRecordCompletionService service, GitLabProjectClient gitlab, WorkRecordProperties props) {
        this.service = service;
        this.gitlab = gitlab;
        this.props = props;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        String off = !props.enabled() || !props.completionJobEnabled() ? "설정 off"
                : !gitlab.configured() ? "GitLab 미설정" : null;
        log.info("직접 작업 완료 판정: {}", off == null ? "켜짐" : "꺼짐(" + off + ")");
        if (off != null) return;
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, THREAD_NAME);
            t.setDaemon(true);
            return t;
        });
        executor.scheduleWithFixedDelay(this::round, 0, WorkRecordLimits.CHECK_EVERY.toMillis(), TimeUnit.MILLISECONDS);
    }

    void round() {
        try {
            for (long taskId : service.dueCards(OffsetDateTime.now())) {
                if (Thread.currentThread().isInterrupted()) return;
                check(taskId);
            }
        } catch (Throwable t) {
            // 예외가 새면 다음 회차가 영영 오지 않는다. 메시지에는 제목·브랜치가 섞일 수 있어 종류만 남긴다
            log.warn("직접 작업 완료 판정: 볼 카드 읽기 실패 ({})", t.getClass().getSimpleName());
        }
    }

    private void check(long taskId) {
        try {
            service.checkOne(taskId);
        } catch (Throwable t) {
            log.warn("직접 작업 완료 판정: 작업 {} 확인 실패 ({})", taskId, t.getClass().getSimpleName());
        }
    }

    /** 묻고 있던 조회를 끊고 기다린다. 끊긴 카드에는 아무것도 적지 않으므로 다음 기동 때 다시 본다. */
    @PreDestroy
    public void shutdown() {
        if (executor == null) return;
        executor.shutdownNow();
        try {
            executor.awaitTermination(STOP_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
