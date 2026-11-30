package com.hamonsoft.netismaker.contract;

import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.core.util.Separators;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.hamonsoft.netismaker.dto.ClaudeCodeUsageEvent;
import com.hamonsoft.netismaker.dto.UsageSummaryResponse;
import com.hamonsoft.netismaker.dto.UsageSummaryResponse.CollectorStatus;
import com.hamonsoft.netismaker.dto.UsageTokens;
import com.hamonsoft.netismaker.service.TaskException;
import com.hamonsoft.netismaker.usage.ClaudeCodeUsageSanitizer;
import com.hamonsoft.netismaker.usage.ClaudeCodeUsageSanitizer.Sanitized;
import com.hamonsoft.netismaker.usage.ClaudeUsageReportRepository;
import com.hamonsoft.netismaker.usage.SubscriptionFeeShare;
import com.hamonsoft.netismaker.usage.SubscriptionFeeShare.FeeEntry;
import com.hamonsoft.netismaker.usage.SubscriptionFeeShare.FeeShare;
import com.hamonsoft.netismaker.usage.UsageAggRow;
import com.hamonsoft.netismaker.usage.UsageCostCalculator;
import com.hamonsoft.netismaker.usage.UsagePeriod;
import com.hamonsoft.netismaker.usage.UsagePeriodUnit;
import com.hamonsoft.netismaker.usage.UsagePriceBook;
import com.hamonsoft.netismaker.usage.UsageProperties;
import com.hamonsoft.netismaker.usage.UsageProperties.LongContext;
import com.hamonsoft.netismaker.usage.UsageProperties.ModelPrice;
import com.hamonsoft.netismaker.usage.UsageSubscriptionFeeService;
import com.hamonsoft.netismaker.usage.UsageSummaryAssembler;
import com.hamonsoft.netismaker.usage.UsageSummaryAssembler.Assembled;
import com.hamonsoft.netismaker.usage.UsageSummaryService;
import com.hamonsoft.netismaker.usage.UsageWindow;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;

