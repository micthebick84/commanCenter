package com.hamonsoft.netismaker.workrecord;

/** 수신 체인의 신원. 사용자와 PC 이름은 언제나 토큰에서 온다 — 본문 값은 믿지 않는다. */
public record DevicePrincipal(long deviceId, String userId, String pcName) {
}
