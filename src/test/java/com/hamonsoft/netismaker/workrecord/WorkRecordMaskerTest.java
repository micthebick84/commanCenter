package com.hamonsoft.netismaker.workrecord;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class WorkRecordMaskerTest {

    @TestFactory
    Stream<DynamicTest> 계약_파일대로_가리고_정리하고_자른다() throws IOException {
        JsonNode cases = new ObjectMapper().readTree(
                Path.of("claude-plugin", "symphony-record", "contract", "secret-mask.json").toFile());
        assertThat(cases.size()).isGreaterThan(40);
        return StreamSupport.stream(cases.spliterator(), false).map(c -> DynamicTest.dynamicTest(
                c.get("name").asText(), () -> assertThat(
                        WorkRecordMasker.clean(c.get("text").textValue(), c.get("max").intValue()))
                        .isEqualTo(c.get("expected").textValue())));
    }

    @TestFactory
    Stream<DynamicTest> 가린_글을_다시_가려도_그대로다() throws IOException {
        JsonNode cases = new ObjectMapper().readTree(
                Path.of("claude-plugin", "symphony-record", "contract", "secret-mask.json").toFile());
        return StreamSupport.stream(cases.spliterator(), false).map(c -> DynamicTest.dynamicTest(
                c.get("name").asText(), () -> {
                    int max = c.get("max").intValue();
                    String once = WorkRecordMasker.clean(c.get("text").textValue(), max);
                    assertThat(WorkRecordMasker.clean(once, max)).isEqualTo(once);
                }));
    }

    @Test
    void null은_null() {
        assertThat(WorkRecordMasker.clean(null, 200)).isNull();
    }

    @Test
    void 요청_본문만큼_긴_글도_되짚기가_폭발하지_않는다() {
        // 본문 상한 64KB — 각 무늬가 걸리다 마는 모양을 그만큼 반복한다
        String[] units = {"password=", "pwd=\"", "token   ", "secret:::::", "://a:", "://@@", "swr_", "sk-ant-",
                "암호 =\u3000", "api_key'"};
        for (String unit : units) {
            String repeated = unit.repeat(65_536 / unit.length());
            String spaced = unit + " ".repeat(65_536);
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
                WorkRecordMasker.clean(repeated, 300);
                WorkRecordMasker.clean(spaced, 300);
            }, unit);
        }
    }
}
