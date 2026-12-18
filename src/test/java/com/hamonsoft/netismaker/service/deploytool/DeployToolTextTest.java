package com.hamonsoft.netismaker.service.deploytool;

import com.hamonsoft.netismaker.entity.EnvVar;
import com.hamonsoft.netismaker.service.applog.SecretMasker;
import com.hamonsoft.netismaker.service.deploytool.DeployToolText.Rendered;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 배포 작업 도구 결과 글 — 두 출력 합치기·가리기·자르기 (스펙 2026-10-28 §4.3·§7.2). */
class DeployToolTextTest {

    private static final SecretMasker NONE = SecretMasker.of(List.of(), Map.of());
    private static final String SECRET = "s3cret-value-123";
    private static final SecretMasker MASK = SecretMasker.of(List.of(new EnvVar("DB_PASSWORD", SECRET, true)), Map.of());

    private static String ts(int nanos) {
        return String.format("2026-12-18T01:00:00.%09dZ", nanos);
    }

    @Test
    void 두_출력을_시각_순서로_합친다() {
        List<String> out = List.of(ts(1) + " A", ts(3) + " C");
        List<String> err = List.of(ts(2) + " B");

        assertThat(DeployToolText.logs(out, err, false, NONE)).isEqualTo(new Rendered("A\nB\nC", false));
        assertThat(DeployToolText.logs(out, err, true, NONE))
                .isEqualTo(new Rendered(ts(1) + " A\n" + ts(2) + " B\n" + ts(3) + " C", false));
    }

    @Test
    void 같은_시각이면_각_출력의_순서를_지킨다() {
        // 같은 시각: stdout 먼저, 각 출력 안의 순서는 그대로
        assertThat(DeployToolText.logs(
                List.of(ts(1) + " o1", ts(1) + " o2"), List.of(ts(1) + " e1", ts(1) + " e2"), false, NONE).text())
                .isEqualTo("o1\no2\ne1\ne2");
        // 한 출력 안에서 시각이 거꾸로 와도 그 출력 안의 순서는 바꾸지 않는다
        assertThat(DeployToolText.logs(
                List.of(ts(1) + " o1"), List.of(ts(2) + " e1", ts(1) + " e2"), false, NONE).text())
                .isEqualTo("o1\ne1\ne2");
        // 시각이 없는 줄은 자기 출력의 바로 앞 줄을 따라간다
        assertThat(DeployToolText.logs(
                List.of(ts(1) + " a", "\tat com.example.Foo(Foo.java:1)", ts(3) + " c"), List.of(ts(2) + " b"), false, NONE)
                .text())
                .isEqualTo("a\n\tat com.example.Foo(Foo.java:1)\nb\nc");
        // 출력 첫 줄에 시각이 없으면 맨 앞에 둔다
        assertThat(DeployToolText.logs(List.of(ts(5) + " o"), List.of("docker says hi", ts(9) + " e"), false, NONE).text())
                .isEqualTo("docker says hi\no\ne");
    }

    @Test
    void 줄마다_CR과_색_코드를_지운다() {
        assertThat(DeployToolText.logs(List.of(ts(1) + " \u001b[31mERROR\u001b[0m x\r"), List.of(), false, NONE).text())
                .isEqualTo("ERROR x");
    }

    @Test
    void 상한을_넘으면_최신_줄을_남긴다() {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < 3000; i++) out.add(ts(i) + " l" + i);

        Rendered r = DeployToolText.logs(out, List.of(), false, NONE);

        String[] lines = r.text().split("\n", -1);
        assertThat(r.truncated()).isTrue();
        assertThat(lines).hasSize(2000);
        assertThat(lines[0]).isEqualTo("l1000");
        assertThat(lines[1999]).isEqualTo("l2999");

