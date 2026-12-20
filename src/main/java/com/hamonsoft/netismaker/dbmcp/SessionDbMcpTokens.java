package com.hamonsoft.netismaker.dbmcp;

import com.hamonsoft.netismaker.entity.InterviewSession;
import com.hamonsoft.netismaker.entity.InterviewStatus;
import com.hamonsoft.netismaker.repository.InterviewSessionRepository;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;

/**
 * 다른 PC의 인터뷰 서비스가 API의 읽기 전용 DB MCP를 부르는 세션 단위 토큰 (스펙 2026-12-18 §5.7).
 * 평문 접속정보를 다른 PC로 보내지 않으려고 claim마다 짧게 쓰는 토큰을 대신 준다. 해시(sha256 hex)만 세션 행에 저장한다.
 * 유효 = 해시가 맞고 세션이 RUNNING일 때뿐이다 — claim이 해시를 비우고(InterviewService.claim) 원격 claim만 새로 발급하므로 옛 토큰은 무효가 되고, 턴이 끝나 상태가 바뀌면
 * 저절로 무효가 된다(별도 만료 칸 없음). ⚠️ 평문은 반환값으로만 나간다. 로그·예외 메시지에 넣지 말 것.
 */
@Service
@Profile("api")
public class SessionDbMcpTokens {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final InterviewSessionRepository repo;

    public SessionDbMcpTokens(InterviewSessionRepository repo) {
        this.repo = repo;
    }

    /** 새 토큰 발급 — 32바이트 무작위 base64url(패딩 없음) 평문을 돌려주고 그 해시를 세션에 저장한다. 자체 트랜잭션. */
    @Transactional
    public String issue(Long sessionId) {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        // 조건부 단일 UPDATE — 행 전체 저장은 같은 순간의 취소 같은 상태 변경을 RUNNING으로 되돌릴 수 있다.
        // 0행 = 세션이 없거나 더는 RUNNING이 아님 → 발급 실패(컨트롤러가 안내만 싣고 DB 도구 없이 진행)
        if (repo.setDbMcpTokenHashIfRunning(sessionId, DbMcpTokenService.sha256Hex(token)) == 0) {
            throw new IllegalStateException("진행 중인 세션이 아니라 DB 토큰을 발급할 수 없습니다: " + sessionId);
        }
        return token;
    }

    /** 해시가 일치하고 상태가 RUNNING인 세션만. */
    @Transactional(readOnly = true)
    public Optional<InterviewSession> authenticate(String token) {
        if (token == null || token.isBlank()) return Optional.empty();
        return repo.findByDbMcpTokenHash(DbMcpTokenService.sha256Hex(token))
                .filter(s -> s.getStatus() == InterviewStatus.RUNNING);
    }
}
