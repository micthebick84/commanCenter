package com.hamonsoft.netismaker.util;

import java.util.Set;

/**
 * 요청이 같은 PC에서 왔는지 — TCP 상대 주소 문자열이 루프백일 때만 참이다 (스펙 2026-12-18 §5.1).
 * 인터뷰 claim이 평문 DB 접속정보를 실을지 정할 때 쓴다. 이름 조회(DNS)는 하지 않는다 — 호스트 이름·빈 값은 거짓.
 * 상대 주소는 {@code HttpServletRequest.getRemoteAddr()}의 값을 그대로 넘긴다(전달 헤더 처리 설정이 없어 헤더로 바뀌지 않는다).
 */
public final class LoopbackAddresses {

    /** Tomcat이 돌려주는 루프백 표기 — IPv4, IPv6 짧은 꼴, IPv6 긴 꼴. */
    private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1");

    private LoopbackAddresses() {
    }

    public static boolean isLoopback(String remoteAddr) {
        return remoteAddr != null && LOOPBACK.contains(remoteAddr);
    }
}