        // 64KB 초과도 줄 단위로 앞에서 버린다: 1000자 × 100줄 → 65줄(65×1000 + 64 ≤ 65536 < 66×1000 + 65)
        List<String> wide = new ArrayList<>();
        for (int i = 0; i < 100; i++) wide.add(ts(i) + " " + String.format("%04d", i) + "w".repeat(996));
        Rendered w = DeployToolText.logs(wide, List.of(), false, NONE);
        String[] wl = w.text().split("\n", -1);
        assertThat(w.truncated()).isTrue();
        assertThat(wl).hasSize(65);
        assertThat(wl[0]).startsWith("0035");
        assertThat(w.text().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(65536);

        // UTF-8 바이트로 센다: 한글 1000자(3000바이트) × 30줄 → 21줄(21×3000 + 20 ≤ 65536 < 22×3000 + 21)
        List<String> korean = new ArrayList<>();
        for (int i = 0; i < 30; i++) korean.add(ts(i) + " " + "가".repeat(1000));
        Rendered k = DeployToolText.logs(korean, List.of(), false, NONE);
        assertThat(k.text().split("\n", -1)).hasSize(21);
        assertThat(k.text().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(65536);
        assertThat(k.truncated()).isTrue();
    }

    @Test
    void 상한_안이면_잘리지_않음() {
        Rendered r = DeployToolText.logs(List.of(ts(1) + " a"), List.of(ts(2) + " b"), false, NONE);
        assertThat(r.truncated()).isFalse();
        assertThat(DeployToolText.logs(List.of(), List.of(), false, NONE)).isEqualTo(new Rendered("", false));
    }

    @Test
    void 긴_줄은_4000자에서_잘린다() {
        Rendered r = DeployToolText.logs(List.of(ts(1) + " " + "z".repeat(5000)), List.of(), false, NONE);

        assertThat(r.text()).isEqualTo("z".repeat(4000) + "…(잘림)");
        assertThat(r.truncated()).isTrue();
    }

    @Test
    void 비밀이_잘리는_경계에_걸려도_반쪽이_남지_않는다() {
        // 로그 한 줄: 비밀이 4000자 경계(3995자 뒤)에 걸린다 — 먼저 자르면 "s3cre"가 남는다
        String logLine = ts(1) + " " + "x".repeat(3995) + SECRET + " tail";
        Rendered log = DeployToolText.logs(List.of(logLine), List.of(), true, MASK);
        assertThat(log.text()).doesNotContain("s3cret").doesNotContain("s3c").contains("••••");

        // HTTP 글: 비밀이 64KB(65536바이트) 경계에 걸친다 — 바이트로 먼저 자르고 가리면 "s3cret"이 남는다
        StringBuilder http = new StringBuilder();
        for (int i = 0; i < 655; i++) http.append("y".repeat(99)).append('\n'); // 65500바이트
        http.append("a".repeat(30)).append(SECRET).append(" end\n");          // 비밀은 65530바이트부터
        http.append("after\n");
        Rendered head = DeployToolText.head(http.toString(), MASK);
        assertThat(head.text()).doesNotContain("s3cret").doesNotContain("s3c");
        assertThat(head.text().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(65536);
        assertThat(head.truncated()).isTrue();

        // 상한 안에서도 HTTP 글의 비밀을 가린다(헤더 줄)
        assertThat(DeployToolText.head("HTTP 200\nset-cookie: SESSION=" + SECRET + "; Path=/\n\nbody", MASK))
                .isEqualTo(new Rendered("HTTP 200\nset-cookie: SESSION=••••; Path=/\n\nbody", false));

        // 저장된 배포 로그도 가린다
        Rendered tail = DeployToolText.tail("build ok\npassword=" + SECRET + "\n", 200, MASK);
        assertThat(tail.text()).doesNotContain("s3c").isEqualTo("build ok\npassword=••••");
    }

    @Test
    void 본문_절단_경계에_걸친_비밀은_마지막_줄과_함께_버린다() {
        // 리뷰 재현: 262133자 한 줄 + "token=s3cret-value-123…"을 262144바이트에서 끊으면 끝 줄이 "token=s3cr"
        byte[] full = ("a".repeat(262133) + "\ntoken=" + SECRET + "\nmore\n").getBytes(StandardCharsets.UTF_8);
        String cut = new String(full, 0, 262144, StandardCharsets.UTF_8);
        assertThat(cut).endsWith("token=s3cr");

        Rendered r = DeployToolText.head(cut, true, MASK);

        assertThat(r.text()).doesNotContain("s3cr").doesNotContain("token");
        assertThat(r.text()).isEqualTo("a".repeat(4000) + "…(잘림)");
        assertThat(r.truncated()).isTrue();
        // 잘리지 않은 입력이라고 하면 같은 글의 마지막 줄을 남긴다(가리기 값과 안 맞아 반쪽이 보이는 것을 확인)
        assertThat(DeployToolText.head(cut, false, MASK).text()).endsWith("token=s3cr");
    }

    @Test
    void 끝나지_않은_줄이_4000자_조금_넘어도_반쪽_비밀이_보이지_않는다() {
        // 3995자 뒤에서 비밀이 시작해 끊긴 줄(4005자) — 4000자 기준으로 남기면 "s3cre"가 보인다
        String cut = "HTTP 200\n" + "x".repeat(3995) + "s3cret-val";

        Rendered r = DeployToolText.head(cut, true, MASK);

        assertThat(r.text()).isEqualTo("HTTP 200").doesNotContain("s3c");
        assertThat(r.truncated()).isTrue();
    }

    @Test
    void 한_줄짜리_긴_본문은_끊겨도_4000자에서_잘라_남긴다() {
        // 줄바꿈 없는 압축 JSON 같은 본문 — 버리면 본문이 통째로 사라진다
        byte[] json = ("{\"items\":[" + "{\"k\":\"v\"},".repeat(40000)).getBytes(StandardCharsets.UTF_8);
        String cut = new String(json, 0, 262144, StandardCharsets.UTF_8);

        Rendered r = DeployToolText.head("HTTP 200\n\n" + cut, true, MASK);

        assertThat(r.text()).isEqualTo("HTTP 200\n\n" + cut.substring(0, 4000) + "…(잘림)");
        assertThat(r.truncated()).isTrue();

        // 끊긴 자리에서 쪼개진 한글이 U+FFFD가 되어도 4000자 뒤라 보이지 않는다
        byte[] korean = "가".repeat(100000).getBytes(StandardCharsets.UTF_8);
        String brokenTail = new String(korean, 0, 262144, StandardCharsets.UTF_8); // 262144 = 3×87381 + 1
        assertThat(brokenTail).endsWith("�");
        Rendered k = DeployToolText.head(brokenTail, true, NONE);
        assertThat(k.text()).isEqualTo("가".repeat(4000) + "…(잘림)").doesNotContain("�");
    }

    @Test
    void 끊긴_본문이라도_줄바꿈에서_끝났으면_줄을_버리지_않는다() {
        assertThat(DeployToolText.head("a\nb\n", true, NONE)).isEqualTo(new Rendered("a\nb", true));
        assertThat(DeployToolText.head("a\nlast", false, NONE)).isEqualTo(new Rendered("a\nlast", false));
        assertThat(DeployToolText.head("a\nlast", NONE)).isEqualTo(new Rendered("a\nlast", false));
        assertThat(DeployToolText.head("only partial", true, NONE)).isEqualTo(new Rendered("", true));
    }

    @Test
    void HTTP_글은_앞을_남긴다() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 3000; i++) sb.append("h").append(i).append("\r\n");

        Rendered r = DeployToolText.head(sb.toString(), NONE);

        String[] lines = r.text().split("\n", -1);
        assertThat(lines).hasSize(2000);
        assertThat(lines[0]).isEqualTo("h0");
        assertThat(lines[1999]).isEqualTo("h1999");
        assertThat(r.truncated()).isTrue();
        assertThat(DeployToolText.head("HTTP 200\n\nok", NONE)).isEqualTo(new Rendered("HTTP 200\n\nok", false));
    }

    @Test
    void 저장된_배포_로그는_끝_N줄() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 300; i++) sb.append("step ").append(i).append('\n');

        Rendered r = DeployToolText.tail(sb.toString(), 200, NONE);

        String[] lines = r.text().split("\n", -1);
        assertThat(lines).hasSize(200);
        assertThat(lines[0]).isEqualTo("step 100");
        assertThat(lines[199]).isEqualTo("step 299");
        assertThat(DeployToolText.tail(null, 200, NONE)).isEqualTo(new Rendered("", false));
        assertThat(DeployToolText.tail("  \n", 200, NONE)).isEqualTo(new Rendered("", false));
    }
}
