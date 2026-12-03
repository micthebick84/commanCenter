package com.hamonsoft.netismaker.contract;

import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.core.util.Separators;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hamonsoft.netismaker.dto.ClaudeCodeUsageBatchRequest;
import com.hamonsoft.netismaker.dto.ClaudeCodeUsageBatchResponse;
import com.hamonsoft.netismaker.dto.ClaudeCodeUsageEvent;
import com.hamonsoft.netismaker.dto.SubscriptionFeeRequest;
import com.hamonsoft.netismaker.dto.SubscriptionFeeView;
import com.hamonsoft.netismaker.dto.UsageSummaryResponse;
import com.hamonsoft.netismaker.dto.UsageSummaryResponse.CollectorStatus;
import com.hamonsoft.netismaker.dto.UsageTokens;
import com.hamonsoft.netismaker.entity.UsageSubscriptionFee;
import com.hamonsoft.netismaker.repository.UsageSubscriptionFeeRepository;
import com.hamonsoft.netismaker.usage.ClaudeCodeUsageEventStore;
import com.hamonsoft.netismaker.usage.ClaudeCodeUsageSanitizer;
import com.hamonsoft.netismaker.usage.ClaudeUsageReportRepository;
import com.hamonsoft.netismaker.usage.SubscriptionFeeShare.FeeEntry;
import com.hamonsoft.netismaker.usage.UsageAggRow;
import com.hamonsoft.netismaker.usage.UsagePriceBook;
import com.hamonsoft.netismaker.usage.UsageProperties;
import com.hamonsoft.netismaker.usage.UsageProperties.LongContext;
import com.hamonsoft.netismaker.usage.UsageProperties.ModelPrice;
import com.hamonsoft.netismaker.usage.UsageSubscriptionFeeService;
import com.hamonsoft.netismaker.usage.UsageSummaryAssembler;
import com.hamonsoft.netismaker.usage.UsageSummaryService;
import com.hamonsoft.netismaker.usage.UsageWindow;
import jakarta.persistence.Column;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.validation.constraints.Size;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * usage-rs 계약 골든 파일(usage-rs/contract/)을 지키는 시험 (설계 2026-11-30-rust-usage-service).
 * 값(values.json)은 실제 application.yml 바인딩과 코드 상수에서, 본문 모양은 실제 DTO·조립 클래스와 API의 ObjectMapper 설정에서 만든다.
 * 다시 쓰기: ./gradlew test --tests '*UsageRsContractTest' -Dcontract.update=true --no-daemon
 * 파일은 항상 UTF-8·LF. 본문 파일은 텍스트까지 그대로 비교한다 - BigDecimal 자릿수(0.5000)와 시각 표기(+09:00)가 계약이다.
 * 비밀번호 같은 값은 계약 파일에 쓰지 않는다(공개 저장소).
 */
class UsageRsContractTest {

    private static final Path DIR = Path.of("usage-rs", "contract");
    private static final Path APPLICATION_YML = Path.of("src", "main", "resources", "application.yml");
    private static final boolean UPDATE = Boolean.parseBoolean(System.getProperty("contract.update", "false"));
    private static final String HINT =
            "계약 파일이 Java와 다르다. 의도한 변경이면 Rust 쪽도 맞춘 뒤 다시 쓴다: "
                    + "./gradlew test --tests '*UsageRsContractTest' -Dcontract.update=true --no-daemon";

