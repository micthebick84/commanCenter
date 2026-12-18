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
 * 유효 = 해시가 맞고 세션이 RUNNING일 때뿐이다 — 새로 claim(발급)하면 옛 해시가 덮여 옛 토큰이 무효가 되고, 턴이 끝나 상태가 바뀌면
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
        InterviewSession s = repo.findActiveById(sessionId)
                .orElseThrow(() -> new IllegalStateException("세션을 찾을 수 없습니다: " + sessionId));
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        s.setDbMcpTokenHash(DbMcpTokenService.sha256Hex(token));
        repo.save(s);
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
