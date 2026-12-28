package com.hamonsoft.netismaker.repository;

import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.Query;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 직접 작업 카드(record_only)는 상태를 갖지만 워커·배포·종료가 다뤄서는 안 된다. 상태를 보는 조회가 새로 생기면
 * 직접 작업을 뺄지 보일지 여기서 정하게 한다 (설계 2026-12-26 §5.9).
 */
class TaskStatusQueryListTest {

    private static final Set<String> STATUS_QUERIES = Set.of(
            // 직접 작업을 뺀다
            "countActiveByRequester", "findActiveByBaseBranch", "findOpenByRepo", "findWorktreeActive",
            // 목록에 보인다
            "findByRequester", "findAllActive", "findClosed", "countClosedByRepo",
            // 배포 상태·배포 자료가 있어야 걸린다 — DB CHECK가 막는다
            "findDeployTargets", "findDeployReconcilable", "findRecentlyDeployedWithEnv", "findRecentlyDeployedWithInput",
            // 대기 상태가 될 수 없다
            "findClaimableForUpdateSkipLocked", "findClaimableAmong",
            // worker_id가 언제나 비어 있다
            "findInFlightClaimedForUpdateSkipLocked", "findInFlightClaimedByWorkerForUpdate");

    private static List<Method> abstractMethods() {
        return Arrays.stream(TaskRepository.class.getDeclaredMethods())
                .filter(m -> Modifier.isAbstract(m.getModifiers()))
                .toList();
    }

    @Test
    void every_abstract_method_has_a_written_query() {
        assertThat(abstractMethods()).isNotEmpty()
                .allSatisfy(m -> assertThat(m.getAnnotation(Query.class)).as(m.getName()).isNotNull());
    }

    @Test
    void the_queries_that_look_at_status_are_the_listed_ones() {
        Set<String> names = abstractMethods().stream()
                .filter(m -> m.isAnnotationPresent(Query.class)
                        && m.getAnnotation(Query.class).value().contains("status"))
                .map(Method::getName)
                .collect(Collectors.toSet());

        assertThat(names).containsExactlyInAnyOrderElementsOf(STATUS_QUERIES);
    }

    @Test
    void the_four_queries_that_drive_limits_and_protection_leave_direct_work_out() {
        for (String name : List.of("countActiveByRequester", "findActiveByBaseBranch", "findOpenByRepo",
                "findWorktreeActive")) {
            Method method = abstractMethods().stream().filter(m -> m.getName().equals(name)).findFirst().orElseThrow();

            assertThat(method.getAnnotation(Query.class).value()).as(name).contains("AND t.recordOnly = false");
        }
    }

    @Test
    void nothing_outside_the_task_repository_queries_the_task_table() throws IOException {
        Pattern taskQuery = Pattern.compile("(FROM Task|com\\.task)\\s");
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            List<String> offenders = files.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !p.getFileName().toString().equals("TaskRepository.java"))
                    .filter(p -> taskQuery.matcher(read(p)).find())
                    .map(p -> p.getFileName().toString())
                    .toList();

            assertThat(offenders).isEmpty();
        }
    }

    private static String read(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