import static com.hamonsoft.netismaker.usage.UsagePeriod.SEOUL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * usage-rs 순수 로직 사례 파일(usage-rs/contract/cases/*.json) - Rust 이식이 같은 입력으로 같은 결과를 내는지 보는 기준.
 * 모든 expected는 아래에서 실제 Java 코드를 불러 만든다(손으로 적은 기대값 없음). 입력은 가짜 값뿐이다.
 * 다시 쓰기: ./gradlew test --tests '*UsageRsCasesTest' -Dcontract.update=true --no-daemon
 *
 * 파일 모양: [{ "name", "input": {"fn": 함수 이름, ...}, "expected": ... }]. name은 파일 안에서 유일.
 * 규칙(소비자가 JSON만으로 다시 돌릴 수 있게):
 *  - 날짜는 "2026-11-15", 시각은 오프셋이 붙은 ISO("2026-11-15T10:00:00+09:00", UTC는 "Z"), 집계 행의 bucket은 서울 시각 "2026-11-02T00:00:00"(오프셋 없음).
 *    "지금"(now)은 항상 입력이다 - 시스템 시계·시간대에 기대는 사례는 없다. 시각 출력은 ISO_OFFSET_DATE_TIME(초 항상 표기, 서울 +09:00).
 *  - 소수(가격·비용·구독료)는 십진수 문자열이다. expected는 자바 BigDecimal.toPlainString()의 글자 그대로(자릿수 포함) - 입력 문자열의 자릿수도 계약이다.
 *  - 가격표(prices)는 values.json의 prices와 같은 모양으로 사례 입력에 들어 있다.
 *  - 오류는 {"error": {"status": HTTP 상태, "message": 메시지}}, TaskException이 아닌 예외는 {"error": {"exception": 단순 이름, "message"}}.
 *  - 눈에 안 보이는 글자(BOM·NBSP·유니코드 공백류)는 \\uXXXX로 적는다.
 */
class UsageRsCasesTest {

    static final int SANITIZE_COUNT = 54;
    static final int PERIOD_COUNT = 87;
    static final int COST_COUNT = 40;
    static final int FEE_SHARE_COUNT = 40;
    static final int ASSEMBLE_COUNT = 43;
    static final int CSV_COUNT = 30;
    static final int SUMMARY_COUNT = 27;

    private static final Path DIR = Path.of("usage-rs", "contract", "cases");
    private static final boolean UPDATE = Boolean.parseBoolean(System.getProperty("contract.update", "false"));
    private static final String HINT =
            "사례 파일이 Java와 다르다. 의도한 변경이면 Rust 쪽도 맞춘 뒤 다시 쓴다: "
                    + "./gradlew test --tests '*UsageRsCasesTest' -Dcontract.update=true --no-daemon";
    private static final DateTimeFormatter ISO_OFFSET = DateTimeFormatter.ISO_OFFSET_DATE_TIME;
    private static final DateTimeFormatter ISO_LOCAL = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private final ObjectMapper api = Jackson2ObjectMapperBuilder.json()
            .featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS)
            .build();

    // ================= case builder =================

    private final class Cases {
        final ArrayNode arr = api.createArrayNode();
        private final Set<String> names = new HashSet<>();

        Case add(String fn, String name) {
            String full = fn + "/" + name;
            assertThat(names.add(full)).as("중복 사례 이름: " + full).isTrue();
            ObjectNode node = arr.addObject();
            node.put("name", full);
            ObjectNode in = node.putObject("input");
            in.put("fn", fn);
            return new Case(node, in);
        }

        int size() {
            return arr.size();
        }
    }

    private final class Case {
        final ObjectNode node;
        final ObjectNode in;

        Case(ObjectNode node, ObjectNode in) {
            this.node = node;
            this.in = in;
        }

        Case str(String k, String v) {
            if (v == null) in.putNull(k);
            else in.put(k, v);
            return this;
        }

        Case bool(String k, boolean v) {
            in.put(k, v);
            return this;
        }

        Case node(String k, JsonNode v) {
            in.set(k, v);
            return this;
        }

        /** 실제 Java 코드를 불러 expected를 채운다. 예외는 오류 사례로 적는다. */
        void expect(Supplier<JsonNode> actual) {
            JsonNode out;
            try {
                out = actual.get();
            } catch (RuntimeException e) {
                out = api.createObjectNode().set("error", errorJson(e));
            }
            node.set("expected", out);
        }
    }

    /** TaskException은 HTTP 상태와 메시지, 그 밖의 예외는 단순 이름과 메시지. */
    private ObjectNode errorJson(RuntimeException e) {
        ObjectNode err = api.createObjectNode();
        if (e instanceof TaskException te) {
            err.put("status", te.getStatus().value());
        } else {
            err.put("exception", e.getClass().getSimpleName());
        }
        err.put("message", e.getMessage());
        return err;
    }

    /**
     * UsageSummaryAssembler의 CSV 날짜 서식은 기본 로케일을 따른다(ofPattern). 생성하는 쪽 JVM이 다른 달력·숫자(예 ja-JP-u-ca-japanese, th)면
     * 날짜가 달라지므로, 그런 기본값에서는 파일을 다시 쓰지 않고 여기서 실패한다. 로케일은 바꾸지 않는다(서식은 클래스 로드 때 정해져 시험에서 바꿔도 소용없다).
     */
    private static void assertPlainDefaultLocale() {
        assertThat(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:00").format(LocalDateTime.of(2026, 11, 5, 9, 0)))
                .as("기본 로케일 " + java.util.Locale.getDefault(java.util.Locale.Category.FORMAT) + " 에서 날짜가 ASCII ISO로 안 나온다 - -Duser.language=en 등으로 돌릴 것")
                .isEqualTo("2026-11-05 09:00");
    }

    private void check(String file, Cases cases, int count) throws IOException {
        assertPlainDefaultLocale();
        assertThat(cases.size()).as(file + " 사례 수").isEqualTo(count);
        Path p = DIR.resolve(file);
        String expected = render(cases.arr);
        if (UPDATE) {
            Files.createDirectories(p.getParent());
            Files.write(p, expected.getBytes(StandardCharsets.UTF_8));
        }
        assertThat(p).as(file + " 없음 - " + HINT).exists();
        String actual = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
        assertThat(actual).as(file + " 에 CR이 있다 - LF만 써야 한다").doesNotContain("\r");
        assertThat(actual).as(file + " - " + HINT).isEqualTo(expected);
    }

    /** 들여쓰기 2칸·LF·끝 줄바꿈. 눈에 안 보이는 글자는 \\uXXXX로 적는다. */
    private String render(JsonNode node) throws IOException {
        DefaultIndenter indenter = new DefaultIndenter("  ", "\n");
        DefaultPrettyPrinter printer = new DefaultPrettyPrinter()
                .withSeparators(Separators.createDefaultInstance().withObjectFieldValueSpacing(Separators.Spacing.AFTER))
                .withObjectIndenter(indenter).withArrayIndenter(indenter);
        String text = api.writer(printer).writeValueAsString(node) + "\n";
        StringBuilder out = new StringBuilder();
        for (char ch : text.toCharArray()) {
            if (invisible(ch)) {
                out.append(String.format("\\u%04x", (int) ch));
            } else {
                out.append(ch);
            }
        }
        return out.toString();
    }

    private static boolean invisible(char ch) {
        return ch == '\u00a0' || ch == '\u00ad' || ch == '\u0085' || ch == '\u1680' || ch == '\u180e'
                || (ch >= '\u2000' && ch <= '\u200f') || ch == '\u2028' || ch == '\u2029' || ch == '\u202f'
                || ch == '\u205f' || ch == '\u2060' || ch == '\u3000' || ch == '\ufeff';
    }

    // ================= shared inputs =================

    private static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    private static UsageTokens tk(long in, long out, long w5, long w1, long read) {
        return new UsageTokens(in, out, w5, w1, read);
    }

    private ObjectNode tokensJson(UsageTokens t) {
        return api.valueToTree(t);
    }

    private static String iso(ZonedDateTime t) {
        return t.toOffsetDateTime().format(ISO_OFFSET);
    }

    private static String iso(OffsetDateTime t) {
        return t == null ? null : t.format(ISO_OFFSET);
    }

    private static ZonedDateTime seoul(String isoOffset) {
        return OffsetDateTime.parse(isoOffset).atZoneSameInstant(SEOUL);
    }

    private static Clock clockAt(String isoOffset) {
        return Clock.fixed(OffsetDateTime.parse(isoOffset).toInstant(), ZoneOffset.UTC);
    }

    /** 실제 application.yml 가격표(Task 1과 같은 바인딩). */
    private static Map<String, ModelPrice> realPrices() throws IOException {
        return UsageRsContractTest.boundProperties(UsageRsContractTest.ymlSources()).prices();
    }

    private static ModelPrice price(String in, String out, String w5, String w1, String read, String fast, LongContext lc) {
        return new ModelPrice(d(in), d(out), d(w5), d(w1), d(read), fast == null ? null : d(fast), lc);
    }

    private static LongContext lc(Long threshold, String in, String out, String w5, String w1, String read) {
        return new LongContext(threshold, in == null ? null : d(in), out == null ? null : d(out),
                w5 == null ? null : d(w5), w1 == null ? null : d(w1), read == null ? null : d(read));
    }

    /**
     * 실제 yml에는 long-context가 없다 - 그래서 합성 가격표. 자릿수(5.00·0.50)는 일부러 다르게 적었다(계산 결과 자릿수가 입력 자릿수를 따른다).
     * opus-lc: 다섯 칸 모두 덮어쓰기 + fast 배수. sonnet-lc: 입력·출력만 덮어쓰기, fast 배수 없음.
     * haiku-lc: 다른 기준값(1,000,000)에 cacheRead만 덮어쓰기. nullthr-lc: 기준값 null(덮어쓰기는 절대 안 쓰인다).
     */
    private static Map<String, ModelPrice> syntheticPrices() {
        Map<String, ModelPrice> m = new TreeMap<>();
        m.put("claude-opus-lc", price("5.00", "25.00", "6.25", "10.00", "0.50", "2.0",
                lc(200_000L, "10.00", "37.50", "12.50", "20.00", "1.00")));
        m.put("claude-sonnet-lc", price("3.00", "15.00", "3.75", "6.00", "0.30", null,
                lc(200_000L, "6.00", "22.50", null, null, null)));
        m.put("claude-haiku-lc", price("1", "5", "1.25", "2", "0.1", "1.50",
                lc(1_000_000L, null, null, null, null, "0.05")));
        m.put("claude-nullthr-lc", price("2", "8", "2.5", "4", "0.2", null,
                lc(null, "99", null, null, null, null)));
        m.put("claude-flat", price("2.5", "12.5", "3.125", "5", "0.25", "3", null));
        return m;
    }

    private ObjectNode pricesJson(Map<String, ModelPrice> prices) {
        ObjectNode out = api.createObjectNode();
        new TreeMap<>(prices).forEach((model, p) -> UsageRsContractTest.price(out.putObject(model), p));
        return out;
    }

    private static UsagePriceBook book(Map<String, ModelPrice> prices) {
        return new UsagePriceBook(new UsageProperties(null, prices));
    }

    private JsonNode longs(List<Long> v) {
        ArrayNode a = api.createArrayNode();
        v.forEach(a::add);
        return a;
    }

    /** 집계 행 한 줄: 서울 시각 bucket·구분·모델·speed·초과 칸·토큰. */
    private record R(String bucket, String category, String model, String speed, List<Boolean> over, UsageTokens tokens) {}

    /** over는 책의 구간 기준값마다 promptTokens() > 기준값으로 채운다(실제 SQL이 내는 값). */
    private static R r(UsagePriceBook book, String bucket, String category, String model, String speed, UsageTokens t) {
        List<Boolean> over = book.thresholds().stream().map(th -> t.promptTokens() > th).toList();
        return new R(bucket, category, model, speed, over, t);
    }

    private static UsageAggRow row(R r) {
        return new UsageAggRow(LocalDateTime.parse(r.bucket()), r.category(), r.model(), r.speed(), r.over(), r.tokens());
    }

    private static List<UsageAggRow> rows(List<R> rs) {
        return rs.stream().map(UsageRsCasesTest::row).toList();
    }

    private ArrayNode rowsJson(List<R> rs) {
        ArrayNode a = api.createArrayNode();
        for (R r : rs) {
            ObjectNode o = a.addObject();
            o.put("bucket", ISO_LOCAL.format(LocalDateTime.parse(r.bucket())));
            o.put("category", r.category());
            o.put("model", r.model());
            if (r.speed() == null) o.putNull("speed");
            else o.put("speed", r.speed());
            ArrayNode over = o.putArray("over");
            r.over().forEach(over::add);
            o.set("tokens", tokensJson(r.tokens()));
        }
        return a;
    }

    private ArrayNode feesJson(List<FeeEntry> fees) {
        ArrayNode a = api.createArrayNode();
        for (FeeEntry f : fees) {
            a.addObject().put("effectiveFrom", f.effectiveFrom().toString()).put("monthlyFee", f.monthlyFee().toPlainString());
        }
        return a;
    }

    private static FeeEntry fee(String from, String monthly) {
        return new FeeEntry(LocalDate.parse(from), d(monthly));
    }

    private ObjectNode windowJson(UsageWindow w) {
        ObjectNode o = api.createObjectNode();
        o.put("from", iso(w.from()));
        o.put("to", iso(w.to()));
        o.put("empty", w.isEmpty());
        return o;
    }

    private static String plain(BigDecimal v) {
        return v == null ? null : v.toPlainString();
    }

    private static void putDecimal(ObjectNode o, String k, BigDecimal v) {
        if (v == null) o.putNull(k);
        else o.put(k, v.toPlainString());
    }

    // ================= sanitize =================

    private static final OffsetDateTime T0 = OffsetDateTime.of(2026, 11, 15, 10, 0, 0, 0, ZoneOffset.ofHours(9));

    private static ClaudeCodeUsageEvent ev(String key) {
        return new ClaudeCodeUsageEvent(key, T0, "SYMPHONY", "claude-opus-5-5", null, null, null, null, null, 1, 2, 3, 4, 5);
    }

    private static ClaudeCodeUsageEvent ev(String key, String category, String model) {
        return new ClaudeCodeUsageEvent(key, T0, category, model, null, null, null, null, null, 1, 2, 3, 4, 5);
    }

    private static ClaudeCodeUsageEvent ev(String key, OffsetDateTime at) {
        return new ClaudeCodeUsageEvent(key, at, "DIRECT", "claude-sonnet-5-5", null, null, null, null, null, 1, 2, 3, 4, 5);
    }

    private static ClaudeCodeUsageEvent ev(String key, long in, long out, long w5, long w1, long read) {
        return new ClaudeCodeUsageEvent(key, T0, "SYMPHONY", "claude-opus-5-5", null, null, null, null, null, in, out, w5, w1, read);
    }

    private static ClaudeCodeUsageEvent evText(String speed, String tier, String entrypoint, String session) {
        return new ClaudeCodeUsageEvent("key-text", T0, "SYMPHONY", "claude-opus-5-5", speed, tier, entrypoint, session, true, 1, 1, 1, 1, 1);
    }

    private void sanitizeCase(Cases c, String name, List<ClaudeCodeUsageEvent> events) {
        ArrayNode in = api.createArrayNode();
        if (events == null) {
            c.add("sanitize", name).node("events", api.nullNode()).expect(() -> sanitizeOut(null));
            return;
        }
        for (ClaudeCodeUsageEvent e : events) {
            in.add(e == null ? api.nullNode() : api.valueToTree(e));
        }
        c.add("sanitize", name).node("events", in).expect(() -> sanitizeOut(events));
    }

    private JsonNode sanitizeOut(List<ClaudeCodeUsageEvent> events) {
        Sanitized s = ClaudeCodeUsageSanitizer.sanitize(events);
        ObjectNode o = api.createObjectNode();
        ArrayNode arr = o.putArray("events");
        s.events().forEach(e -> arr.add(api.valueToTree(e)));
        o.put("skipped", s.skipped());
        o.put("lastEventAt", iso(s.lastEventAt()));
        return o;
    }

    @Test
    void sanitizeCases() throws Exception {
        Cases c = new Cases();
        String k200 = "k".repeat(200);
        String emoji = "\uD83D\uDE00";
        sanitizeCase(c, "empty-list", List.of());
        sanitizeCase(c, "null-list", null);
        sanitizeCase(c, "null-element", Arrays.asList(null, ev("a"), null));
        sanitizeCase(c, "key-null", List.of(ev(null, "SYMPHONY", "m")));
        sanitizeCase(c, "key-empty", List.of(ev("")));
        sanitizeCase(c, "key-spaces", List.of(ev("   ")));
        sanitizeCase(c, "key-unicode-whitespace-is-blank", List.of(ev("\u2003\u2003")));
        sanitizeCase(c, "key-nbsp-is-not-blank", List.of(ev("\u00a0")));
        sanitizeCase(c, "key-not-trimmed", List.of(ev(" a ")));
        sanitizeCase(c, "key-200-chars-kept", List.of(ev(k200)));
        sanitizeCase(c, "key-201-chars-skipped", List.of(ev(k200 + "k")));
        sanitizeCase(c, "key-100-emoji-is-200-utf16-units-kept", List.of(ev(emoji.repeat(100))));
        sanitizeCase(c, "key-101-emoji-is-202-utf16-units-skipped", List.of(ev(emoji.repeat(101))));
        sanitizeCase(c, "key-with-nul-skipped-not-fixed", List.of(ev("a\0b"), ev("ab")));
        sanitizeCase(c, "category-null", List.of(ev("a", null, "m")));
        sanitizeCase(c, "category-lowercase", List.of(ev("a", "symphony", "m")));
        sanitizeCase(c, "category-unknown", List.of(ev("a", "OTHER", "m")));
        sanitizeCase(c, "category-both-valid", List.of(ev("a", "DIRECT", "m"), ev("b", "SYMPHONY", "m")));
        sanitizeCase(c, "occurred-at-null", List.of(ev("a", (OffsetDateTime) null)));
        sanitizeCase(c, "model-null-is-unknown", List.of(ev("a", "DIRECT", null)));
        sanitizeCase(c, "model-empty-is-unknown", List.of(ev("a", "DIRECT", "")));
        sanitizeCase(c, "model-spaces-is-unknown", List.of(ev("a", "DIRECT", "   ")));
        sanitizeCase(c, "model-only-nul-is-unknown", List.of(ev("a", "DIRECT", "\0\0")));
        sanitizeCase(c, "model-nul-removed", List.of(ev("a", "DIRECT", "claude\0-opus")));
        sanitizeCase(c, "model-not-trimmed", List.of(ev("a", "DIRECT", " m ")));
        sanitizeCase(c, "model-100-chars-kept", List.of(ev("a", "DIRECT", "m".repeat(100))));
        sanitizeCase(c, "model-101-chars-cut-to-100", List.of(ev("a", "DIRECT", "m".repeat(101))));
        sanitizeCase(c, "model-51-emoji-cut-at-100-utf16-units", List.of(ev("a", "DIRECT", emoji.repeat(51))));
        sanitizeCase(c, "text-columns-null", List.of(evText(null, null, null, null)));
        sanitizeCase(c, "text-columns-empty-and-spaces-kept", List.of(evText("", "  ", "", " ")));
        sanitizeCase(c, "text-columns-cut-to-20-30-30-100",
                List.of(evText("s".repeat(21), "t".repeat(31), "e".repeat(31), "i".repeat(101))));
        sanitizeCase(c, "text-columns-at-limit-kept",
                List.of(evText("s".repeat(20), "t".repeat(30), "e".repeat(30), "i".repeat(100))));
        sanitizeCase(c, "text-columns-nul-removed-before-cut",
                List.of(evText("x".repeat(19) + "\0yyyy", "a\0b", "\0", "q\0".repeat(60))));
        sanitizeCase(c, "negative-tokens-become-zero",
                List.of(ev("a", -1, -2, -3, -4, -5), ev("b", Long.MIN_VALUE, 7, 0, -8, Long.MIN_VALUE)));
        sanitizeCase(c, "tokens-beyond-32-bits",
                List.of(ev("a", 3_000_000_000L, 5_000_000_000L, 4_294_967_296L, 9_000_000_000_000L, Long.MAX_VALUE)));
        sanitizeCase(c, "sidechain-null-false-true", List.of(
                new ClaudeCodeUsageEvent("a", T0, "DIRECT", "m", null, null, null, null, null, 1, 1, 1, 1, 1),
                new ClaudeCodeUsageEvent("b", T0, "DIRECT", "m", null, null, null, null, false, 1, 1, 1, 1, 1),
                new ClaudeCodeUsageEvent("c", T0, "DIRECT", "m", null, null, null, null, true, 1, 1, 1, 1, 1)));
        sanitizeCase(c, "same-key-three-merged-by-column-max", List.of(
                new ClaudeCodeUsageEvent("dup", T0, "SYMPHONY", "model-first", "fast", "standard", "cli", "s-1", true, 10, 50, 0, 7, 100),
                new ClaudeCodeUsageEvent("dup", T0.plusMinutes(5), "DIRECT", "model-second", null, null, null, null, false, 20, 40, 9, 3, 90),
                new ClaudeCodeUsageEvent("dup", T0.plusMinutes(9), "DIRECT", "model-third", null, null, null, null, false, 5, 60, 1, 8, 200)));
        sanitizeCase(c, "same-key-skipped-first-does-not-merge", List.of(
                ev("dup", "OTHER", "bad"), ev("dup", 4, 4, 4, 4, 4)));
        sanitizeCase(c, "same-key-first-model-unknown-wins", List.of(
                ev("dup", "DIRECT", ""), ev("dup", "DIRECT", "claude-opus-5-5")));
        sanitizeCase(c, "same-key-negative-and-positive", List.of(
                ev("dup", -5, 3, 0, 0, 0), ev("dup", 2, -9, 0, 0, 0)));
        sanitizeCase(c, "sorted-by-key-utf16-order", List.of(
                ev("b"), ev("a"), ev("B"), ev("A"), ev("a-1"), ev("a_"), ev("10"), ev("9")));
        sanitizeCase(c, "sort-order-supplementary-before-fullwidth-tilde-in-utf16", List.of(
                ev("k-\uFF5E"), ev("k-" + emoji), ev("k-z"), ev("k-\u00e9")));
        sanitizeCase(c, "last-event-latest-instant", List.of(
                ev("a", OffsetDateTime.of(2026, 11, 15, 1, 0, 0, 0, ZoneOffset.UTC)),
                ev("b", OffsetDateTime.of(2026, 11, 15, 9, 0, 0, 0, ZoneOffset.ofHours(9)).plusHours(2)),
                ev("c", OffsetDateTime.of(2026, 11, 15, 1, 30, 0, 0, ZoneOffset.UTC))));
        sanitizeCase(c, "last-event-tie-keeps-first-by-key-and-its-offset", List.of(
                ev("b", OffsetDateTime.of(2026, 11, 15, 12, 0, 0, 0, ZoneOffset.ofHours(9))),
                ev("a", OffsetDateTime.of(2026, 11, 15, 3, 0, 0, 0, ZoneOffset.UTC))));
        sanitizeCase(c, "last-event-ignores-skipped-event", List.of(
                ev("a", OffsetDateTime.of(2026, 11, 15, 1, 0, 0, 0, ZoneOffset.UTC)),
                ev("   ", OffsetDateTime.of(2026, 12, 25, 1, 0, 0, 0, ZoneOffset.UTC))));
        sanitizeCase(c, "last-event-nanosecond-precision", List.of(
                ev("a", OffsetDateTime.of(2026, 11, 15, 1, 2, 3, 123_456_789, ZoneOffset.UTC)),
                ev("b", OffsetDateTime.of(2026, 11, 15, 1, 2, 3, 123_456_788, ZoneOffset.UTC))));
        sanitizeCase(c, "merged-event-keeps-first-occurred-at", List.of(
                ev("dup", OffsetDateTime.of(2026, 11, 15, 1, 0, 0, 0, ZoneOffset.UTC)),
                ev("dup", OffsetDateTime.of(2026, 11, 16, 1, 0, 0, 0, ZoneOffset.UTC))));
        sanitizeCase(c, "all-skipped", List.of(ev(""), ev("a", "x", "m"), ev("   ")));
        sanitizeCase(c, "mixed-valid-and-invalid-counts", List.of(
                ev("ok-1"), ev(""), ev("ok-2"), ev("bad-cat", "x", "m"), ev("ok-1")));
        // ---- machine(): 요청 단위 PC 이름은 NUL만 지운다(비어 있음·길이는 요청 검증이 맡는다)
        String[][] machines = {{"plain", "test-pc"}, {"nul-in-middle", "test\0-pc"}, {"only-nul-becomes-empty", "\0\0"},
                {"null-stays-null", null}, {"spaces-and-case-kept", " Test-PC "}};
        for (String[] m : machines) {
            c.add("machine", m[0]).str("raw", m[1]).expect(() -> {
                String out = ClaudeCodeUsageSanitizer.machine(m[1]);
                return out == null ? api.nullNode() : TextNode.valueOf(out);
            });
        }
        check("sanitize.json", c, SANITIZE_COUNT);
    }

    // ================= period =================

    private JsonNode periodShape(UsagePeriod p) {
        ObjectNode o = api.createObjectNode();
        o.put("start", p.start().toString());
        o.put("endExclusive", p.endExclusive().toString());
        o.put("startAt", iso(p.startAt()));
        o.put("endAt", iso(p.endAt()));
        return o;
    }

    private static UsagePeriod period(String unit, String date) {
        return UsagePeriod.containing(UsagePeriodUnit.parse(unit), LocalDate.parse(date));
    }

    @Test
    void periodCases() throws Exception {
        Cases c = new Cases();
        // ---- containing: 단위 3 x 날짜 6 (월 중간·일요일 / 월 말 31일·연말 / 2월 / 윤년 2월 29일 / 월요일 / 연초)
        for (String unit : List.of("day", "week", "month")) {
            for (String date : List.of("2026-11-15", "2026-12-31", "2026-02-14", "2028-02-29", "2026-11-09", "2027-01-01")) {
                c.add("containing", unit + "/" + date).str("unit", unit).str("date", date).expect(() -> {
                    UsagePeriod p = period(unit, date);
                    ObjectNode o = (ObjectNode) periodShape(p);
                    o.set("previous", periodShape(p.previous()));
                    ArrayNode buckets = o.putArray("buckets");
                    p.buckets().forEach(b -> buckets.add(iso(b)));
                    o.put("bucketCount", p.buckets().size());
                    return o;
                });
            }
        }
        // ---- inProgress: 시작 정각은 안, 끝 정각은 밖, 1나노 차이, UTC 표기
        String[][] progress = {
                {"month", "2026-11-15", "2026-11-01T00:00:00+09:00"},
                {"month", "2026-11-15", "2026-10-31T23:59:59.999999999+09:00"},
                {"month", "2026-11-15", "2026-11-30T23:59:59.999999999+09:00"},
                {"month", "2026-11-15", "2026-12-01T00:00:00+09:00"},
                {"month", "2026-11-15", "2026-10-31T15:00:00Z"},
                {"month", "2026-11-15", "2026-11-30T15:00:00Z"},
                {"week", "2026-11-15", "2026-11-09T00:00:00+09:00"},
                {"week", "2026-11-15", "2026-11-16T00:00:00+09:00"},
                {"day", "2026-11-15", "2026-11-15T23:59:59+09:00"},
                {"day", "2026-11-15", "2026-11-16T00:00:00+09:00"},
        };
        for (String[] p : progress) {
            c.add("inProgress", p[0] + "/" + p[1] + "/" + p[2]).str("unit", p[0]).str("date", p[1]).str("now", p[2]).expect(
                    () -> api.getNodeFactory().booleanNode(period(p[0], p[1]).inProgress(seoul(p[2]))));
        }
        // ---- fullWindow: 세기 시작일로 잘림·완전히 앞·같은 날
        String[][] full = {
                {"month", "2026-10-15", "2026-10-01"},
                {"month", "2026-10-15", "2026-10-10"},
                {"month", "2026-10-15", "2026-10-31"},
                {"month", "2026-10-15", "2026-11-01"},
                {"month", "2026-09-15", "2026-10-01"},
                {"week", "2026-10-07", "2026-10-07"},
                {"week", "2026-10-07", "2026-10-12"},
                {"week", "2026-10-07", "2026-10-13"},
                {"day", "2026-09-30", "2026-10-01"},
                {"day", "2026-10-01", "2026-10-01"},
                {"day", "2026-10-01", "2026-10-02"},
        };
        for (String[] p : full) {
            c.add("fullWindow", p[0] + "/" + p[1] + "/countFrom-" + p[2]).str("unit", p[0]).str("date", p[1]).str("countFrom", p[2])
                    .expect(() -> windowJson(period(p[0], p[1]).fullWindow(LocalDate.parse(p[2]))));
        }
        // ---- elapsedWindow: 지금까지 / 지난 기간 / 아직 안 온 기간 / 시작 정각 / 세기 시작일에 잘림
        String[][] elapsed = {
                {"month", "2026-11-15", "2026-10-01", "2026-11-15T12:00:00+09:00"},
                {"month", "2026-11-15", "2026-10-01", "2026-11-01T00:00:00+09:00"},
                {"month", "2026-11-15", "2026-10-01", "2026-10-20T00:00:00+09:00"},
                {"month", "2026-11-15", "2026-10-01", "2027-01-01T00:00:00+09:00"},
                {"month", "2026-11-15", "2026-11-10", "2026-11-15T12:00:00+09:00"},
                {"month", "2026-11-15", "2026-11-20", "2026-11-15T12:00:00+09:00"},
                {"month", "2026-11-15", "2026-10-01", "2026-11-15T03:00:00.123456789Z"},
                {"week", "2026-11-15", "2026-10-01", "2026-11-12T08:30:00+09:00"},
                {"day", "2026-11-15", "2026-10-01", "2026-11-15T00:00:00+09:00"},
                {"day", "2026-11-15", "2026-10-01", "2026-11-15T23:30:00+09:00"},
        };
        for (String[] p : elapsed) {
            c.add("elapsedWindow", p[0] + "/" + p[1] + "/countFrom-" + p[2] + "/now-" + p[3]).str("unit", p[0]).str("date", p[1])
                    .str("countFrom", p[2]).str("now", p[3])
                    .expect(() -> windowJson(period(p[0], p[1]).elapsedWindow(LocalDate.parse(p[2]), seoul(p[3]))));
        }
        // ---- previousComparable: 같은 경과 길이·직전 기간 끝에서 잘림(31일 3월 → 2월)·끝난 기간·미래 기간·세기 시작일에 잘림·빈 창
        String[][] prev = {
                {"month", "2026-11-15", "2026-01-01", "2026-11-15T12:00:00+09:00"},
                {"month", "2026-03-31", "2026-01-01", "2026-03-31T12:00:00+09:00"},
                {"month", "2026-03-31", "2026-01-01", "2026-03-28T00:00:00+09:00"},
                {"month", "2026-03-31", "2026-01-01", "2026-03-29T00:00:00+09:00"},
                {"month", "2028-03-31", "2026-01-01", "2028-03-30T00:00:00+09:00"},
                {"month", "2026-12-15", "2026-01-01", "2027-01-01T00:00:00+09:00"},
                {"month", "2026-11-15", "2026-01-01", "2026-12-20T00:00:00+09:00"},
                {"month", "2026-11-15", "2026-01-01", "2026-10-02T00:00:00+09:00"},
                {"month", "2026-11-15", "2026-01-01", "2026-11-01T00:00:00+09:00"},
                {"month", "2026-11-15", "2026-10-10", "2026-11-15T12:00:00+09:00"},
                {"month", "2026-11-15", "2026-11-01", "2026-11-15T12:00:00+09:00"},
                {"month", "2026-11-15", "2026-10-25", "2026-11-03T12:00:00+09:00"},
                {"week", "2026-11-15", "2026-01-01", "2026-11-12T08:30:00+09:00"},
                {"week", "2026-10-07", "2026-10-01", "2026-10-07T12:00:00+09:00"},
                {"day", "2026-11-15", "2026-01-01", "2026-11-15T13:45:30.5+09:00"},
                {"day", "2026-10-01", "2026-10-01", "2026-10-01T13:45:30+09:00"},
        };
        for (String[] p : prev) {
            c.add("previousComparable", p[0] + "/" + p[1] + "/countFrom-" + p[2] + "/now-" + p[3]).str("unit", p[0]).str("date", p[1])
                    .str("countFrom", p[2]).str("now", p[3])
                    .expect(() -> windowJson(period(p[0], p[1]).previousComparable(LocalDate.parse(p[2]), seoul(p[3]))));
        }
        // ---- parse: 단위
        for (String raw : Arrays.asList("day", "week", "month", null, "year", "Month", "", " day", "DAY")) {
            c.add("parseUnit", raw == null ? "null" : "'" + raw + "'").str("raw", raw).expect(() -> {
                UsagePeriodUnit u = UsagePeriodUnit.parse(raw);
                ObjectNode o = api.createObjectNode();
                o.put("wire", u.wire());
                o.put("bucketUnit", u.bucketUnit());
                return o;
            });
        }
        // ---- parse: 날짜 ("지금"은 입력)
        String now = "2026-11-15T23:30:00+09:00";
        String nowUtc = "2026-11-15T16:30:00Z";
        for (String[] raw : new String[][] {
                {"2026-11-05", now}, {" 2026-11-05 ", now}, {null, now}, {"", now}, {"   ", now}, {null, nowUtc},
                {"2026-13-01", now}, {"2026-02-30", now}, {"2026-1-5", now}, {"2026/11/05", now}, {"abc", now},
                {"2028-02-29", now}, {"2026-02-29", now}}) {
            c.add("parseDate", (raw[0] == null ? "null" : "'" + raw[0] + "'") + "/now-" + raw[1]).str("raw", raw[0]).str("now", raw[1])
                    .expect(() -> api.getNodeFactory().textNode(UsagePeriod.parseDate(raw[0], clockAt(raw[1])).toString()));
        }
        check("period.json", c, PERIOD_COUNT);
    }

    // ================= cost =================

    private void costCase(Cases c, String name, Map<String, ModelPrice> prices, String model, boolean fast, boolean longContext, UsageTokens t) {
        c.add("cost", name).node("prices", pricesJson(prices)).str("model", model).bool("fast", fast).bool("longContext", longContext)
                .node("tokens", tokensJson(t)).expect(() -> {
                    UsagePriceBook book = book(prices);
                    ObjectNode o = api.createObjectNode();
                    Optional<String> key = book.resolveKey(model);
                    if (key.isEmpty()) {
                        o.putNull("key");
                        o.putNull("cost");
                    } else {
                        o.put("key", key.get());
                        putDecimal(o, "cost", UsageCostCalculator.cost(book.price(key.get()), t, fast, longContext));
                    }
                    return o;
                });
    }

    @Test
    void costCases() throws Exception {
        Cases c = new Cases();
        Map<String, ModelPrice> real = realPrices();
        Map<String, ModelPrice> syn = syntheticPrices();
        UsageTokens mix = tk(1_200_000, 340_000, 50_000, 7_000, 9_000_000);
        // 실제 가격표
        costCase(c, "real/opus-5-5-basic", real, "claude-opus-5-5", false, false, mix);
        costCase(c, "real/sonnet-5-5-basic", real, "claude-sonnet-5-5", false, false, mix);
        costCase(c, "real/haiku-basic", real, "claude-haiku-4-5", false, false, mix);
        costCase(c, "real/zero-tokens", real, "claude-opus-5-5", false, false, tk(0, 0, 0, 0, 0));
        costCase(c, "real/one-token-each-column", real, "claude-sonnet-5", false, false, tk(1, 1, 1, 1, 1));
        costCase(c, "real/tokens-beyond-32-bits", real, "claude-opus-5", false, false, tk(5_000_000_000L, 3_000_000_000L, 4_294_967_296L, 1, 20_000_000_000L));
        costCase(c, "real/fast-with-multiplier", real, "claude-opus-5-5", true, false, mix);
        costCase(c, "real/fast-without-multiplier-is-null", real, "claude-sonnet-5-5", true, false, mix);
        costCase(c, "real/fast-without-multiplier-zero-tokens-is-null", real, "claude-sonnet-5-5", true, false, tk(0, 0, 0, 0, 0));
        costCase(c, "real/long-context-flag-ignored-without-override", real, "claude-opus-5-5", false, true, mix);
        costCase(c, "real/date-suffix-key", real, "claude-opus-5-5-20261001", false, false, mix);
        costCase(c, "real/date-suffix-on-short-key", real, "claude-opus-5-20261001", false, false, mix);
        costCase(c, "real/date-suffix-fast", real, "claude-opus-5-5-20261001", true, false, mix);
        costCase(c, "real/exact-key-wins-over-stripping", real, "claude-sonnet-5", false, false, mix);
        costCase(c, "real/suffix-seven-digits-is-unknown", real, "claude-opus-5-5-2026100", true, false, mix);
        costCase(c, "real/suffix-nine-digits-is-unknown", real, "claude-opus-5-5-202610011", false, false, mix);
        costCase(c, "real/suffix-only-stripped-once", real, "claude-opus-5-5-20261001-20261002", false, false, mix);
        costCase(c, "real/unknown-model", real, "claude-unknown-model", false, false, mix);
        costCase(c, "real/unknown-model-fast", real, "claude-unknown-model", true, false, mix);
        costCase(c, "real/unknown-literal", real, "unknown", false, false, mix);
        costCase(c, "real/synthetic-literal", real, "<synthetic>", false, false, mix);
        costCase(c, "real/null-model", real, null, false, false, mix);
        costCase(c, "real/case-sensitive-key", real, "Claude-Opus-5-5", false, false, mix);
        // 합성 가격표(장문 단가)
        costCase(c, "synthetic/opus-lc-below-threshold", syn, "claude-opus-lc", false, false, mix);
        costCase(c, "synthetic/opus-lc-above-threshold-all-overrides", syn, "claude-opus-lc", false, true, mix);
        costCase(c, "synthetic/opus-lc-above-threshold-fast", syn, "claude-opus-lc", true, true, mix);
        costCase(c, "synthetic/opus-lc-below-threshold-fast", syn, "claude-opus-lc", true, false, mix);
        costCase(c, "synthetic/sonnet-lc-partial-overrides", syn, "claude-sonnet-lc", false, true, mix);
        costCase(c, "synthetic/sonnet-lc-partial-below", syn, "claude-sonnet-lc", false, false, mix);
        costCase(c, "synthetic/sonnet-lc-fast-without-multiplier-is-null", syn, "claude-sonnet-lc", true, true, mix);
        costCase(c, "synthetic/haiku-lc-only-cache-read-override", syn, "claude-haiku-lc", false, true, mix);
        costCase(c, "synthetic/haiku-lc-fast-multiplier-scale", syn, "claude-haiku-lc", true, true, mix);
        costCase(c, "synthetic/nullthr-lc-override-applied-when-flag-set", syn, "claude-nullthr-lc", false, true, mix);
        costCase(c, "synthetic/flat-long-context-flag-no-override", syn, "claude-flat", false, true, mix);
        costCase(c, "synthetic/flat-fast", syn, "claude-flat", true, false, mix);
        costCase(c, "synthetic/opus-lc-date-suffix-above", syn, "claude-opus-lc-20261105", false, true, mix);
        costCase(c, "synthetic/opus-lc-tiny-tokens-scale", syn, "claude-opus-lc", false, false, tk(1, 0, 0, 0, 1));
        costCase(c, "synthetic/opus-lc-zero-tokens-scale", syn, "claude-opus-lc", false, false, tk(0, 0, 0, 0, 0));
        costCase(c, "synthetic/opus-lc-huge-tokens", syn, "claude-opus-lc", true, true, tk(5_000_000_000L, 4_000_000_000L, 3_000_000_000L, 2_000_000_000L, 90_000_000_000L));
        costCase(c, "synthetic/unknown-model", syn, "claude-unknown-model", false, true, mix);
        check("cost.json", c, COST_COUNT);
    }

    // ================= fee-share =================

    private void feeCase(Cases c, String name, List<FeeEntry> fees, String from, String to) {
        c.add("feeShare", name).node("fees", feesJson(fees)).str("from", from).str("to", to).expect(() -> {
            FeeShare s = SubscriptionFeeShare.between(fees, new UsageWindow(seoul(from), seoul(to)));
            ObjectNode o = api.createObjectNode();
            putDecimal(o, "share", s.share());
            o.put("missingDays", s.missingDays());
            o.put("anyFee", s.anyFee());
            return o;
        });
    }

    @Test
    void feeShareCases() throws Exception {
        Cases c = new Cases();
        String nov1 = "2026-11-01T00:00:00+09:00";
        String dec1 = "2026-12-01T00:00:00+09:00";
        List<FeeEntry> f200 = List.of(fee("2026-10-01", "200.00"));
        feeCase(c, "no-fees-full-month", List.of(), nov1, dec1);
        feeCase(c, "no-fees-empty-window", List.of(), nov1, nov1);
        feeCase(c, "fee-whole-window-30-day-month-rounding-artifact", f200, nov1, dec1);
        feeCase(c, "fee-whole-window-31-day-month", f200, "2026-12-01T00:00:00+09:00", "2027-01-01T00:00:00+09:00");
        feeCase(c, "fee-whole-window-february-28", f200, "2026-02-01T00:00:00+09:00", "2026-03-01T00:00:00+09:00");
        feeCase(c, "fee-whole-window-leap-february-29", List.of(fee("2028-01-01", "200.00")), "2028-02-01T00:00:00+09:00", "2028-03-01T00:00:00+09:00");
        feeCase(c, "fee-does-not-divide-evenly-hundred-over-31", List.of(fee("2026-12-01", "100.00")), "2026-12-01T00:00:00+09:00", "2026-12-04T00:00:00+09:00");
        feeCase(c, "fee-does-not-divide-evenly-seven-over-30-half-up", List.of(fee("2026-11-01", "7")), "2026-11-01T00:00:00+09:00", "2026-11-02T00:00:00+09:00");
        feeCase(c, "fee-three-decimals-half-up-tie", List.of(fee("2026-11-01", "199.995")), "2026-11-03T00:00:00+09:00", "2026-11-04T00:00:00+09:00");
        feeCase(c, "fee-large-amount", List.of(fee("2026-11-01", "1234567.89")), nov1, "2026-11-08T00:00:00+09:00");
        feeCase(c, "fee-zero-amount", List.of(fee("2026-11-01", "0.00")), nov1, dec1);
        feeCase(c, "fee-change-in-middle-of-window", List.of(fee("2026-10-01", "200.00"), fee("2026-11-16", "300.00")), nov1, dec1);
        feeCase(c, "fee-change-effective-on-first-day-of-window", List.of(fee("2026-10-01", "200.00"), fee("2026-11-01", "300.00")), nov1, dec1);
        feeCase(c, "fee-change-takes-effect-mid-day-window-boundary", List.of(fee("2026-10-01", "200.00"), fee("2026-11-10", "310.00")),
                "2026-11-09T12:00:00+09:00", "2026-11-10T12:00:00+09:00");
        feeCase(c, "fee-entries-in-reverse-order", List.of(fee("2026-11-16", "300.00"), fee("2026-10-01", "200.00")), nov1, dec1);
        feeCase(c, "fee-entries-shuffled-three", List.of(fee("2026-11-10", "250.00"), fee("2026-11-20", "400.00"), fee("2026-10-01", "100.00")), nov1, dec1);
        feeCase(c, "fee-same-effective-date-first-listed-wins", List.of(fee("2026-11-01", "111.00"), fee("2026-11-01", "999.00")), nov1, "2026-11-04T00:00:00+09:00");
        feeCase(c, "fee-starts-mid-window-missing-days", List.of(fee("2026-11-10", "200.00")), "2026-11-05T00:00:00+09:00", "2026-11-15T00:00:00+09:00");
        feeCase(c, "fee-starts-after-window-all-missing", List.of(fee("2026-12-15", "200.00")), nov1, dec1);
        feeCase(c, "fee-starts-on-last-day-of-window", List.of(fee("2026-11-30", "200.00")), nov1, dec1);
        feeCase(c, "fee-starts-day-after-window-end-midnight", List.of(fee("2026-12-01", "200.00")), nov1, dec1);
        feeCase(c, "part-of-one-day-hours-minutes", f200, "2026-11-15T09:30:00+09:00", "2026-11-15T17:45:00+09:00");
        feeCase(c, "part-of-one-day-down-to-nanoseconds", f200, "2026-11-15T09:30:15.123456789+09:00", "2026-11-15T17:45:00.000000001+09:00");
        feeCase(c, "part-of-one-day-one-nanosecond", f200, "2026-11-15T00:00:00+09:00", "2026-11-15T00:00:00.000000001+09:00");
        feeCase(c, "part-of-one-day-last-nanosecond", f200, "2026-11-15T23:59:59.999999999+09:00", "2026-11-16T00:00:00+09:00");
        feeCase(c, "part-of-one-day-no-fee-is-missing", List.of(fee("2026-11-20", "200.00")), "2026-11-15T09:30:00+09:00", "2026-11-15T10:30:00+09:00");
        feeCase(c, "window-ends-at-midnight-excludes-next-day", f200, "2026-11-14T12:00:00+09:00", "2026-11-16T00:00:00+09:00");
        feeCase(c, "window-ends-one-nano-past-midnight-includes-next-day", f200, "2026-11-14T12:00:00+09:00", "2026-11-16T00:00:00.000000001+09:00");
        feeCase(c, "window-in-utc-notation", f200, "2026-11-14T15:00:00Z", "2026-11-15T15:00:00Z");
        feeCase(c, "window-in-utc-notation-crossing-seoul-midnight", f200, "2026-11-14T14:00:00Z", "2026-11-14T16:00:00Z");
        feeCase(c, "window-spans-month-boundary-31-then-28", List.of(fee("2026-01-01", "310.00")), "2026-01-31T00:00:00+09:00", "2026-02-02T00:00:00+09:00");
        feeCase(c, "window-spans-month-boundary-fee-change-on-first", List.of(fee("2026-01-01", "310.00"), fee("2026-02-01", "280.00")), "2026-01-30T12:00:00+09:00", "2026-02-02T12:00:00+09:00");
        feeCase(c, "window-spans-year-boundary", List.of(fee("2026-01-01", "93.00")), "2026-12-30T00:00:00+09:00", "2027-01-02T00:00:00+09:00");
        feeCase(c, "window-spans-year-boundary-fee-from-new-year", List.of(fee("2027-01-01", "93.00")), "2026-12-30T00:00:00+09:00", "2027-01-02T00:00:00+09:00");
        feeCase(c, "window-week", f200, "2026-11-09T00:00:00+09:00", "2026-11-16T00:00:00+09:00");
        feeCase(c, "window-day", f200, "2026-11-09T00:00:00+09:00", "2026-11-10T00:00:00+09:00");
        feeCase(c, "empty-window-from-equals-to-with-fee", f200, "2026-11-09T05:00:00+09:00", "2026-11-09T05:00:00+09:00");
        feeCase(c, "empty-window-from-after-to-with-fee", f200, "2026-11-10T00:00:00+09:00", "2026-11-09T00:00:00+09:00");
        feeCase(c, "empty-window-with-future-fee-only", List.of(fee("2027-01-01", "200.00")), "2026-11-10T00:00:00+09:00", "2026-11-09T00:00:00+09:00");
        feeCase(c, "long-window-many-months-changing-fees",
                List.of(fee("2026-10-01", "200.00"), fee("2026-11-15", "220.50"), fee("2027-01-10", "199.99")),
                "2026-10-01T00:00:00+09:00", "2027-02-01T00:00:00+09:00");
        check("fee-share.json", c, FEE_SHARE_COUNT);
    }

    // ================= assemble =================

    private ObjectNode assembleOut(List<R> rs, UsagePriceBook book, String seriesUnit, String seriesDate) {
        List<Long> thresholds = book.thresholds();
        Assembled a = UsageSummaryAssembler.assemble(rows(rs), book, thresholds);
        ObjectNode o = api.createObjectNode();
        o.set("thresholds", longs(thresholds));
        o.set("tokens", tokensJson(a.tokens()));
        putDecimal(o, "cost", a.cost());
        ArrayNode cats = o.putArray("byCategory");
        a.byCategory().forEach(x -> {
            ObjectNode n = cats.addObject();
            n.put("category", x.category());
            n.set("tokens", tokensJson(x.tokens()));
            putDecimal(n, "cost", x.cost());
        });
        ArrayNode models = o.putArray("byModel");
        a.byModel().forEach(x -> {
            ObjectNode n = models.addObject();
            n.put("model", x.model());
            n.set("tokens", tokensJson(x.tokens()));
            putDecimal(n, "cost", x.cost());
        });
        ArrayNode buckets = o.putArray("costByBucket");
        new TreeMap<>(a.costByBucket()).forEach((b, cost) -> {
            ObjectNode n = buckets.addObject();
            n.put("bucket", ISO_LOCAL.format(b));
            putDecimal(n, "cost", cost);
        });
        ArrayNode unpriced = o.putArray("unpriced");
        a.unpriced().forEach(x -> {
            ObjectNode n = unpriced.addObject();
            n.put("model", x.model());
            n.set("tokens", tokensJson(x.tokens()));
        });
        if (seriesUnit != null) {
            ArrayNode series = o.putArray("series");
            UsageSummaryAssembler.series(period(seriesUnit, seriesDate), a.costByBucket()).forEach(p -> {
                ObjectNode n = series.addObject();
                n.put("at", iso(p.at()));
                putDecimal(n, "cost", p.cost());
            });
        }
        return o;
    }

    private void assembleCase(Cases c, String name, Map<String, ModelPrice> prices, List<R> rs) {
        assembleCase(c, name, prices, rs, null, null);
    }

    private void assembleCase(Cases c, String name, Map<String, ModelPrice> prices, List<R> rs, String seriesUnit, String seriesDate) {
        Case k = c.add("assemble", name).node("prices", pricesJson(prices)).node("rows", rowsJson(rs));
        if (seriesUnit != null) {
            k.node("series", api.createObjectNode().put("unit", seriesUnit).put("date", seriesDate));
        }
        k.expect(() -> assembleOut(rs, book(prices), seriesUnit, seriesDate));
    }

    @Test
    void assembleCases() throws Exception {
        Cases c = new Cases();
        Map<String, ModelPrice> real = realPrices();
        Map<String, ModelPrice> syn = syntheticPrices();
        UsagePriceBook rb = book(real);
        UsagePriceBook sb = book(syn);
        String d2 = "2026-11-02T00:00:00";
        String d3 = "2026-11-03T00:00:00";

        assembleCase(c, "empty-rows", real, List.of());
        assembleCase(c, "empty-rows-with-series-month", real, List.of(), "month", "2026-11-15");
        assembleCase(c, "single-row", real, List.of(r(rb, d2, "SYMPHONY", "claude-opus-5-5", null, tk(1_000, 2_000, 3_000, 4_000, 5_000))));
        assembleCase(c, "categories-and-models-totals-and-order", real, List.of(
                r(rb, d2, "DIRECT", "claude-sonnet-5-5", null, tk(800_000, 150_000, 0, 100_000, 2_500_000)),
                r(rb, d2, "SYMPHONY", "claude-opus-5-5", null, tk(1_200_000, 300_000, 400_000, 0, 5_000_000)),
                r(rb, d3, "SYMPHONY", "claude-haiku-4-5", null, tk(3_000_000, 100_000, 0, 0, 0)),
                r(rb, d3, "DIRECT", "claude-opus-5-5", null, tk(10_000, 5_000, 0, 0, 0))));
        assembleCase(c, "only-direct-symphony-row-present-with-zero", real, List.of(
                r(rb, d2, "DIRECT", "claude-opus-5-5", null, tk(1_000_000, 0, 0, 0, 0))));
        assembleCase(c, "unknown-category-appended-after-the-two", real, List.of(
                r(rb, d2, "OTHER", "claude-opus-5-5", null, tk(1_000_000, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "claude-opus-5-5", null, tk(1_000_000, 0, 0, 0, 0))));
        assembleCase(c, "same-model-fast-and-not-fast-separate-lines", real, List.of(
                r(rb, d2, "DIRECT", "claude-opus-5-5", "fast", tk(500_000, 100_000, 0, 0, 1_000_000)),
                r(rb, d2, "DIRECT", "claude-opus-5-5", null, tk(900_000, 200_000, 0, 0, 3_000_000)),
                r(rb, d3, "SYMPHONY", "claude-opus-5-5", "standard", tk(100_000, 0, 0, 0, 0)),
                r(rb, d3, "SYMPHONY", "claude-opus-5-5", "FAST", tk(100_000, 0, 0, 0, 0))));
        assembleCase(c, "speed-values-other-than-fast-are-standard", real, List.of(
                r(rb, d2, "DIRECT", "claude-opus-5-5", "Fast ", tk(100_000, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "claude-opus-5-5", "", tk(100_000, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "claude-opus-5-5", "turbo", tk(100_000, 0, 0, 0, 0))));
        assembleCase(c, "unpriced-unknown-model-and-fast-without-multiplier", real, List.of(
                r(rb, d2, "SYMPHONY", "claude-unknown-model", null, tk(7_000, 3_000, 0, 0, 0)),
                r(rb, d2, "DIRECT", "claude-sonnet-5-5", "fast", tk(90_000, 40_000, 0, 0, 300_000)),
                r(rb, d2, "DIRECT", "claude-sonnet-5-5", null, tk(1_000, 1_000, 0, 0, 0)),
                r(rb, d3, "SYMPHONY", "claude-zzz-other", null, tk(7_000, 3_000, 0, 0, 0)),
                r(rb, d3, "SYMPHONY", "claude-aaa-other", null, tk(7_000, 3_000, 0, 0, 0))));
        assembleCase(c, "synthetic-placeholder-model-in-table-not-in-warnings", real, List.of(
                r(rb, d2, "DIRECT", "<synthetic>", null, tk(10, 20, 0, 0, 0)),
                r(rb, d2, "DIRECT", "claude-opus-5-5", null, tk(10, 20, 0, 0, 0))));
        assembleCase(c, "zero-token-model-omitted-from-table-and-warnings", real, List.of(
                r(rb, d2, "DIRECT", "claude-unknown-model", null, tk(0, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "claude-opus-5-5", "fast", tk(0, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "claude-opus-5-5", null, tk(5, 0, 0, 0, 0))));
        assembleCase(c, "date-suffix-model-keeps-its-own-label", real, List.of(
                r(rb, d2, "DIRECT", "claude-sonnet-5-5-20261001", null, tk(100_000, 10_000, 0, 0, 0)),
                r(rb, d2, "DIRECT", "claude-sonnet-5-5", null, tk(100_000, 10_000, 0, 0, 0))));
        assembleCase(c, "model-order-ties-by-tokens-then-name", real, List.of(
                r(rb, d2, "DIRECT", "claude-sonnet-5", null, tk(1_000_000, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "claude-sonnet-5-5", null, tk(1_000_000, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "claude-haiku-4-5", null, tk(2_000_000, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "claude-opus-5", null, tk(0, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "claude-opus-5-5", null, tk(1, 0, 0, 0, 0))));
        assembleCase(c, "model-order-priced-before-unpriced-regardless-of-size", real, List.of(
                r(rb, d2, "DIRECT", "claude-unknown-model", null, tk(900_000_000, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "claude-opus-5-5", null, tk(1, 0, 0, 0, 0))));
        assembleCase(c, "money-rounding-half-up-four-decimals", real, List.of(
                r(rb, d2, "DIRECT", "claude-sonnet-5", null, tk(25, 0, 0, 0, 0)),
                r(rb, d2, "SYMPHONY", "claude-sonnet-5", null, tk(24, 0, 0, 0, 0)),
                r(rb, d3, "SYMPHONY", "claude-haiku-4-5", null, tk(1, 0, 0, 0, 0))));
        assembleCase(c, "cost-by-bucket-merges-same-bucket-and-skips-unpriced-only-bucket", real, List.of(
                r(rb, d2, "DIRECT", "claude-opus-5-5", null, tk(100_000, 0, 0, 0, 0)),
                r(rb, d2, "SYMPHONY", "claude-sonnet-5-5", null, tk(100_000, 0, 0, 0, 0)),
                r(rb, d3, "SYMPHONY", "claude-unknown-model", null, tk(100_000, 0, 0, 0, 0)),
                r(rb, "2026-11-10T00:00:00", "DIRECT", "claude-haiku-4-5", null, tk(300_000, 0, 0, 0, 0))));
        assembleCase(c, "series-month-empty-buckets-are-zero", real, List.of(
                r(rb, d2, "DIRECT", "claude-opus-5-5", null, tk(100_000, 0, 0, 0, 0)),
                r(rb, "2026-11-10T00:00:00", "DIRECT", "claude-haiku-4-5", null, tk(300_000, 0, 0, 0, 0)),
                r(rb, "2026-11-30T00:00:00", "SYMPHONY", "claude-haiku-4-5", null, tk(1_000_000, 0, 0, 0, 0))), "month", "2026-11-15");
        assembleCase(c, "series-day-24-hours", real, List.of(
                r(rb, "2026-11-15T00:00:00", "DIRECT", "claude-opus-5-5", null, tk(100_000, 0, 0, 0, 0)),
                r(rb, "2026-11-15T13:00:00", "DIRECT", "claude-opus-5-5", null, tk(200_000, 0, 0, 0, 0)),
                r(rb, "2026-11-15T23:00:00", "SYMPHONY", "claude-sonnet-5-5", null, tk(0, 1_000_000, 0, 0, 0))), "day", "2026-11-15");
        assembleCase(c, "series-week-starts-monday", real, List.of(
                r(rb, "2026-11-09T00:00:00", "DIRECT", "claude-opus-5-5", null, tk(100_000, 0, 0, 0, 0)),
                r(rb, "2026-11-15T00:00:00", "DIRECT", "claude-opus-5-5", null, tk(200_000, 0, 0, 0, 0)),
                r(rb, "2026-11-16T00:00:00", "DIRECT", "claude-opus-5-5", null, tk(900_000, 0, 0, 0, 0))), "week", "2026-11-12");
        assembleCase(c, "series-leap-february", real, List.of(
                r(rb, "2028-02-29T00:00:00", "DIRECT", "claude-opus-5-5", null, tk(100_000, 0, 0, 0, 0))), "month", "2028-02-10");
        assembleCase(c, "tokens-sum-beyond-32-bits", real, List.of(
                r(rb, d2, "DIRECT", "claude-opus-5-5", null, tk(3_000_000_000L, 2_000_000_000L, 1_500_000_000L, 0, 50_000_000_000L)),
                r(rb, d3, "SYMPHONY", "claude-opus-5-5", null, tk(3_000_000_000L, 2_000_000_000L, 0, 4_000_000_000L, 50_000_000_000L)),
                r(rb, d3, "SYMPHONY", "claude-unknown-model", null, tk(4_294_967_296L, 0, 0, 0, 0))));
        // ---- 합성 가격표: 장문 문턱
        assertThat(sb.thresholds()).containsExactly(200_000L, 1_000_000L);
        assembleCase(c, "synthetic/thresholds-distinct-sorted", syn, List.of());
        assembleCase(c, "synthetic/prompt-exactly-at-threshold-is-not-over", syn, List.of(
                r(sb, d2, "DIRECT", "claude-opus-lc", null, tk(200_000, 50_000, 0, 0, 0)),
                r(sb, d2, "DIRECT", "claude-sonnet-lc", null, tk(100_000, 5_000, 50_000, 50_000, 0))));
        assembleCase(c, "synthetic/prompt-one-over-threshold", syn, List.of(
                r(sb, d2, "DIRECT", "claude-opus-lc", null, tk(200_001, 50_000, 0, 0, 0)),
                r(sb, d3, "DIRECT", "claude-sonnet-lc", null, tk(100_000, 5_000, 50_000, 50_000, 1))));
        assembleCase(c, "synthetic/output-tokens-do-not-count-toward-prompt-length", syn, List.of(
                r(sb, d2, "DIRECT", "claude-opus-lc", null, tk(1_000, 900_000, 0, 0, 0))));
        assembleCase(c, "synthetic/cache-tokens-count-toward-prompt-length", syn, List.of(
                r(sb, d2, "DIRECT", "claude-opus-lc", null, tk(1_000, 10, 100_000, 50_000, 60_000)),
                r(sb, d3, "DIRECT", "claude-opus-lc", null, tk(1_000, 10, 100_000, 50_000, 40_000))));
        assembleCase(c, "synthetic/partial-overrides-fall-back-to-base-slots", syn, List.of(
                r(sb, d2, "DIRECT", "claude-sonnet-lc", null, tk(500_000, 100_000, 300_000, 100_000, 800_000))));
        assembleCase(c, "synthetic/second-threshold-uses-its-own-over-column", syn, List.of(
                r(sb, d2, "DIRECT", "claude-haiku-lc", null, tk(400_000, 10_000, 0, 0, 500_000)),
                r(sb, d3, "DIRECT", "claude-haiku-lc", null, tk(400_000, 10_000, 0, 0, 700_000)),
                r(sb, d3, "DIRECT", "claude-opus-lc", null, tk(400_000, 10_000, 0, 0, 700_000))));
        assembleCase(c, "synthetic/fast-and-long-context-together", syn, List.of(
                r(sb, d2, "DIRECT", "claude-opus-lc", "fast", tk(300_000, 20_000, 0, 0, 100_000)),
                r(sb, d2, "DIRECT", "claude-opus-lc", "fast", tk(1_000, 20_000, 0, 0, 100_000)),
                r(sb, d2, "DIRECT", "claude-opus-lc", null, tk(300_000, 20_000, 0, 0, 100_000))));
        assembleCase(c, "synthetic/fast-without-multiplier-over-threshold-is-unpriced", syn, List.of(
                r(sb, d2, "DIRECT", "claude-sonnet-lc", "fast", tk(300_000, 20_000, 0, 0, 0))));
        assembleCase(c, "synthetic/null-threshold-override-never-used", syn, List.of(
                r(sb, d2, "DIRECT", "claude-nullthr-lc", null, tk(5_000_000, 20_000, 0, 0, 0))));
        assembleCase(c, "synthetic/flat-model-ignores-over-flags", syn, List.of(
                r(sb, d2, "DIRECT", "claude-flat", null, tk(5_000_000, 20_000, 0, 0, 0))));
        assembleCase(c, "synthetic/over-flag-is-trusted-not-recomputed-true-with-small-prompt", syn, List.of(
                new R(d2, "DIRECT", "claude-opus-lc", null, List.of(true, false), tk(10, 10, 0, 0, 0)),
                new R(d3, "DIRECT", "claude-opus-lc", null, List.of(false, false), tk(900_000, 10, 0, 0, 0))));
        assembleCase(c, "synthetic/date-suffix-model-over-threshold", syn, List.of(
                r(sb, d2, "DIRECT", "claude-opus-lc-20261105", null, tk(300_000, 20_000, 0, 0, 0))));
        assembleCase(c, "synthetic/tokens-beyond-32-bits-with-long-context", syn, List.of(
                r(sb, d2, "DIRECT", "claude-opus-lc", null, tk(5_000_000_000L, 3_000_000_000L, 0, 0, 40_000_000_000L)),
                r(sb, d3, "DIRECT", "claude-haiku-lc", "fast", tk(2_000_000_000L, 0, 0, 0, 9_000_000_000L))));
        assembleCase(c, "synthetic/series-with-long-context-buckets", syn, List.of(
                r(sb, "2026-11-15T09:00:00", "DIRECT", "claude-opus-lc", null, tk(300_000, 20_000, 0, 0, 0)),
                r(sb, "2026-11-15T10:00:00", "DIRECT", "claude-opus-lc", null, tk(100_000, 20_000, 0, 0, 0))), "day", "2026-11-15");
        assembleCase(c, "synthetic/mixed-real-and-lc-models-ordering", syn, List.of(
                r(sb, d2, "DIRECT", "claude-flat", null, tk(1_000_000, 0, 0, 0, 0)),
                r(sb, d2, "DIRECT", "claude-opus-lc", null, tk(300_000, 0, 0, 0, 0)),
                r(sb, d2, "SYMPHONY", "claude-sonnet-lc", null, tk(300_000, 0, 0, 0, 0)),
                r(sb, d2, "SYMPHONY", "claude-nope", null, tk(300_000, 0, 0, 0, 0))));
        // ---- 오류: 기준값에 해당하는 over 칸이 행에 없다
        assembleCase(c, "synthetic/error-over-column-missing", syn, List.of(
                new R(d2, "DIRECT", "claude-opus-lc", null, List.of(), tk(10, 10, 0, 0, 0))));
        assembleCase(c, "synthetic/error-over-column-too-short-for-second-threshold", syn, List.of(
                new R(d2, "DIRECT", "claude-haiku-lc", null, List.of(false), tk(10, 10, 0, 0, 0))));
        assembleCase(c, "synthetic/no-error-when-model-has-no-long-context-and-over-missing", syn, List.of(
                new R(d2, "DIRECT", "claude-flat", null, List.of(), tk(10, 10, 0, 0, 0))));
        // ---- 같은 줄 정렬·범주: 모르는 범주 둘은 처음 본 순서(BETA 다음 ALPHA), UTF-16 순서와 UTF-8 순서가 다른 모델 이름
        assembleCase(c, "two-unknown-categories-keep-first-seen-order", real, List.of(
                r(rb, d2, "BETA", "claude-opus-5-5", null, tk(1_000_000, 0, 0, 0, 0)),
                r(rb, d2, "ALPHA", "claude-opus-5-5", null, tk(1_000_000, 0, 0, 0, 0)),
                r(rb, d3, "DIRECT", "claude-opus-5-5", null, tk(1_000_000, 0, 0, 0, 0)),
                r(rb, d3, "BETA", "claude-opus-5-5", null, tk(1, 0, 0, 0, 0))));
        assembleCase(c, "model-name-order-utf16-differs-from-utf8", real, List.of(
                r(rb, d2, "DIRECT", "m-\uFF5E", null, tk(1_000, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "m-\uD83D\uDE00", null, tk(1_000, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "m-z", null, tk(1_000, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "m-\u00e9", null, tk(1_000, 0, 0, 0, 0))));
        // 미등록 모델 둘의 토큰 합이 같으면 경고 목록은 이름(UTF-16 순서)으로 가른다 - U+1F600이 U+FF5E보다 앞(UTF-8로는 뒤)
        assembleCase(c, "unpriced-equal-totals-order-by-label-utf16", real, List.of(
                r(rb, d2, "DIRECT", "zz-\uFF5E", null, tk(500, 0, 0, 0, 0)),
                r(rb, d2, "SYMPHONY", "zz-\uD83D\uDE00", null, tk(0, 500, 0, 0, 0))));
        check("assemble.json", c, ASSEMBLE_COUNT);
    }

    // ================= csv =================

    private void csvCase(Cases c, String name, Map<String, ModelPrice> prices, List<R> rs, String unit) {
        c.add("csv", name).node("prices", pricesJson(prices)).node("rows", rowsJson(rs)).str("unit", unit).expect(() -> {
            UsagePriceBook book = book(prices);
            return TextNode.valueOf(UsageSummaryAssembler.csv(rows(rs), book, book.thresholds(), UsagePeriodUnit.parse(unit)));
        });
    }

    @Test
    void csvCases() throws Exception {
        Cases c = new Cases();
        Map<String, ModelPrice> real = realPrices();
        Map<String, ModelPrice> syn = syntheticPrices();
        UsagePriceBook rb = book(real);
        UsagePriceBook sb = book(syn);
        String d2 = "2026-11-02T00:00:00";
        String d3 = "2026-11-03T00:00:00";
        csvCase(c, "header-only-day", real, List.of(), "day");
        csvCase(c, "header-only-month", real, List.of(), "month");
        csvCase(c, "day-unit-hourly-rows", real, List.of(
                r(rb, "2026-11-15T13:00:00", "DIRECT", "claude-opus-5-5", null, tk(1_000, 2_000, 3_000, 4_000, 5_000)),
                r(rb, "2026-11-15T09:00:00", "SYMPHONY", "claude-sonnet-5-5", null, tk(100_000, 200_000, 0, 0, 0)),
                r(rb, "2026-11-15T09:00:00", "DIRECT", "claude-sonnet-5-5", null, tk(100_000, 200_000, 0, 0, 0))), "day");
        csvCase(c, "month-unit-daily-rows", real, List.of(
                r(rb, d3, "DIRECT", "claude-opus-5-5", null, tk(1_000, 2_000, 3_000, 4_000, 5_000)),
                r(rb, d2, "SYMPHONY", "claude-sonnet-5-5", null, tk(100_000, 200_000, 0, 0, 0))), "month");
        csvCase(c, "week-unit-daily-rows", real, List.of(
                r(rb, "2026-11-09T00:00:00", "DIRECT", "claude-haiku-4-5", null, tk(1_000_000, 0, 0, 0, 0))), "week");
        csvCase(c, "month-unit-with-hourly-bucket-prints-date-only", real, List.of(
                r(rb, "2026-11-15T13:00:00", "DIRECT", "claude-haiku-4-5", null, tk(1_000_000, 0, 0, 0, 0))), "month");
        csvCase(c, "ordering-bucket-category-then-model-label", real, List.of(
                r(rb, d3, "DIRECT", "claude-opus-5-5", null, tk(1, 0, 0, 0, 0)),
                r(rb, d2, "OTHER", "claude-opus-5-5", null, tk(1, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "claude-sonnet-5-5", null, tk(1, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "claude-opus-5-5", "fast", tk(1, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "claude-opus-5-5", null, tk(1, 0, 0, 0, 0)),
                r(rb, d2, "SYMPHONY", "claude-haiku-4-5", null, tk(1, 0, 0, 0, 0)),
                r(rb, d2, "AAA", "claude-haiku-4-5", null, tk(1, 0, 0, 0, 0)))
                , "month");
        csvCase(c, "label-order-is-by-text-not-by-fast-flag", real, List.of(
                r(rb, d2, "DIRECT", "claude-opus-5-5", "fast", tk(1_000_000, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "claude-opus-5-5", null, tk(1_000_000, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "claude-opus-5-5-x", null, tk(1_000_000, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "claude-opus-5-5 ", null, tk(1_000_000, 0, 0, 0, 0))), "month");
        csvCase(c, "same-line-rows-are-summed", real, List.of(
                r(rb, d2, "DIRECT", "claude-opus-5-5", null, tk(100_000, 1, 2, 3, 4)),
                r(rb, d2, "DIRECT", "claude-opus-5-5", null, tk(200_000, 10, 20, 30, 40)),
                r(rb, d2, "DIRECT", "claude-opus-5-5", "fast", tk(1_000, 0, 0, 0, 0))), "month");
        csvCase(c, "zero-token-rows-dropped", real, List.of(
                r(rb, d2, "DIRECT", "claude-opus-5-5", null, tk(0, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "claude-sonnet-5-5", null, tk(1, 0, 0, 0, 0))), "month");
        csvCase(c, "unpriced-model-cost-cell-empty", real, List.of(
                r(rb, d2, "DIRECT", "claude-unknown-model", null, tk(1_000, 2_000, 0, 0, 0)),
                r(rb, d2, "DIRECT", "claude-sonnet-5-5", "fast", tk(1_000, 2_000, 0, 0, 0))), "month");
        csvCase(c, "cost-cell-four-decimals-half-up-and-zero", real, List.of(
                r(rb, d2, "DIRECT", "claude-sonnet-5", null, tk(25, 0, 0, 0, 0)),
                r(rb, d2, "SYMPHONY", "claude-sonnet-5", null, tk(24, 0, 0, 0, 0)),
                r(rb, d3, "SYMPHONY", "claude-sonnet-5", null, tk(0, 0, 0, 0, 1))), "month");
        csvCase(c, "model-name-with-comma-quoted", real, List.of(
                r(rb, d2, "DIRECT", "claude,opus", null, tk(1_000, 0, 0, 0, 0))), "month");
        csvCase(c, "model-name-with-quote-doubled", real, List.of(
                r(rb, d2, "DIRECT", "claude \"opus\"", null, tk(1_000, 0, 0, 0, 0))), "month");
        csvCase(c, "model-name-with-comma-and-fast-label", real, List.of(
                r(rb, d2, "DIRECT", "claude,opus-5-5", "fast", tk(1_000, 0, 0, 0, 0))), "month");
        csvCase(c, "model-name-with-newline-and-cr-quoted", real, List.of(
                r(rb, d2, "DIRECT", "line1\nline2", null, tk(1_000, 0, 0, 0, 0)),
                r(rb, d2, "SYMPHONY", "a\rb", null, tk(1_000, 0, 0, 0, 0))), "month");
        csvCase(c, "formula-prefix-gets-apostrophe", real, List.of(
                r(rb, d2, "DIRECT", "=SUM(A1)", null, tk(1_000, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "+1", null, tk(1_000, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "-1", null, tk(1_000, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "@x", null, tk(1_000, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "\tx", null, tk(1_000, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "\rx", null, tk(1_000, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "x=1", null, tk(1_000, 0, 0, 0, 0))), "month");
        csvCase(c, "formula-prefix-with-comma-is-prefixed-then-quoted", real, List.of(
                r(rb, d2, "DIRECT", "=a,b", null, tk(1_000, 0, 0, 0, 0))), "month");
        csvCase(c, "unicode-model-name-and-bom-header", real, List.of(
                r(rb, d2, "DIRECT", "모델-é", null, tk(1_000, 0, 0, 0, 0))), "month");
        csvCase(c, "tokens-beyond-32-bits", real, List.of(
                r(rb, d2, "DIRECT", "claude-opus-5-5", null, tk(5_000_000_000L, 3_000_000_000L, 4_294_967_296L, 1, 20_000_000_000L))), "month");
        csvCase(c, "synthetic/long-context-rows-priced-with-overrides", syn, List.of(
                r(sb, d2, "DIRECT", "claude-opus-lc", null, tk(300_000, 20_000, 0, 0, 0)),
                r(sb, d2, "DIRECT", "claude-opus-lc", "fast", tk(300_000, 20_000, 0, 0, 0)),
                r(sb, d3, "DIRECT", "claude-opus-lc", null, tk(100_000, 20_000, 0, 0, 0)),
                r(sb, d3, "DIRECT", "claude-haiku-lc", null, tk(400_000, 10_000, 0, 0, 700_000))), "month");
        csvCase(c, "synthetic/error-over-column-missing", syn, List.of(
                new R(d2, "DIRECT", "claude-opus-lc", null, List.of(), tk(10, 10, 0, 0, 0))), "month");

        // ---- 서비스 경로: 파일 이름·창(빈 창이면 집계를 부르지 않는다)·기간 오류. 집계 결과는 입력 rows를 그대로 돌려준다.
        String[][] svc = {
                {"month", "2026-11-15", "2026-11-15T12:00:00+09:00", "2026-10-01"},
                {"day", "2026-11-15", "2026-11-15T12:00:00+09:00", "2026-10-01"},
                {"week", "2026-11-12", "2026-11-15T12:00:00+09:00", "2026-10-01"},
                {null, null, "2026-11-15T23:30:00+09:00", "2026-10-01"},
                {"month", "2026-09-15", "2026-11-15T12:00:00+09:00", "2026-10-01"},
                {"year", "2026-11-15", "2026-11-15T12:00:00+09:00", "2026-10-01"},
                {"month", "2026-13-15", "2026-11-15T12:00:00+09:00", "2026-10-01"},
        };
        for (String[] s : svc) {
            List<R> rs = List.of(r(rb, d2, "DIRECT", "claude-opus-5-5", null, tk(1_000_000, 0, 0, 0, 0)));
            Stub stub = stub(real, s[3], s[2], s[0], s[1], List.of(), List.of(), null, x -> x.csv(s[0], s[1]), (call, start) -> rs);
            c.add("serviceCsv", "period-" + s[0] + "/date-" + s[1] + "/now-" + s[2] + "/countFrom-" + s[3])
                    .node("prices", pricesJson(real)).str("countFrom", s[3]).str("now", s[2]).str("period", s[0]).str("date", s[1])
                    .node("aggregateRows", stub.aggregateRows()).expect(() -> {
                        List<ObjectNode> calls = new ArrayList<>();
                        ObjectNode o = api.createObjectNode();
                        try {
                            UsageSummaryService.CsvFile f = service(real, s[3], s[2], stub.keyed(), calls, List.of(), List.of(), null).csv(s[0], s[1]);
                            o.put("fileName", f.fileName());
                            o.put("body", new String(f.body(), StandardCharsets.UTF_8));
                        } catch (RuntimeException e) {
                            o.set("error", errorJson(e));
                        }
                        ArrayNode a = o.putArray("repositoryCalls");
                        calls.forEach(a::add);
                        return o;
                    });
        }
        csvCase(c, "line-order-utf16-differs-from-utf8", real, List.of(
                r(rb, d2, "DIRECT", "m-\uFF5E", null, tk(1_000, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "m-\uD83D\uDE00", null, tk(1_000, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "m-z", null, tk(1_000, 0, 0, 0, 0)),
                r(rb, d2, "DIRECT", "m-\u00e9", null, tk(1_000, 0, 0, 0, 0))), "month");
        check("csv.json", c, CSV_COUNT);
    }

    // ================= summary =================

    /** 집계 저장소 호출 하나를 가리키는 열쇠 - 창 시작·끝, 칸 단위, 기준값 목록이 모두 같아야 같은 호출이다. */
    private static String callKey(JsonNode call) {
        return call.get("from").asText() + "|" + call.get("to").asText() + "|" + call.get("bucketUnit").asText()
                + "|" + call.get("thresholds");
    }

    /** 집계 호출에 돌려줄 행 - input에 그대로 적고(aggregateRows), 소비자의 가짜 저장소가 같은 열쇠로 찾는다. */
    private record Stub(ArrayNode aggregateRows, Map<String, List<R>> keyed) {}

    /**
     * 서비스를 한 번 헛돌려(행 없이) 실제 서비스가 부르는 집계 호출(창·칸 단위·기준값)을 알아내고, 호출마다 돌려줄 행을 고른다.
     * 고르는 규칙(호출의 to가 기간 시작 뒤면 현재 행, 아니면 이전 행)은 사례를 만들 때만 쓰이고 JSON에는 호출별 행으로 풀려 있다.
     * 서비스가 부르지 않는 창(빈 창)은 aggregateRows에 없다.
     */
    private Stub stub(Map<String, ModelPrice> prices, String countFrom, String now, String period, String date,
                      List<FeeEntry> fees, List<CollectorStatus> collectors, OffsetDateTime earliest,
                      java.util.function.Consumer<UsageSummaryService> run,
                      java.util.function.BiFunction<JsonNode, ZonedDateTime, List<R>> pick) {
        List<ObjectNode> calls = new ArrayList<>();
        try {
            run.accept(service(prices, countFrom, now, null, calls, fees, collectors, earliest));
        } catch (RuntimeException e) {
            // 입력 오류 사례 - 집계 호출이 없다
        }
        ArrayNode aggregateRows = api.createArrayNode();
        Map<String, List<R>> keyed = new LinkedHashMap<>();
        for (ObjectNode call : calls) {
            if (!"aggregate".equals(call.get("fn").asText())) {
                continue;
            }
            UsagePeriod p = UsagePeriod.containing(UsagePeriodUnit.parse(period), UsagePeriod.parseDate(date, clockAt(now)));
            List<R> rows = pick.apply(call, p.startAt());
            keyed.put(callKey(call), rows);
            ObjectNode o = aggregateRows.addObject();
            o.put("from", call.get("from").asText());
            o.put("to", call.get("to").asText());
            o.put("bucketUnit", call.get("bucketUnit").asText());
            o.set("thresholds", call.get("thresholds"));
            o.set("rows", rowsJson(rows));
        }
        return new Stub(aggregateRows, keyed);
    }

    /**
     * 실제 UsageSummaryService. 집계 저장소는 가짜다: 모든 호출(aggregate·collectors·earliestEventAt)을 순서대로 calls에 적고,
     * aggregate는 keyed에서 호출 열쇠로 행을 찾아 주며 없으면 실패한다(keyed가 null이면 행 없이 돌려주기만 한다 - 호출 알아내기용).
     */
    private UsageSummaryService service(Map<String, ModelPrice> prices, String countFrom, String now, Map<String, List<R>> keyed,
                                        List<ObjectNode> calls, List<FeeEntry> fees, List<CollectorStatus> collectors,
                                        OffsetDateTime earliest) {
        UsageProperties props = new UsageProperties(countFrom, prices);
        UsagePriceBook book = new UsagePriceBook(props);
        Clock clock = clockAt(now);
        var repo = mock(ClaudeUsageReportRepository.class);
        when(repo.aggregate(any(), anyString(), anyList())).thenAnswer(inv -> {
            UsageWindow w = inv.getArgument(0);
            List<Long> thresholds = inv.getArgument(2);
            ObjectNode call = api.createObjectNode();
            call.put("fn", "aggregate");
            call.put("from", iso(w.from()));
            call.put("to", iso(w.to()));
            call.put("bucketUnit", (String) inv.getArgument(1));
            call.set("thresholds", longs(thresholds));
            calls.add(call);
            if (keyed == null) {
                return List.<UsageAggRow>of();
            }
            List<R> rows = keyed.get(callKey(call));
            if (rows == null) {
                throw new AssertionError("이 호출에 돌려줄 행이 정해져 있지 않다: " + call);
            }
            return rows(rows);
        });
        when(repo.collectors()).thenAnswer(inv -> {
            calls.add(api.createObjectNode().put("fn", "collectors"));
            return collectors;
        });
        when(repo.earliestEventAt(any())).thenAnswer(inv -> {
            OffsetDateTime since = inv.getArgument(0);
            calls.add(api.createObjectNode().put("fn", "earliestEventAt").put("since", iso(since)));
            return Optional.ofNullable(earliest);
        });
        var feeService = mock(UsageSubscriptionFeeService.class);
        when(feeService.entries()).thenReturn(fees);
        try {
            Constructor<UsageSummaryService> ctor = UsageSummaryService.class.getDeclaredConstructor(
                    ClaudeUsageReportRepository.class, UsagePriceBook.class, UsageSubscriptionFeeService.class,
                    UsageProperties.class, Clock.class);
            ctor.setAccessible(true);
            return ctor.newInstance(repo, book, feeService, props, clock);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private ArrayNode collectorsJson(List<CollectorStatus> cs) {
        ArrayNode a = api.createArrayNode();
        for (CollectorStatus s : cs) {
            ObjectNode o = a.addObject();
            o.put("machine", s.machine());
            o.put("lastReportedAt", iso(s.lastReportedAt()));
            o.put("lastEventAt", iso(s.lastEventAt()));
            o.put("unreadableLines", s.unreadableLines());
        }
        return a;
    }

    /** 응답을 API 본문 그대로 쓴 뒤, 소수(BigDecimal) 숫자를 자릿수 그대로의 문자열로 바꾼다. */
    private JsonNode summaryTree(UsageSummaryResponse res) throws IOException {
        ObjectMapper reader = api.copy().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
        return stringifyDecimals(reader.readTree(api.writeValueAsString(res)));
    }

    private static JsonNode stringifyDecimals(JsonNode n) {
        if (n.isBigDecimal()) {
            return TextNode.valueOf(n.decimalValue().toPlainString());
        }
        if (n.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = n.fields();
            Map<String, JsonNode> replaced = new LinkedHashMap<>();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                replaced.put(e.getKey(), stringifyDecimals(e.getValue()));
            }
            ((ObjectNode) n).setAll(replaced);
        } else if (n.isArray()) {
            ArrayNode a = (ArrayNode) n;
            for (int i = 0; i < a.size(); i++) {
                a.set(i, stringifyDecimals(a.get(i)));
            }
        } else if (n.isFloatingPointNumber()) {
            throw new AssertionError("소수가 BigDecimal이 아니다: " + n);
        }
        return n;
    }

    private void summaryCase(Cases c, String name, Map<String, ModelPrice> prices, String countFrom, String now, String period, String date,
                             List<FeeEntry> fees, List<R> currentRows, List<R> previousRows, List<CollectorStatus> collectors,
                             OffsetDateTime earliest) {
        Stub stub = stub(prices, countFrom, now, period, date, fees, collectors, earliest, s -> s.summary(period, date),
                (call, periodStart) -> seoul(call.get("to").asText()).isAfter(periodStart) ? currentRows : previousRows);
        c.add("summary", name).node("prices", pricesJson(prices)).str("countFrom", countFrom).str("now", now)
                .str("period", period).str("date", date).node("fees", feesJson(fees))
                .node("aggregateRows", stub.aggregateRows())
                .node("collectors", collectorsJson(collectors)).str("earliestEventAt", iso(earliest))
                .expect(() -> {
                    List<ObjectNode> calls = new ArrayList<>();
                    ObjectNode out = api.createObjectNode();
                    try {
                        UsageSummaryResponse res = service(prices, countFrom, now, stub.keyed(), calls, fees, collectors, earliest)
                                .summary(period, date);
                        out.set("response", summaryTree(res));
                    } catch (RuntimeException e) {
                        out.set("error", errorJson(e));
                    } catch (IOException e) {
                        throw new AssertionError(e);
                    }
                    ArrayNode a = out.putArray("repositoryCalls");
                    calls.forEach(a::add);
                    return out;
                });
    }

    @Test
    void summaryCases() throws Exception {
        Cases c = new Cases();
        Map<String, ModelPrice> real = realPrices();
        Map<String, ModelPrice> syn = syntheticPrices();
        UsagePriceBook rb = book(real);
        UsagePriceBook sb = book(syn);
        String cf = "2026-10-01";
        String now = "2026-11-15T12:00:00+09:00";
        List<FeeEntry> f200 = List.of(fee("2026-10-01", "200.00"));
        List<CollectorStatus> oneCollector = List.of(new CollectorStatus("test-pc",
                OffsetDateTime.of(2026, 11, 15, 2, 55, 0, 0, ZoneOffset.UTC),
                OffsetDateTime.of(2026, 11, 15, 2, 50, 30, 0, ZoneOffset.UTC), 3));
        OffsetDateTime early = OffsetDateTime.of(2026, 10, 5, 0, 30, 0, 0, ZoneOffset.UTC);
        List<R> cur = List.of(
                r(rb, "2026-11-02T00:00:00", "SYMPHONY", "claude-opus-5-5", null, tk(1_200_000, 300_000, 400_000, 0, 5_000_000)),
                r(rb, "2026-11-02T00:00:00", "DIRECT", "claude-sonnet-5-5-20261001", "standard", tk(800_000, 150_000, 0, 100_000, 2_500_000)),
                r(rb, "2026-11-03T00:00:00", "DIRECT", "claude-opus-5-5", "fast", tk(50_000, 20_000, 0, 0, 100_000)),
                r(rb, "2026-11-03T00:00:00", "SYMPHONY", "claude-mystery-9", null, tk(7_000, 3_000, 0, 0, 0)));
        List<R> prev = List.of(
                r(rb, "2026-10-05T00:00:00", "SYMPHONY", "claude-haiku-4-5", null, tk(500_000, 100_000, 0, 0, 1_000_000)),
                r(rb, "2026-10-10T00:00:00", "DIRECT", "claude-opus-5-5", null, tk(100_000, 100_000, 0, 0, 0)));

        summaryCase(c, "month-in-progress-ratio-and-previous-ratio", real, cf, now, "month", "2026-11-15", f200, cur, prev, oneCollector, early);
        summaryCase(c, "defaults-period-and-date-null", real, cf, now, null, null, f200, cur, prev, oneCollector, early);
        summaryCase(c, "date-blank-uses-seoul-today-late-evening", real, cf, "2026-11-15T16:30:00Z", "month", "   ", f200, cur, prev, oneCollector, early);
        summaryCase(c, "ratio-null-no-fee-configured", real, cf, now, "month", "2026-11-15", List.of(), cur, prev, oneCollector, early);
        summaryCase(c, "ratio-null-missing-fee-days", real, cf, now, "month", "2026-11-15", List.of(fee("2026-11-10", "200.00")), cur, prev, oneCollector, early);
        summaryCase(c, "ratio-null-zero-share-fee-is-zero", real, cf, now, "month", "2026-11-15", List.of(fee("2026-10-01", "0.00")), cur, prev, oneCollector, early);
        summaryCase(c, "ratio-null-zero-share-window-empty-before-count-from", real, "2026-12-01", now, "month", "2026-11-15",
                f200, cur, prev, oneCollector, early);
        summaryCase(c, "ratio-null-zero-share-period-entirely-before-count-from", real, cf, now, "month", "2026-09-15",
                f200, List.of(), List.of(), oneCollector, early);
        summaryCase(c, "ratio-current-ok-previous-null-fee-starts-in-november", real, cf, now, "month", "2026-11-15",
                List.of(fee("2026-11-01", "200.00")), cur, prev, oneCollector, early);
        summaryCase(c, "ratio-rounding-two-decimals-half-up", real, cf, now, "month", "2026-11-15", List.of(fee("2026-10-01", "37.77")),
                List.of(r(rb, "2026-11-02T00:00:00", "DIRECT", "claude-opus-5-5", null, tk(333_333, 77_777, 0, 0, 12_345))), prev, oneCollector, early);
        summaryCase(c, "previous-comparable-31-march-vs-short-february", real, "2026-01-01", "2026-03-31T12:00:00+09:00", "month", "2026-03-31",
                List.of(fee("2026-01-01", "200.00")), List.of(r(rb, "2026-03-10T00:00:00", "DIRECT", "claude-opus-5-5", null, tk(1_000_000, 0, 0, 0, 0))),
                List.of(r(rb, "2026-02-10T00:00:00", "DIRECT", "claude-opus-5-5", null, tk(2_000_000, 0, 0, 0, 0))), oneCollector, early);
        summaryCase(c, "count-from-inside-current-month-clips-window", real, "2026-11-10", now, "month", "2026-11-15", f200, cur, prev, oneCollector, early);
        summaryCase(c, "count-from-inside-previous-month-clips-previous-window", real, "2026-10-20", now, "month", "2026-11-15", f200, cur, prev, oneCollector, early);
        summaryCase(c, "week-in-progress", real, cf, "2026-11-12T08:30:00+09:00", "week", "2026-11-12", f200, cur, prev, oneCollector, early);
        summaryCase(c, "day-in-progress-hourly-series", real, cf, "2026-11-15T13:45:30.5+09:00", "day", "2026-11-15", f200, List.of(
                r(rb, "2026-11-15T09:00:00", "DIRECT", "claude-opus-5-5", null, tk(500_000, 100_000, 0, 0, 0)),
                r(rb, "2026-11-15T13:00:00", "SYMPHONY", "claude-sonnet-5-5", null, tk(900_000, 0, 0, 0, 0))), List.of(
                r(rb, "2026-11-14T09:00:00", "DIRECT", "claude-opus-5-5", null, tk(500_000, 100_000, 0, 0, 0))), oneCollector, early);
        summaryCase(c, "month-finished-uses-full-window-and-full-previous", real, cf, "2026-12-20T00:00:00+09:00", "month", "2026-11-15", f200, cur, prev, oneCollector, early);
        summaryCase(c, "week-future-not-in-progress", real, cf, now, "week", "2026-12-20", f200, List.of(), List.of(), oneCollector, early);
        summaryCase(c, "month-start-instant-in-progress-empty-elapsed-window", real, cf, "2026-11-01T00:00:00+09:00", "month", "2026-11-01",
                f200, cur, prev, oneCollector, early);
        summaryCase(c, "no-data-at-all", real, cf, now, "month", "2026-11-15", f200, List.of(), List.of(), List.of(), null);
        summaryCase(c, "collectors-multiple-last-event-null-and-earliest-null", real, cf, now, "month", "2026-11-15", f200, cur, prev, List.of(
                new CollectorStatus("test-pc", OffsetDateTime.of(2026, 11, 15, 2, 55, 0, 0, ZoneOffset.UTC), null, 0),
                new CollectorStatus("test-pc-2", OffsetDateTime.of(2026, 11, 14, 23, 59, 59, 0, ZoneOffset.ofHours(-5)),
                        OffsetDateTime.of(2026, 11, 14, 23, 0, 0, 0, ZoneOffset.UTC), 12)), null);
        summaryCase(c, "tokens-beyond-32-bits", real, cf, now, "month", "2026-11-15", f200, List.of(
                r(rb, "2026-11-02T00:00:00", "DIRECT", "claude-opus-5-5", null, tk(5_000_000_000L, 3_000_000_000L, 4_294_967_296L, 0, 40_000_000_000L)),
                r(rb, "2026-11-03T00:00:00", "SYMPHONY", "claude-opus-5-5", null, tk(5_000_000_000L, 3_000_000_000L, 0, 1, 40_000_000_000L))),
                prev, oneCollector, early);
        summaryCase(c, "synthetic/long-context-prices-and-thresholds", syn, cf, now, "month", "2026-11-15", f200, List.of(
                r(sb, "2026-11-02T00:00:00", "DIRECT", "claude-opus-lc", null, tk(300_000, 20_000, 0, 0, 0)),
                r(sb, "2026-11-02T00:00:00", "DIRECT", "claude-opus-lc", null, tk(100_000, 20_000, 0, 0, 0)),
                r(sb, "2026-11-03T00:00:00", "SYMPHONY", "claude-sonnet-lc", null, tk(250_000, 20_000, 10_000, 0, 5_000)),
                r(sb, "2026-11-03T00:00:00", "SYMPHONY", "claude-haiku-lc", "fast", tk(400_000, 10_000, 0, 0, 700_000)),
                r(sb, "2026-11-04T00:00:00", "DIRECT", "claude-flat", null, tk(1_500_000, 10_000, 0, 0, 0))),
                List.of(r(sb, "2026-10-05T00:00:00", "DIRECT", "claude-opus-lc", null, tk(500_000, 20_000, 0, 0, 0))), oneCollector, early);
        summaryCase(c, "error-unknown-period", real, cf, now, "year", "2026-11-15", f200, cur, prev, oneCollector, early);
        summaryCase(c, "error-unknown-period-uppercase", real, cf, now, "Month", null, f200, cur, prev, oneCollector, early);
        summaryCase(c, "error-bad-date-slashes", real, cf, now, "month", "2026/11/15", f200, cur, prev, oneCollector, early);
        summaryCase(c, "error-bad-date-impossible-day", real, cf, now, "week", "2026-02-30", f200, cur, prev, oneCollector, early);
        summaryCase(c, "error-period-checked-before-date", real, cf, now, "year", "garbage", f200, cur, prev, oneCollector, early);
        check("summary.json", c, SUMMARY_COUNT);
    }
}
