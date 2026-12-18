package com.hamonsoft.netismaker.controller;

import com.hamonsoft.netismaker.dto.DeployToolRequest;
import com.hamonsoft.netismaker.dto.DeployToolResponse;
import com.hamonsoft.netismaker.service.DeployToolService;
import org.springframework.context.annotation.Profile;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 질문 세션 배포 작업 도구 워커 API (X-Worker-API-Key 인증, {@link InterviewWorkerController}와 같은 경로 접두·권한;
 * 스펙 2026-10-28 §4.3).
 *
 *   POST /worker/interviews/{id}/deploy-tools/{taskId}?workerId=… ─► {ok, text, truncated}
 *
 * 도구 결과의 실패(컨테이너 없음·docker 오류·시간 초과·앱 요청 실패)는 200 ok:false이고, 4xx는 호출 자체가 틀렸을 때만이다
 * (인자 400, 세션 없음 404, 질문 아님·답변 중 아님·다른 워커 409, 동시 실행 초과 429). 바디에 {@code @Valid}를 달지 않는다 —
 * 검사는 서비스가 하고 사유 문구가 에이전트에게 그대로 간다.
 */
@RestController
@RequestMapping("/worker/interviews")
@PreAuthorize("hasAuthority('ROLE_WORKER')")
@Profile("api")
public class DeployToolWorkerController {

    private final DeployToolService service;

    public DeployToolWorkerController(DeployToolService service) {
        this.service = service;
    }

    @PostMapping("/{id}/deploy-tools/{taskId}")
    public DeployToolResponse run(@PathVariable long id, @PathVariable long taskId, @RequestParam String workerId,
                                  @RequestParam(required = false) Integer claimSeq,
                                  @RequestBody(required = false) DeployToolRequest request) {
        return service.run(id, workerId, claimSeq, taskId, request);
    }
}
