package com.hamonsoft.netismaker.controller;

import com.hamonsoft.netismaker.dto.InterviewClaimResponse;
import com.hamonsoft.netismaker.dto.InterviewClaimResponse.DeployTargetRef;
import com.hamonsoft.netismaker.entity.InterviewKind;
import com.hamonsoft.netismaker.entity.InterviewSession;
import com.hamonsoft.netismaker.service.DbConnectionService;
import com.hamonsoft.netismaker.service.InterviewService;
import com.hamonsoft.netismaker.service.InterviewStreamService;
import com.hamonsoft.netismaker.service.QuestionDeployTaskService;
import com.hamonsoft.netismaker.service.suggest.QuestionSuggestService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** claim 응답에 배포 작업 대상 싣기 — 질문 세션만, 조회 실패가 claim을 깨지 않는다. */
class InterviewWorkerControllerClaimDeployTest {

    private final InterviewService interviewService = mock(InterviewService.class);
    private static final Set<InterviewKind> ALL = EnumSet.allOf(InterviewKind.class);
    /** 같은 PC(루프백)에서 온 claim — MockHttpServletRequest의 기본 상대 주소가 127.0.0.1이다. */
    private static final MockHttpServletRequest LOOPBACK = new MockHttpServletRequest();
    private final QuestionDeployTaskService deploy = mock(QuestionDeployTaskService.class);
    private final InterviewWorkerController controller = controller();

    private InterviewWorkerController controller() {
        InterviewWorkerController c = new InterviewWorkerController(interviewService,
                mock(InterviewStreamService.class), mock(DbConnectionService.class), mock(QuestionSuggestService.class));
        c.setQuestionDeployTaskService(deploy);
        return c;
    }

    private static InterviewClaimResponse claimOf(boolean question) {
        InterviewSession s = question
                ? InterviewSession.createQuestion("a/b", "main", "t", "q", "user1", new ArrayList<>(), "claude-sonnet-5", "medium")
                : InterviewSession.create("a/b", "main", "t", "q", "user1", new ArrayList<>(), "claude-sonnet-5", "medium");
        ReflectionTestUtils.setField(s, "id", 7L);
        return InterviewClaimResponse.of(s, List.of(), List.of());
    }

    @Test
    void 질문_claim에_배포_대상과_알림이_실린다() {
        var target = new DeployTargetRef("deploy-12", 12L, "#12 제목", "배포완료", null, null);
        when(interviewService.claim("w1", ALL, true)).thenReturn(Optional.of(claimOf(true)));
        when(deploy.claimTargets(7L)).thenReturn(new QuestionDeployTaskService.ClaimTargets(List.of(target), List.of("알림")));

        var res = controller.claim("w1", null, null, LOOPBACK);

        assertThat(res.getBody().deployTargets()).containsExactly(target);
        assertThat(res.getBody().deployNotices()).containsExactly("알림");
    }

    @Test
    void 조회가_예외여도_claim은_성공한다() {
        when(interviewService.claim("w1", ALL, true)).thenReturn(Optional.of(claimOf(true)));
        when(deploy.claimTargets(7L)).thenThrow(new RuntimeException("boom secret"));

        var res = controller.claim("w1", null, null, LOOPBACK);

        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(res.getBody().deployTargets()).isEmpty();
        assertThat(res.getBody().deployNotices()).containsExactly("배포 작업을 불러오지 못해 배포 작업 없이 답합니다");
    }

    @Test
    void 인터뷰_세션에는_싣지_않는다() {
        when(interviewService.claim("w1", ALL, true)).thenReturn(Optional.of(claimOf(false)));

        var res = controller.claim("w1", null, null, LOOPBACK);

        verifyNoInteractions(deploy);
        assertThat(res.getBody().deployTargets()).isEmpty();
        assertThat(res.getBody().deployNotices()).isEmpty();
    }

    @Test
    void 서비스가_없으면_아무것도_하지_않는다() {
        InterviewWorkerController bare = new InterviewWorkerController(interviewService,
                mock(InterviewStreamService.class), mock(DbConnectionService.class), mock(QuestionSuggestService.class));
        when(interviewService.claim("w1", ALL, true)).thenReturn(Optional.of(claimOf(true)));

        var body = bare.claim("w1", null, null, LOOPBACK).getBody();

        assertThat(body.deployTargets()).isEmpty();
        assertThat(body.deployNotices()).isEmpty();
    }
}
