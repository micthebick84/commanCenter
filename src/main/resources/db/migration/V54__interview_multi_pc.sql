-- 인터뷰 서비스를 여러 PC에서 돌리기 위한 칸 (스펙 2026-12-18 §5.2~§5.3)
--  pinned_worker_id  : 이 세션을 고정해 둔 인터뷰 서비스 id (claim마다 갱신)
--  claim_seq         : claim 순번 (claim마다 +1, 지난 claim의 늦은 보고를 거르는 기준)
--  db_mcp_token_hash : 세션 전용 DB MCP 토큰의 SHA-256 해시(hex)
ALTER TABLE com.interview_session
    ADD COLUMN IF NOT EXISTS pinned_worker_id  VARCHAR(50),
    ADD COLUMN IF NOT EXISTS claim_seq         INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS db_mcp_token_hash VARCHAR(64);

CREATE UNIQUE INDEX IF NOT EXISTS ux_interview_session_db_mcp_token_hash
    ON com.interview_session (db_mcp_token_hash)
    WHERE db_mcp_token_hash IS NOT NULL;
