package com.hamonsoft.netismaker.dto;

/**
 * 배포 작업 도구 호출 바디 (스펙 2026-10-28 §4.3, `POST /worker/interviews/{id}/deploy-tools/{taskId}`).
 * 인자 검사·기본값은 {@code DeployToolArgs.normalize} 한 곳에서 한다 — 그 결과는 도구에 쓰지 않는 칸을 null로 둔다.
 *
 * @param tool       `status`·`logs`·`http_get`
 * @param tail       logs: 끝 몇 줄(1–2000, 기본 200)
 * @param since      logs: 얼마 전부터(`^\d{1,4}[smh]$`, 없으면 전부)
 * @param timestamps logs: 줄 앞에 docker 시각을 붙일지(기본 false)
 * @param path       http_get: `/`로 시작하는 경로(쿼리 포함 가능)
 * @param method     http_get: `GET`·`HEAD`(기본 GET)
 */
public record DeployToolRequest(String tool, Integer tail, String since, Boolean timestamps, String path,
                                String method) {
}
