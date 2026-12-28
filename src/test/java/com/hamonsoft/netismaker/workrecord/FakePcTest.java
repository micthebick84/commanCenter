package com.hamonsoft.netismaker.workrecord;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.hamonsoft.netismaker.workrecord.FakePc.Outbox;
import com.hamonsoft.netismaker.workrecord.FakePc.Signal;
import com.hamonsoft.netismaker.workrecord.wire.Snapshot.Item;
import com.hamonsoft.netismaker.workrecord.wire.Snapshot.LineSignal;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

import static java.util.stream.Collectors.collectingAndThen;
import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.mapping;
import static java.util.stream.Collectors.toList;
import static org.assertj.core.api.Assertions.assertThat;

/** 플러그인이 지킬 토막 규칙(계약 파일)을 하루 흐름 시험의 가짜 PC도 지키는지 본다. */
class FakePcTest {

    /** 계약의 시각은 분인데 초로 읽힌다. 서로 견주기만 하므로 그대로 둔다. */
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule());

    /** @param sent 그때까지 쌓인 토막을 모두 보냈다. 그 밖의 칸은 빈다 */
    record Event(OffsetDateTime at, String session, String signal, List<LineSignal> observed, boolean sent) {}

    record Case(String name, List<Event> events, List<Item> expectedItems) {}

    @TestFactory
    Stream<DynamicTest> 계약의_사례대로_토막을_나눈다() throws IOException {
        Path contract = Path.of("claude-plugin", "symphony-record", "contract", "outbox.json");
        List<Case> cases = JSON.readValue(contract.toFile(), new TypeReference<>() {});
        assertThat(cases).hasSizeGreaterThanOrEqualTo(10);
        return cases.stream().map(c -> DynamicTest.dynamicTest(c.name(), () -> {
            List<Item> sent = send(c.events());

            // 계약은 활동을 적지 않고, 순번은 크기 순서만 적는다
            assertThat(sent).usingRecursiveComparison().ignoringFieldsMatchingRegexes(".*(seq|activityAt)")
                    .isEqualTo(c.expectedItems());
            assertThat(itemRanks(sent)).as("토막 순번").isEqualTo(itemRanks(c.expectedItems()));
            assertThat(lineRanks(sent)).as("줄마다의 순번").isEqualTo(lineRanks(c.expectedItems()));
        }));
    }

    private static List<Item> send(List<Event> events) {
        Outbox outbox = new Outbox(null);
        List<Item> sent = new ArrayList<>();
        for (Event e : events) {
            if (e.sent()) {
                sent.addAll(outbox.drain());
            } else {
                Signal signal = Signal.valueOf(e.signal().toUpperCase(Locale.ROOT));
                outbox.add(e.at(), e.session(), signal, null, e.observed());
            }
        }
        return sent;
    }

    private static List<Integer> itemRanks(List<Item> items) {
        return ranks(items.stream().map(Item::seq).toList());
    }

    private static Map<String, List<Integer>> lineRanks(List<Item> items) {
        return items.stream().flatMap(item -> item.lines().stream())
                .collect(groupingBy(line -> line.checkout() + " " + line.branch(),
                        collectingAndThen(mapping(LineSignal::seq, toList()), FakePcTest::ranks)));
    }

    private static List<Integer> ranks(List<Long> seqs) {
        List<Long> sorted = seqs.stream().distinct().sorted().toList();
        return seqs.stream().map(sorted::indexOf).toList();
    }
}
