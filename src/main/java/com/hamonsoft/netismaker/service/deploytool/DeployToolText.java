package com.hamonsoft.netismaker.service.deploytool;

import com.hamonsoft.netismaker.service.applog.AppLogLine;
import com.hamonsoft.netismaker.service.applog.AppLogLines;
import com.hamonsoft.netismaker.service.applog.SecretMasker;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 배포 작업 도구가 Claude에게 돌려줄 글 (스펙 2026-10-28 §4.3·§7.2). 한 줄은 앱 로그 카드와 같은 규칙
 * ({@link AppLogLines}: 끝 `\r`·ANSI 색 코드 제거 → 비밀 가리기 → 4000자에서 자르고 `…(잘림)`)으로 만든다 — <b>가린 뒤에 자른다</b>.
 * 전체 상한은 {@link DeployToolLimits#MAX_TEXT_LINES}줄·{@link DeployToolLimits#MAX_TEXT_BYTES}바이트(UTF-8, 줄 사이 `\n` 포함)이고
 * 줄 단위로만 버린다 — 한 줄은 4000자로 묶여 있어 상한 안에 늘 여러 줄이 들어가고, 글자나 가린 표시가 반쪽으로 잘리지 않는다.
 * 로그({@link #logs}·{@link #tail})는 끝(최신)을, HTTP 글({@link #head})은 앞을 남긴다.
 * {@code truncated}는 이 클래스가 무엇이든 버렸을 때(줄을 버렸거나 남긴 줄을 4000자에서 잘랐을 때) 참이다 — docker 출력이 이미
 * 잘렸는지({@code DockerCommand.Output.truncated})는 모르므로 호출자가 함께 OR한다.
 */
public final class DeployToolText {

    /** 돌려줄 글과 잘렸는지. */
    public record Rendered(String text, boolean truncated) {
    }

    /** 합치기 열쇠(docker 시각, 없으면 같은 출력의 앞 줄 것)와 만든 줄. */
    private record Entry(String key, String text, boolean cut) {
    }

    private static final int MAX_LINE = DeployToolLimits.MAX_LINE_CHARS;

    private DeployToolText() {
    }

    /**
     * `docker logs --timestamps`의 두 출력을 시각 순서로 합친다. docker 시각은 자릿수가 고정(RFC3339 나노초)이라 문자열 비교로
     * 순서를 정한다. 두 포인터 병합이라 한 출력 안의 순서는 절대 바꾸지 않고, 시각이 같으면 stdout을 먼저 둔다. 시각이 없는 줄은
     * 같은 출력의 바로 앞 줄을 따라가고, 출력 첫 줄이면 맨 앞에 둔다. 상한을 넘으면 앞(오래된 줄)부터 통째로 버린다.
     *
     * @param timestamps false면 시각 접두를 떼고, true면 `시각 본문`으로 둔다
     */
    public static Rendered logs(List<String> out, List<String> err, boolean timestamps, SecretMasker masker) {
        List<Entry> merged = merge(dockerEntries(out, "out", timestamps, masker),
                dockerEntries(err, "err", timestamps, masker));
        return keepLast(merged);
    }

    /**
     * 저장된 배포 로그(`task.deploy_log`)의 끝 lines줄. 전체를 먼저 가린 뒤(여러 줄에 걸친 비밀 값도 통째로 가린다) 줄로 나눠
     * 끝 lines줄을 고르고, 줄마다 {@link AppLogLines#toInfo}로 정리·자른다. null·공백뿐이면 빈 글.
     * 요청한 lines줄보다 로그가 길어 앞을 안 보여 주는 것은 {@code truncated}로 치지 않는다(요청한 만큼 준 것이다).
     */
    public static Rendered tail(String stored, int lines, SecretMasker masker) {
        if (stored == null || stored.isBlank() || lines <= 0) return new Rendered("", false);
        List<String> raw = splitLines(masker.mask(stored));
        List<String> last = raw.subList(Math.max(0, raw.size() - lines), raw.size());
        List<Entry> entries = new ArrayList<>(last.size());
        for (String r : last) entries.add(infoEntry(r, masker));
        return keepLast(entries);
    }

    /** 잘리지 않은 HTTP 응답 글 — {@code head(text, false, masker)}와 같다. */
    public static Rendered head(String text, SecretMasker masker) {
        return head(text, false, masker);
    }

    /**
     * HTTP 응답 글(상태·헤더·본문). 전체를 먼저 가린 뒤 줄로 나눠 줄마다 정리·자르고, 앞에서부터 상한까지 남긴다.
     * null·빈 글이면 빈 글.
     * <p>
     * inputTruncated(본문을 256KB에서 끊어 받음)면 글 끝이 바이트 경계에서 잘려 있다 — 거기 걸친 비밀은 반쪽이라 가리기 값과
     * 맞지 않아 그대로 남고, 다중 바이트 글자도 쪼개져 U+FFFD가 된다. 그래서 끝 `\n` 뒤의 마지막(끝나지 않은) 줄을 버린다.
     * 다만 그 줄이 정리·가린 뒤 2×4000자 이상이면 버리지 않는다(한 줄짜리 압축 JSON 본문이 통째로 사라지지 않게): 보이는 것은
     * 앞 4000자뿐이고, 끝에 걸친 반쪽 조각은 그 비밀 값(4000자 이하)보다 짧아 4000자 뒤에서 시작하므로 보이지 않는다.
     * 4000자를 기준으로 하면 4001~7999자 줄에서 조각이 4000자 안으로 들어올 수 있다(예: 3995자 뒤의 "s3cre").
     * 결과 {@code truncated}는 참이다.
     */
    public static Rendered head(String text, boolean inputTruncated, SecretMasker masker) {
        if (text == null || text.isEmpty()) return new Rendered("", inputTruncated);
        String masked = masker.mask(text);
        List<String> raw = splitLines(masked);
        if (inputTruncated && !masked.endsWith("\n") && !raw.isEmpty()) {
            String partial = raw.get(raw.size() - 1);
            // 자르지 않은 길이(정리·가린 뒤) — 화면에 보이는 앞 4000자가 이 줄의 어디까지인지를 같은 기준으로 잰다
            int visibleLength = AppLogLines.toInfo(partial, masker, Integer.MAX_VALUE).length();
            if (visibleLength < 2 * MAX_LINE) raw.remove(raw.size() - 1);
        }
        List<String> kept = new ArrayList<>();
        int bytes = 0;
        boolean truncated = inputTruncated;
        for (String r : raw) {
            Entry e = infoEntry(r, masker);
            int next = bytes + utf8Length(e.text()) + (kept.isEmpty() ? 0 : 1);
            if (kept.size() >= DeployToolLimits.MAX_TEXT_LINES || next > DeployToolLimits.MAX_TEXT_BYTES) {
                truncated = true;
                break;
            }
            kept.add(e.text());
            bytes = next;
            truncated |= e.cut();
        }
        return new Rendered(String.join("\n", kept), truncated);
    }

    // ---- 내부 ----

    private static List<Entry> dockerEntries(List<String> raws, String stream, boolean timestamps, SecretMasker masker) {
        if (raws == null || raws.isEmpty()) return List.of();
        List<Entry> entries = new ArrayList<>(raws.size());
        String prevKey = ""; // 출력 첫 줄에 시각이 없으면 맨 앞
        for (String raw : raws) {
            AppLogLine line = AppLogLines.toLine(raw, stream, masker, MAX_LINE);
            if (line == null) {
                Entry info = infoEntry(raw, masker);
                entries.add(new Entry(prevKey, info.text(), info.cut()));
                continue;
            }
            prevKey = line.ts();
            String text = !timestamps ? line.text()
                    : line.text().isEmpty() ? line.ts() : line.ts() + " " + line.text();
            entries.add(new Entry(line.ts(), text, line.text().length() > MAX_LINE));
        }
        return entries;
    }

    /** 시각 없는 한 줄: 끝 `\r`·ANSI 제거 → 가리기 → 자르기. 잘렸으면 길이가 상한을 넘는다(`…(잘림)`이 붙으므로). */
    private static Entry infoEntry(String raw, SecretMasker masker) {
        String text = AppLogLines.toInfo(raw, masker, MAX_LINE);
        return new Entry("", text, text.length() > MAX_LINE);
    }

    /** 두 포인터 병합 — 열쇠가 같으면 a(stdout) 먼저, 각 목록 안의 순서는 그대로. */
    private static List<Entry> merge(List<Entry> a, List<Entry> b) {
        List<Entry> merged = new ArrayList<>(a.size() + b.size());
        int i = 0;
        int j = 0;
        while (i < a.size() && j < b.size()) {
            if (a.get(i).key().compareTo(b.get(j).key()) <= 0) {
                merged.add(a.get(i++));
            } else {
                merged.add(b.get(j++));
            }
        }
        while (i < a.size()) merged.add(a.get(i++));
        while (j < b.size()) merged.add(b.get(j++));
        return merged;
    }

    /** 끝에서부터 상한까지 남긴다. 줄을 버렸거나 남긴 줄 중 잘린 것이 있으면 truncated. */
    private static Rendered keepLast(List<Entry> entries) {
        List<String> kept = new ArrayList<>();
        int bytes = 0;
        boolean truncated = false;
        for (int i = entries.size() - 1; i >= 0; i--) {
            Entry e = entries.get(i);
            int next = bytes + utf8Length(e.text()) + (kept.isEmpty() ? 0 : 1);
            if (kept.size() >= DeployToolLimits.MAX_TEXT_LINES || next > DeployToolLimits.MAX_TEXT_BYTES) {
                truncated = true;
                break;
            }
            kept.add(e.text());
            bytes = next;
            truncated |= e.cut();
        }
        Collections.reverse(kept);
        return new Rendered(String.join("\n", kept), truncated);
    }

    /** `\n`으로만 나눈다(본문 중간의 `\r`은 줄 정리가 끝에서만 지운다). 끝 `\n` 뒤의 빈 조각은 줄이 아니다. */
    private static List<String> splitLines(String text) {
        List<String> lines = new ArrayList<>();
        int from = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                lines.add(text.substring(from, i));
                from = i + 1;
            }
        }
        if (from < text.length()) lines.add(text.substring(from));
        return lines;
    }

    /** UTF-8 바이트 수(인코딩하지 않고 센다). 짝 없는 서로게이트는 3바이트로 넉넉히 센다. */
    static int utf8Length(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                n += 1;
            } else if (c < 0x800) {
                n += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) {
                n += 4;
                i++;
            } else {
                n += 3;
            }
        }
        return n;
    }
}
