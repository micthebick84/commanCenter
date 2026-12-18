package com.hamonsoft.netismaker.dto;

/**
 * 배포 작업 도구 결과 (스펙 2026-10-28 §4.3). 도구가 실패해도(컨테이너 없음·docker 오류·시간 초과·앱 요청 실패) 200에 ok:false로
 * 싣는다 — 인터뷰 서비스가 도구 결과 `isError`로 바꾸고 턴은 계속된다.
 *
 * @param ok        도구가 결과를 얻었는지
 * @param text      Claude에게 줄 글(가린 뒤 64KB·2000줄 안으로 자름) 또는 실패 사유
 * @param truncated 무엇이든 잘라 냈는지(docker 출력·HTTP 본문·결과 글)
 */
public record DeployToolResponse(boolean ok, String text, boolean truncated) {
}
