package com.hamonsoft.netismaker.service.deploytool;

import com.hamonsoft.netismaker.dto.DeployToolRequest;
import com.hamonsoft.netismaker.service.TaskException;
import org.springframework.http.HttpStatus;

import java.util.regex.Pattern;

/**
 * 배포 작업 도구 인자 검사·기본값 (스펙 2026-10-28 §4.3, 판정 R2). 인터뷰 서비스의 `checkDeployArgs`와 같은 규칙이다 —
 * 한쪽을 고치면 다른 쪽도 고친다. 어긋나면 {@link TaskException}(400)이고 문구는 인자 이름과 허용 모양을 담는다.
 * 돌려주는 요청은 그 도구가 쓰지 않는 칸을 null로 비운다(호출자가 남은 값을 잘못 읽지 않게).
 * 정규식은 {@code matches()}로 문자열 전체에 맞춘다 — {@code find()}의 `$`는 끝 줄바꿈 앞에서도 맞아 `"10m\n"`이 지나간다.
 */
public final class DeployToolArgs {

    public static final String STATUS = "status";
    public static final String LOGS = "logs";
    public static final String HTTP_GET = "http_get";

    static final String GET = "GET";
    static final String HEAD = "HEAD";

    private static final Pattern SINCE = Pattern.compile("\\d{1,4}[smh]");

    /** 스펙 §4.3 path 규칙 — 여기에 더해 `%` 뒤는 16진수 두 자리여야 한다(판정 R2, {@link #percentEncodingOk}). */
    private static final Pattern PATH = Pattern.compile("/[A-Za-z0-9._~!$&'()*+,;=:@%/?-]{0,2000}");

    private DeployToolArgs() {
    }

    /** 인자를 검사하고 기본값을 채운다. tool이 셋 중 하나가 아니거나 인자가 틀리면 400. */
    public static DeployToolRequest normalize(DeployToolRequest req) {
        String tool = req == null ? null : req.tool();
        if (STATUS.equals(tool)) {
            return new DeployToolRequest(STATUS, null, null, null, null, null);
        }
        if (LOGS.equals(tool)) {
            int tail = req.tail() == null ? DeployToolLimits.DEFAULT_TAIL : req.tail();
            if (tail < 1 || tail > DeployToolLimits.MAX_TAIL) {
                throw badRequest("tail은 1~" + DeployToolLimits.MAX_TAIL + " 사이 정수여야 합니다");
            }
            String since = req.since();
            if (since != null && !SINCE.matcher(since).matches()) {
                throw badRequest("since는 숫자 1~4자리 뒤에 s·m·h 중 하나여야 합니다(예: 30s, 10m, 2h)");
            }
            boolean timestamps = Boolean.TRUE.equals(req.timestamps());
            return new DeployToolRequest(LOGS, tail, since, timestamps, null, null);
        }
        if (HTTP_GET.equals(tool)) {
            String path = req.path();
            if (path == null || !PATH.matcher(path).matches() || !percentEncodingOk(path)) {
                throw badRequest("path는 /로 시작하는 2001자 이하 경로여야 합니다"
                        + "(영문·숫자와 ._~!$&'()*+,;=:@%/?- 만, %는 뒤에 16진수 두 자리)");
            }
            String method = req.method() == null ? GET : req.method();
            if (!GET.equals(method) && !HEAD.equals(method)) {
                throw badRequest("method는 GET 또는 HEAD여야 합니다");
            }
            return new DeployToolRequest(HTTP_GET, null, null, null, path, method);
        }
        throw badRequest("tool은 status·logs·http_get 중 하나여야 합니다");
    }

    /**
     * 모든 `%` 뒤에 16진수 두 자리가 오는지. 정규식 `(?:[^%]|%XX)*`로 쓰지 않는 이유: 자바 정규식은 갈래가 있는 반복을
     * 되부름으로 돌아 2000자 경로에서 스택이 깊어진다.
     */
    private static boolean percentEncodingOk(String path) {
        for (int i = 0; i < path.length(); i++) {
            if (path.charAt(i) != '%') continue;
            if (i + 2 >= path.length() || !isHex(path.charAt(i + 1)) || !isHex(path.charAt(i + 2))) return false;
            i += 2;
        }
        return true;
    }

    private static boolean isHex(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    private static TaskException badRequest(String message) {
        return new TaskException(HttpStatus.BAD_REQUEST, message);
    }
}