    /** API와 같은 매퍼 - 이 API는 사용자 정의 ObjectMapper 설정이 없어 스프링 부트 기본이다(빌더 + JacksonAutoConfiguration이 끄는 날짜·기간 타임스탬프 쓰기). WorkerRsContractTest와 같다. */
    private final ObjectMapper api = Jackson2ObjectMapperBuilder.json()
            .featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS)
            .build();

    // ---------- values ----------

    @Test
    void values_match_application_yml_and_code() throws Exception {
        MutablePropertySources sources = ymlSources();
        UsageProperties props = boundProperties(sources);
        assertThat(props.prices()).isNotEmpty();
        assertThat(props.countFrom()).isEqualTo(UsageProperties.DEFAULT_COUNT_FROM);

        ObjectNode root = api.createObjectNode();
        // 금액은 전부 십진수 문자열 - Rust가 부동소수점을 거치지 않는다. Map.copyOf는 순서가 없으니 키 순으로 낸다.
        ObjectNode prices = root.putObject("prices");
        new TreeMap<>(props.prices()).forEach((model, p) -> price(prices.putObject(model), p));
        root.put("countFromDefault", UsageProperties.DEFAULT_COUNT_FROM);

        ObjectNode limits = root.putObject("limits");
        limits.put("key", intConst("KEY_MAX"));
        limits.put("model", intConst("MODEL_MAX"));
        limits.put("speed", intConst("SPEED_MAX"));
        limits.put("tier", intConst("TIER_MAX"));
        limits.put("entrypoint", intConst("ENTRYPOINT_MAX"));
        limits.put("session", intConst("SESSION_MAX"));
        limits.put("machine", sizeMax(ClaudeCodeUsageBatchRequest.class, "machine"));
        limits.put("batch", sizeMax(ClaudeCodeUsageBatchRequest.class, "events"));

        @SuppressWarnings("unchecked")
        List<String> categories = (List<String>) ReflectionTestUtils.getField(UsageSummaryAssembler.class, "CATEGORIES");
        assertThat(categories).containsExactly("SYMPHONY", "DIRECT");
        ArrayNode cats = root.putArray("categories");
        categories.forEach(cats::add);

        // 비밀번호는 일부러 뺀다 - 공개 저장소 계약에 기본 비밀번호를 싣지 않는다
        ObjectNode ds = root.putObject("datasourceDefaults");
        ds.put("url", required(sources, "spring.datasource.url"));
        ds.put("username", required(sources, "spring.datasource.username"));

        checkText("values.json", render(root));
        assertThat(Files.readString(DIR.resolve("values.json"), StandardCharsets.UTF_8))
                .as("기본 비밀번호가 계약에 들어가면 안 된다")
                .doesNotContain(required(sources, "spring.datasource.password"));
    }

    static void price(ObjectNode out, ModelPrice p) {
        out.put("input", p.input().toPlainString());
        out.put("output", p.output().toPlainString());
        out.put("cacheWrite5m", p.cacheWrite5m().toPlainString());
        out.put("cacheWrite1h", p.cacheWrite1h().toPlainString());
        out.put("cacheRead", p.cacheRead().toPlainString());
        if (p.fastMultiplier() != null) {
            out.put("fastMultiplier", p.fastMultiplier().toPlainString());
        }
        LongContext lc = p.longContext();
        if (lc != null) {
            ObjectNode l = out.putObject("longContext");
            l.put("threshold", lc.threshold());
            putIfPresent(l, "input", lc.input());
            putIfPresent(l, "output", lc.output());
            putIfPresent(l, "cacheWrite5m", lc.cacheWrite5m());
            putIfPresent(l, "cacheWrite1h", lc.cacheWrite1h());
            putIfPresent(l, "cacheRead", lc.cacheRead());
        }
    }

    private static void putIfPresent(ObjectNode n, String name, BigDecimal v) {
        if (v != null) {
            n.put(name, v.toPlainString());
        }
    }

    /** application.yml만 읽는다 - 환경변수(USAGE_COUNT_FROM 등)가 시험 결과를 바꾸지 않게 시스템 속성은 넣지 않는다. */
    static MutablePropertySources ymlSources() throws IOException {
        MutablePropertySources sources = new MutablePropertySources();
        for (PropertySource<?> ps : new YamlPropertySourceLoader().load("application", new FileSystemResource(APPLICATION_YML))) {
            sources.addLast(ps);
        }
        return sources;
    }

    static UsageProperties boundProperties(MutablePropertySources sources) {
        return new Binder(ConfigurationPropertySources.from(sources), new PropertySourcesPlaceholdersResolver(sources))
                .bind("app.usage", UsageProperties.class).get();
    }

    private static String required(MutablePropertySources sources, String key) {
        for (PropertySource<?> ps : sources) {
            Object v = ps.getProperty(key);
            if (v != null) {
                return v.toString();
            }
        }
        throw new AssertionError("application.yml에 " + key + " 가 없다");
    }

    private static int intConst(String name) {
        Object v = ReflectionTestUtils.getField(ClaudeCodeUsageSanitizer.class, name);
        assertThat(v).as("ClaudeCodeUsageSanitizer." + name).isInstanceOf(Integer.class);
        return (Integer) v;
    }

    private static int sizeMax(Class<?> record, String field) throws NoSuchFieldException {
        Size size = record.getDeclaredField(field).getAnnotation(Size.class);
        assertThat(size).as(record.getSimpleName() + "." + field + " @Size").isNotNull();
        return size.max();
    }

    // ---------- ingest bodies ----------

    private static ClaudeCodeUsageBatchRequest ingestRequest() {
        var full = new ClaudeCodeUsageEvent("msg_01:req_01", OffsetDateTime.of(2026, 11, 15, 1, 2, 3, 0, ZoneOffset.UTC),
                "SYMPHONY", "claude-opus-5-5", "fast", "standard", "cli", "session-0001", false,
                1200L, 340L, 5000L, 0L, 9000L);
        var minimal = new ClaudeCodeUsageEvent("msg_02:req_02", OffsetDateTime.of(2026, 11, 15, 1, 5, 0, 0, ZoneOffset.UTC),
                "DIRECT", "claude-sonnet-5-5", null, null, null, null, null,
                10L, 20L, 0L, 0L, 0L);
        return new ClaudeCodeUsageBatchRequest("test-pc", 2, List.of(full, minimal));
    }

    @Test
    void ingest_request_round_trips() throws Exception {
        ClaudeCodeUsageBatchRequest req = ingestRequest();
        checkText("ingest-request.json", render(req));
        String file = Files.readString(DIR.resolve("ingest-request.json"), StandardCharsets.UTF_8);
        // 파일을 API가 읽으면 같은 요청이 되고, 다시 쓰면 같은 파일이 된다
        ClaudeCodeUsageBatchRequest read = api.readValue(file, ClaudeCodeUsageBatchRequest.class);
        assertThat(read).isEqualTo(req);
        assertThat(render(read)).isEqualTo(file);
    }

    @Test
    void ingest_response_shape() throws Exception {
        var res = new ClaudeCodeUsageBatchResponse(4, 2, 1, 1);
        checkText("ingest-response.json", render(res));
        String file = Files.readString(DIR.resolve("ingest-response.json"), StandardCharsets.UTF_8);
        assertThat(api.readValue(file, ClaudeCodeUsageBatchResponse.class)).isEqualTo(res);
    }

    /**
     * 워커가 실제로 보내는 본문 그대로. WorkerHttpClient는 정적 RestClient.builder()라 본문을
     * new MappingJackson2HttpMessageConverter()의 매퍼로 쓴다 - 부트 설정이 닿지 않아 WRITE_DATES_AS_TIMESTAMPS가 켜져 있어
     * occurredAt이 epoch 초 숫자(1796000523.456000000)로 나간다. 매퍼를 손으로 설정하지 않고 그 변환기에서 꺼낸다.
     * 시각은 수집기처럼 Claude 기록의 timestamp(밀리초, Z)를 OffsetDateTime.parse한 값이고, sidechain은 수집기에서 늘 true/false,
     * speed·serviceTier·entrypoint·sessionId는 null일 수 있고, 토큰은 0 이상 long(2^53을 넘는 값 포함)이다.
     */
    @Test
    void ingest_request_wire_is_what_the_worker_sends() throws Exception {
        ObjectMapper wire = new MappingJackson2HttpMessageConverter().getObjectMapper();
        var fractional = new ClaudeCodeUsageEvent("msg_01abc:req_01xyz", OffsetDateTime.parse("2026-11-30T01:02:03.456Z"),
                "SYMPHONY", "claude-opus-5-5", "fast", "standard", "cli", "0f8e6c1a-2b3d-4e5f-8a9b-0c1d2e3f4a5b", true,
                9_007_199_254_740_993L, 3_000_000_000L, 1_234_567L, 0L, Long.MAX_VALUE);
        var wholeSecond = new ClaudeCodeUsageEvent("msg_02abc", OffsetDateTime.parse("2026-11-30T01:05:00Z"),
                "DIRECT", "unknown", null, null, null, null, false,
                0L, 0L, 0L, 0L, 0L);
        var leadingZeroMillis = new ClaudeCodeUsageEvent("msg_03abc:req_03xyz", OffsetDateTime.parse("2026-11-30T23:59:59.001Z"),
                "DIRECT", "claude-sonnet-5-5", null, "priority", "sdk-ts", "session-3", false,
                12L, 345L, 0L, 6_789L, 10L);
        var req = new ClaudeCodeUsageBatchRequest("test-pc", 0, List.of(fractional, wholeSecond, leadingZeroMillis));
        String text = wire.writeValueAsString(req);
        // 숫자 시각이 이 골든의 핵심이다 - 매퍼 기본이 바뀌어 문자열로 나가면 여기서 알린다
        assertThat(text).contains("\"occurredAt\":1796000523.456000000");
        checkText("ingest-request-wire.json", text);
        String file = Files.readString(DIR.resolve("ingest-request-wire.json"), StandardCharsets.UTF_8);
        // API 쪽 매퍼가 같은 요청으로 읽는다(수집기 시각은 Z라 UTC로 맞추는 읽기와도 같다)
        assertThat(api.readValue(file, ClaudeCodeUsageBatchRequest.class)).isEqualTo(req);
    }

    // ---------- summary ----------

    /** 실제 UsageSummaryService.summary를 고정 입력(시계·집계 행·구독료·수집기)으로 돌린 예 하나. */
    @Test
    void summary_response_shape() throws Exception {
        UsageSummaryResponse res = summaryExample();
        // 모든 칸이 한 번은 나오는 예여야 한다
        assertThat(res.ratio()).isNotNull();
        assertThat(res.previous().ratio()).isNull();
        assertThat(res.byCategory()).hasSize(2);
        assertThat(res.byModel()).hasSizeGreaterThanOrEqualTo(2);
        assertThat(res.byModel()).anyMatch(m -> m.cost() == null);
        assertThat(res.coverage().unpricedModels()).isNotEmpty();
        assertThat(res.coverage().collectors()).hasSize(1);
        assertThat(res.coverage().earliestEventAt()).isNotNull();
        checkText("summary-response.json", render(res));
    }

    private UsageSummaryResponse summaryExample() throws Exception {
        UsageProperties props = boundProperties(ymlSources());
        UsagePriceBook book = new UsagePriceBook(props);

        // 2026-11-15 12:00 서울 - 11월(월 기간)이 진행 중이다. 직전 기간(10월)은 같은 경과 길이로 비교한다.
        Clock clock = Clock.fixed(Instant.parse("2026-11-15T03:00:00Z"), ZoneOffset.UTC);

        var repo = mock(ClaudeUsageReportRepository.class);
        when(repo.aggregate(any(), anyString(), anyList())).thenAnswer(inv -> {
            UsageWindow w = inv.getArgument(0);
            return w.from().getMonthValue() == 11 ? currentRows() : previousRows();
        });
        when(repo.collectors()).thenReturn(List.of(new CollectorStatus("test-pc",
                OffsetDateTime.of(2026, 11, 15, 2, 55, 0, 0, ZoneOffset.UTC),
                OffsetDateTime.of(2026, 11, 15, 2, 50, 30, 0, ZoneOffset.UTC), 3)));
        when(repo.earliestEventAt(any())).thenReturn(Optional.of(OffsetDateTime.of(2026, 10, 5, 0, 30, 0, 0, ZoneOffset.UTC)));

        // 구독료는 11월 1일부터만 있다 -> 11월은 ratio가 있고, 10월(직전 기간)은 구독료 없는 날이 있어 ratio가 null이다
        var fees = mock(UsageSubscriptionFeeService.class);
        when(fees.entries()).thenReturn(List.of(new FeeEntry(LocalDate.of(2026, 11, 1), new BigDecimal("200.00"))));

        Constructor<UsageSummaryService> ctor = UsageSummaryService.class.getDeclaredConstructor(
                ClaudeUsageReportRepository.class, UsagePriceBook.class, UsageSubscriptionFeeService.class,
                UsageProperties.class, Clock.class);
        ctor.setAccessible(true);
        return ctor.newInstance(repo, book, fees, props, clock).summary("month", "2026-11-15");
    }

    private static List<UsageAggRow> currentRows() {
        return List.of(
                row(LocalDate.of(2026, 11, 2), "SYMPHONY", "claude-opus-5-5", null, new UsageTokens(1_200_000, 300_000, 400_000, 0, 5_000_000)),
                row(LocalDate.of(2026, 11, 2), "DIRECT", "claude-sonnet-5-5-20261001", "standard", new UsageTokens(800_000, 150_000, 0, 100_000, 2_500_000)),
                row(LocalDate.of(2026, 11, 3), "DIRECT", "claude-opus-5-5", "fast", new UsageTokens(50_000, 20_000, 0, 0, 100_000)),
                row(LocalDate.of(2026, 11, 3), "SYMPHONY", "claude-mystery-9", null, new UsageTokens(7_000, 3_000, 0, 0, 0)),
                row(LocalDate.of(2026, 11, 10), "DIRECT", "claude-sonnet-5-5", null, new UsageTokens(90_000, 40_000, 0, 0, 300_000)));
    }

    private static List<UsageAggRow> previousRows() {
        return List.of(
                row(LocalDate.of(2026, 10, 5), "SYMPHONY", "claude-haiku-4-5", null, new UsageTokens(500_000, 100_000, 0, 0, 1_000_000)));
    }

    private static UsageAggRow row(LocalDate day, String category, String model, String speed, UsageTokens tokens) {
        return new UsageAggRow(LocalDateTime.of(day, LocalTime.MIDNIGHT), category, model, speed, List.of(), tokens);
    }

    // ---------- fee bodies ----------

    @Test
    void fee_bodies_shape() throws Exception {
        var req = new SubscriptionFeeRequest(LocalDate.of(2026, 11, 1), new BigDecimal("200.00"));
        checkText("fee-request.json", render(req));
        String file = Files.readString(DIR.resolve("fee-request.json"), StandardCharsets.UTF_8);
        SubscriptionFeeRequest read = api.readValue(file, SubscriptionFeeRequest.class);
        assertThat(read.effectiveFrom()).isEqualTo(req.effectiveFrom());
        assertThat(read.monthlyFee()).isEqualTo(req.monthlyFee());

        // 서비스가 저장 값으로 만드는 응답 - 시각은 UTC로 저장돼 있어도 +09:00으로 내보낸다. GET 목록은 이 객체의 배열이다.
        var fee = new UsageSubscriptionFee();
        ReflectionTestUtils.setField(fee, "id", 7L);
        fee.setEffectiveFrom(LocalDate.of(2026, 11, 1));
        fee.setMonthlyFee(new BigDecimal("200.00"));
        fee.setCurrency("USD");
        fee.setCreatedBy("admin");
        fee.setCreatedAt(OffsetDateTime.of(2026, 11, 15, 3, 0, 0, 0, ZoneOffset.UTC));
        var feeRepo = mock(UsageSubscriptionFeeRepository.class);
        when(feeRepo.findAllByOrderByEffectiveFromDesc()).thenReturn(List.of(fee));
        List<SubscriptionFeeView> views = new UsageSubscriptionFeeService(feeRepo).list();
        assertThat(views).hasSize(1);
        checkText("fee-view.json", render(views.get(0)));
    }

    // ---------- Java SQL 지문 ----------

    /**
     * Java 사용량 클래스가 실제로 실행하는 SQL과 구독료 매핑. usage-rs/tests/java_sql.rs가 이 파일을 검토 사본과 대조해,
     * Java SQL이 바뀌면 usage-rs/src/db.rs를 사람이 확인하기 전에는 Rust 시험이 실패한다.
     * 진짜 JdbcTemplate에 SqlRecorder(가짜 DataSource)를 꽂아 각 클래스를 그대로 부른다.
     */
    @Test
    void java_sql_matches_contract() throws Exception {
        SqlRecorder rec = new SqlRecorder();
        JdbcTemplate jdbc = new JdbcTemplate(rec.dataSource());
        ClaudeCodeUsageEventStore store = new ClaudeCodeUsageEventStore(jdbc);
        ClaudeUsageReportRepository report = new ClaudeUsageReportRepository(jdbc);

        ArrayNode statements = api.createArrayNode();
        List<ClaudeCodeUsageEvent> two = ingestRequest().events();
        capture(statements, "ClaudeCodeUsageEventStore.upsert(1 event)", rec, () -> store.upsert("test-pc", two.subList(0, 1)));
        capture(statements, "ClaudeCodeUsageEventStore.upsert(2 events)", rec, () -> store.upsert("test-pc", two));
        capture(statements, "ClaudeCodeUsageEventStore.touchCollector", rec,
                () -> store.touchCollector("test-pc", OffsetDateTime.of(2026, 11, 15, 1, 2, 3, 0, ZoneOffset.UTC), 1));

        UsageWindow window = new UsageWindow(ZonedDateTime.of(2026, 11, 1, 0, 0, 0, 0, ZoneOffset.UTC),
                ZonedDateTime.of(2026, 11, 2, 0, 0, 0, 0, ZoneOffset.UTC));
        capture(statements, "ClaudeUsageReportRepository.aggregate(0 thresholds)", rec, () -> report.aggregate(window, "day", List.of()));
        capture(statements, "ClaudeUsageReportRepository.aggregate(1 threshold)", rec,
                () -> report.aggregate(window, "day", List.of(200_000L)));
        capture(statements, "ClaudeUsageReportRepository.aggregate(2 thresholds)", rec,
                () -> report.aggregate(window, "day", List.of(200_000L, 1_000_000L)));
        capture(statements, "ClaudeUsageReportRepository.collectors", rec, report::collectors);
        capture(statements, "ClaudeUsageReportRepository.earliestEventAt", rec,
                () -> report.earliestEventAt(OffsetDateTime.of(2026, 10, 1, 0, 0, 0, 0, ZoneOffset.UTC)));

        ObjectNode root = api.createObjectNode();
        root.set("statements", statements);
        root.set("feeEntity", feeEntity());
        ArrayNode methods = root.putArray("feeRepositoryMethods");
        Arrays.stream(UsageSubscriptionFeeRepository.class.getDeclaredMethods()).map(Method::getName).sorted().forEach(methods::add);
        checkText("java-sql.json", render(root));
    }

    @Test
    void java_sql_capture_covers_every_public_method() {
        String hint = "사용량 SQL 클래스에 메서드가 생겼다/없어졌다 — java_sql_matches_contract에 그 호출을 더하라";
        assertThat(publicMethodNames(ClaudeCodeUsageEventStore.class)).as(hint).containsExactlyInAnyOrder("upsert", "touchCollector");
        assertThat(publicMethodNames(ClaudeUsageReportRepository.class)).as(hint)
                .containsExactlyInAnyOrder("aggregate", "collectors", "earliestEventAt");
    }

    private static Set<String> publicMethodNames(Class<?> type) {
        return Arrays.stream(type.getDeclaredMethods())
                .filter(m -> Modifier.isPublic(m.getModifiers()) && !Modifier.isStatic(m.getModifiers()) && !m.isSynthetic())
                .map(Method::getName).collect(Collectors.toSet());
    }

    private static void capture(ArrayNode out, String source, SqlRecorder rec, Runnable call) {
        rec.take();
        call.run();
        List<String> sql = rec.take();
        assertThat(sql).as(source + " 이 실행한 SQL").isNotEmpty();
        for (String s : sql) {
            ObjectNode n = out.addObject();
            n.put("source", source);
            n.put("sql", s);
        }
    }

    /** 표·열 이름·정밀도는 어노테이션에서, 필드 선언 순서대로. 어노테이션에 있는 속성만 싣는다. */
    private ObjectNode feeEntity() {
        Table table = UsageSubscriptionFee.class.getAnnotation(Table.class);
        ObjectNode out = api.createObjectNode();
        out.put("table", table.schema() + "." + table.name());
        ArrayNode columns = out.putArray("columns");
        for (Field f : UsageSubscriptionFee.class.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) || f.isSynthetic()) continue;
            ObjectNode c = columns.addObject();
            c.put("field", f.getName());
            Column col = f.getAnnotation(Column.class);
            c.put("column", col != null && !col.name().isEmpty() ? col.name() : f.getName());
            if (f.isAnnotationPresent(Id.class)) c.put("id", true);
            GeneratedValue gen = f.getAnnotation(GeneratedValue.class);
            if (gen != null) c.put("generation", gen.strategy().name());
            if (col != null) {
                c.put("nullable", col.nullable());
                if (f.getType() == String.class) c.put("length", col.length());
                if (col.precision() != 0) c.put("precision", col.precision());
                if (col.scale() != 0) c.put("scale", col.scale());
            }
        }
        return out;
    }

    // ---------- helpers ----------

    /** 들여쓰기 2칸·LF·끝 줄바꿈. 값은 객체에서 곧바로 써서(트리를 거치지 않아) BigDecimal 자릿수를 그대로 둔다. */
    private String render(Object value) throws IOException {
        DefaultIndenter indenter = new DefaultIndenter("  ", "\n");
        DefaultPrettyPrinter printer = new DefaultPrettyPrinter()
                .withSeparators(Separators.createDefaultInstance().withObjectFieldValueSpacing(Separators.Spacing.AFTER))
                .withObjectIndenter(indenter).withArrayIndenter(indenter);
        return api.writer(printer).writeValueAsString(value) + "\n";
    }

    private void checkText(String file, String expected) throws IOException {
        Path p = DIR.resolve(file);
        if (UPDATE) {
            Files.createDirectories(p.getParent());
            Files.write(p, expected.getBytes(StandardCharsets.UTF_8));
        }
        assertThat(p).as(file + " 없음 - " + HINT).exists();
        String actual = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
        assertThat(actual).as(file + " 에 CR이 있다 - LF만 써야 한다").doesNotContain("\r");
        assertThat(actual).as(file + " - " + HINT).isEqualTo(expected);
    }
}
