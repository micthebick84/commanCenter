package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.repository.WorkRecordRepository;
import com.hamonsoft.netismaker.service.GitLabProjectClient;
import com.hamonsoft.netismaker.workrecord.LandingChecker.Answer;
import com.hamonsoft.netismaker.workrecord.LandingState.Kind;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.io.ClassPathResource;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(OutputCaptureExtension.class)
class WorkRecordCompletionJobTest {

    private final WorkRecordCompletionService service = mock(WorkRecordCompletionService.class);
    private final GitLabProjectClient gitlab = mock(GitLabProjectClient.class);
    private WorkRecordCompletionJob job;

    private WorkRecordCompletionJob job(WorkRecordCompletionService service, boolean enabled, boolean jobEnabled,
                                        boolean gitlabConfigured) {
        when(gitlab.configured()).thenReturn(gitlabConfigured);
        job = new WorkRecordCompletionJob(service, gitlab, new WorkRecordProperties(enabled, jobEnabled));
        return job;
    }

    @AfterEach
    void stop() {
        if (job != null) job.shutdown();
    }

    private static boolean threadAlive() {
        return Thread.getAllStackTraces().keySet().stream()
                .anyMatch(t -> t.getName().equals(WorkRecordCompletionJob.THREAD_NAME) && t.isAlive());
    }

    @ParameterizedTest
    @CsvSource({
            "false, true,  true,  꺼짐(설정 off)",
            "true,  false, true,  꺼짐(설정 off)",
            "false, true,  false, 꺼짐(설정 off)",
            "true,  true,  false, 꺼짐(GitLab 미설정)"})
    void 꺼져_있으면_스레드를_만들지_않고_까닭을_한_줄_남긴다(boolean enabled, boolean jobEnabled, boolean gitlabConfigured,
                                              String state, CapturedOutput output) {
        job(service, enabled, jobEnabled, gitlabConfigured).start();

        assertThat(output.getOut().lines().filter(line -> line.contains("직접 작업"))).singleElement().asString()
                .endsWith("직접 작업 완료 판정: " + state);
        assertThat(threadAlive()).isFalse();
        verifyNoInteractions(service);
    }

    @Test
    void 켜져_있으면_기동하자마자_첫_회차를_돈다(CapturedOutput output) {
        when(service.dueCards(any())).thenReturn(List.of(1L));

        job(service, true, true, true).start();

        verify(service, timeout(5000)).checkOne(1L);
        assertThat(output.getOut().lines().filter(line -> line.contains("직접 작업"))).singleElement().asString()
                .endsWith("직접 작업 완료 판정: 켜짐");
    }

    @Test
    void 한_장이_예외여도_다음_장을_보고_로그에는_예외의_종류만_남긴다(CapturedOutput output) {
        when(service.dueCards(any())).thenReturn(List.of(1L, 2L, 3L));
        doThrow(new IllegalStateException("비밀이 든 제목")).when(service).checkOne(1L);
        doThrow(new NoClassDefFoundError("비밀이 든 이름")).when(service).checkOne(2L);

        job(service, true, true, true).round();

        verify(service).checkOne(3L);
        assertThat(output).contains("IllegalStateException", "NoClassDefFoundError").doesNotContain("비밀이 든");
    }

    /** 예외가 새면 scheduleWithFixedDelay가 다음 회차를 부르지 않는다. */
    @Test
    void 볼_카드를_읽지_못해도_예외가_새지_않는다(CapturedOutput output) {
        when(service.dueCards(any())).thenThrow(new IllegalStateException("비밀이 든 질의"));

        job(service, true, true, true).round();

        verify(service, never()).checkOne(anyLong());
        assertThat(output).contains("IllegalStateException").doesNotContain("비밀이 든");
    }

    @Test
    void 종료하면_5초_안에_멈추고_남은_카드는_보지_않는다() throws Exception {
        CountDownLatch checking = new CountDownLatch(1);
        when(service.dueCards(any())).thenReturn(List.of(1L, 2L));
        doAnswer(call -> {
            waitUntilInterrupted(checking);
            return null;
        }).when(service).checkOne(1L);
        job(service, true, true, true).start();
        assertThat(checking.await(5, TimeUnit.SECONDS)).isTrue();

        long start = System.nanoTime();
        job.shutdown();

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
        assertThat(threadAlive()).isFalse();
        verify(service, never()).checkOne(2L);
    }

    /** 끊긴 조회는 "묻지 못함"으로 돌아오기도 하고 예외로 나오기도 한다. 어느 쪽도 GitLab의 답이 아니다. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 종료로_끊긴_조회를_알_수_없음으로_적지_않는다(boolean thrown, CapturedOutput output) throws Exception {
        EntityManager em = mock(EntityManager.class);
        JpaCardStore store = mock(JpaCardStore.class);
        WorkRecordLocks locks = mock(WorkRecordLocks.class);
        WorkRecordRepository records = mock(WorkRecordRepository.class);
        LandingChecker checker = mock(LandingChecker.class);
        Card card = CardFixtures.implementingCard();
        LineKey line = new LineKey(1, "X", "fix/a");
        CardFixtures.committed(card, line, 10);
        when(store.find(anyLong())).thenReturn(Optional.of(card));
        CountDownLatch asking = new CountDownLatch(1);
        when(checker.ask(any(), any(), any())).thenAnswer(call -> {
            waitUntilInterrupted(asking);
            if (thrown) throw new IllegalStateException("끊김");
            return new Answer(Map.of(line, new LandingState(Kind.UNKNOWN, null, null)), "GitLab에 연결하지 못함");
        });
        WorkRecordCompletionService real = spy(new WorkRecordCompletionService(em, store, locks, records, checker,
                mock(PlatformTransactionManager.class)));
        doReturn(List.of(1L, 2L)).when(real).dueCards(any());
        job(real, true, true, true).start();
        assertThat(asking.await(5, TimeUnit.SECONDS)).isTrue();

        job.shutdown();

        assertThat(threadAlive()).isFalse();
        verifyNoInteractions(locks, records, em);
        verify(store, never()).find(2L);
        assertThat(output).contains("켜짐").doesNotContain("실패");
    }

    /** 조회가 하는 대로 — 끊기면 표시를 다시 세우고 돌아온다. */
    private static void waitUntilInterrupted(CountDownLatch started) {
        started.countDown();
        try {
            new CountDownLatch(1).await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void 판정_스위치는_따로_적지_않으면_켜져_있다() throws Exception {
        assertThat(new Binder(new MapConfigurationPropertySource(Map.of("app.work-record.enabled", "true")))
                .bind("app.work-record", WorkRecordProperties.class).get()).isEqualTo(new WorkRecordProperties(true, true));

        assertThat(fromYml(Map.of("WORK_RECORD_ENABLED", "true"))).isEqualTo(new WorkRecordProperties(true, true));
        assertThat(fromYml(Map.of("WORK_RECORD_ENABLED", "true", "WORK_RECORD_COMPLETION_JOB_ENABLED", "false")))
                .isEqualTo(new WorkRecordProperties(true, false));
    }

    private static WorkRecordProperties fromYml(Map<String, Object> env) throws Exception {
        MutablePropertySources sources = new MutablePropertySources();
        sources.addLast(new MapPropertySource("env", env));
        new YamlPropertySourceLoader().load("application.yml", new ClassPathResource("application.yml")).forEach(sources::addLast);
        return new Binder(ConfigurationPropertySources.from(sources), new PropertySourcesPlaceholdersResolver(sources))
                .bind("app.work-record", WorkRecordProperties.class).get();
    }
}
