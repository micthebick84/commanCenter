package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.util.SecretMasks;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PC에서 온 글(제목·요약·커밋 제목)을 저장하기 전에 가리고, 공백을 정리하고, 코드포인트 수로 자른다.
 * 플러그인도 같은 일을 한다 — 두 구현은 claude-plugin/symphony-record/contract/secret-mask.json이 묶는다.
 * 무늬는 두 언어에서 뜻이 같은 것만 쓴다.
 */
public final class WorkRecordMasker {

    /**
     * 공백으로 보는 글자(정규식 문자 모둠의 속). 언어마다 {@code \s}가 달라 직접 적는다.
     * 제어 문자와 짝 없는 대리 문자도 넣는다 — DB에 그대로 들어갈 수 없다.
     */
    private static final String SPACE = "\\x00-\\x20\\x7F-\\x9F\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029"
            + "\\u202F\\u205F\\u3000\\uFEFF\\uD800-\\uDFFF";

    /** URL의 사용자 칸 전체. 토큰만 있는 {@code https://토큰@host}도 가린다. */
    private static final Pattern URL_USER = Pattern.compile("(?<=://)[^/?#" + SPACE + "]+@");

    /** 직접 작업 PC 토큰({@code WorkRecordDeviceService}의 앞머리). 짧은 식별자(swr_config 등)는 두려고 20자부터. */
    private static final Pattern DEVICE_TOKEN = Pattern.compile("swr_[A-Za-z0-9_-]{20,}");

    /** {@code 키=값}·{@code 키: 값}. 값은 따옴표 안 전체 또는 다음 공백까지. */
    private static final Pattern ASSIGNMENT = Pattern.compile(
            "((?:password|passwd|pwd|secret[_-]?key|secret|token|api[_-]?key|access[_-]?key|비밀번호|패스워드|암호)"
                    + "[\"']?[" + SPACE + "]*(?:[:=：]+>?)[" + SPACE + "]*)"
                    + "(?:\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[^" + SPACE + "]+)",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern SPACES = Pattern.compile("[" + SPACE + "]+");

    private WorkRecordMasker() {}

    /**
     * {@code 키=값}의 값을 가린다. PC가 가린 글을 API가 한 번 더 가리므로 이미 {@code ***}로 시작하는 값은 그대로 두고,
     * 그 뒤에 붙은 글은 이어서 다시 살핀다.
     */
    private static String maskAssignments(String s) {
        Matcher m = ASSIGNMENT.matcher(s);
        StringBuilder out = new StringBuilder();
        int copied = 0;
        int from = 0;
        while (m.find(from)) {
            if (s.startsWith("***", m.end(1))) {
                from = m.end(1) + 3;
                continue;
            }
            out.append(s, copied, m.end(1)).append("***");
            copied = m.end();
            from = m.end();
        }
        return out.append(s, copied, s.length()).toString();
    }

    /** 가리고 → 공백 정리 → 자르기. 남는 글이 없으면 null. */
    public static String clean(String text, int maxCodePoints) {
        if (text == null) return null;
        String s = SecretMasks.maskUrlAndTokens(text);
        s = URL_USER.matcher(s).replaceAll("***@");
        s = DEVICE_TOKEN.matcher(s).replaceAll("***");
        s = maskAssignments(s);
        s = SPACES.matcher(s).replaceAll(" ").strip();
        if (s.codePointCount(0, s.length()) > maxCodePoints) {
            s = s.substring(0, s.offsetByCodePoints(0, maxCodePoints)).strip();
        }
        return s.isEmpty() ? null : s;
    }
}
