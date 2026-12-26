-- V56: 직접 작업 기록 (설계 2026-12-26 §5.8) — 사용자가 자기 PC의 Claude Code로 직접 한 일을 카드로 남긴다.
-- 카드 = com.task 행(record_only) + com.work_record 행.

ALTER TABLE com.task ADD COLUMN record_only BOOLEAN NOT NULL DEFAULT false;
-- 직접 작업은 워커가 건드리는 칸이 비어 있고 정해진 상태만 갖는다 — 막는 코드를 하나 빠뜨려도 DB가 거부한다.
ALTER TABLE com.task ADD CONSTRAINT ck_task_record_only CHECK (NOT record_only OR (
  status IN ('인터뷰중','디자인중','구현중','PR생성','작업종료')
  AND worker_id IS NULL AND claimed_at IS NULL AND pr_url IS NULL AND pr_number IS NULL
  AND head_branch IS NULL AND head_sha IS NULL AND active_fix_request_id IS NULL
  AND task_type IS DISTINCT FROM 'DB_WORK'
  AND (status <> '작업종료' OR closed_at IS NOT NULL)));

CREATE TABLE com.work_record_device (
  id BIGSERIAL PRIMARY KEY, user_id VARCHAR(20) NOT NULL REFERENCES com."user"(user_id),
  pc_name VARCHAR(100) NOT NULL, token_hash VARCHAR(64) NOT NULL UNIQUE, plugin_version VARCHAR(40),
  last_signal_at TIMESTAMPTZ, last_reject_reason VARCHAR(40), last_reject_at TIMESTAMPTZ,
  revoked_at TIMESTAMPTZ, created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  CONSTRAINT uq_work_record_device_pc UNIQUE (user_id, pc_name));

-- 카드 한 장(직접 작업)에 한 줄
CREATE TABLE com.work_record (
  task_id BIGINT PRIMARY KEY REFERENCES com.task(id) ON DELETE CASCADE,
  user_id VARCHAR(20) NOT NULL, repo_catalog_id BIGINT REFERENCES com.repo_catalog(id) ON DELETE SET NULL,
  card_key VARCHAR(300), base_at TIMESTAMPTZ, signal_at TIMESTAMPTZ,   -- signal_at = 이 카드를 만든 새 일 신호
  title_source VARCHAR(10) NOT NULL, plan_written_at TIMESTAMPTZ, designed BOOLEAN NOT NULL DEFAULT false,
  stage_pinned BOOLEAN NOT NULL DEFAULT false, hand_adjusted BOOLEAN NOT NULL DEFAULT false,
  mr_iid INT, mr_url VARCHAR(500), mr_state VARCHAR(10), mr_target VARCHAR(255),
  continued_from_task_id BIGINT, merged_into_task_id BIGINT, removed_reason VARCHAR(10),
  last_signal_at TIMESTAMPTZ NOT NULL DEFAULT now(),   -- 이 카드에 마지막으로 온 신호(서버 시각). 빈 카드 14일 판정과 화면의 나이
  last_checked_at TIMESTAMPTZ, check_error VARCHAR(40), created_at TIMESTAMPTZ NOT NULL DEFAULT now());
-- 끝나거나 지워지거나 넘기면 card_key를 비운다
CREATE UNIQUE INDEX uq_work_record_open_key ON com.work_record (user_id, repo_catalog_id, card_key)
  WHERE card_key IS NOT NULL;
-- 신호 한 토막마다 그 사람의 카드를 찾는다. 열쇠를 비운 카드도 찾아야 해서 위 색인으로는 안 된다
CREATE INDEX idx_work_record_owner ON com.work_record (user_id, repo_catalog_id);

-- 줄·세션의 task_id는 평범한 작업일 수도 있다(심포니 작업 브랜치).
CREATE TABLE com.work_record_line (
  id BIGSERIAL PRIMARY KEY, task_id BIGINT NOT NULL REFERENCES com.task(id) ON DELETE CASCADE,
  device_id BIGINT NOT NULL REFERENCES com.work_record_device(id), checkout_id VARCHAR(64) NOT NULL,
  branch VARCHAR(255) NOT NULL, seq BIGINT NOT NULL, base_at TIMESTAMPTZ, steps_base_at TIMESTAMPTZ,
  session_id VARCHAR(64), edited_at TIMESTAMPTZ, dirty BOOLEAN NOT NULL DEFAULT false,
  own_sha VARCHAR(40), own_at TIMESTAMPTZ, own_title VARCHAR(400),
  steps_done INT, steps_total INT, steps_at TIMESTAMPTZ, landed_at TIMESTAMPTZ, landed_branch VARCHAR(255),
  CONSTRAINT uq_work_record_line UNIQUE (task_id, device_id, checkout_id, branch));
CREATE INDEX idx_work_record_line_place ON com.work_record_line (device_id, checkout_id, branch);

CREATE TABLE com.work_record_session (
  id BIGSERIAL PRIMARY KEY, device_id BIGINT NOT NULL REFERENCES com.work_record_device(id),
  session_id VARCHAR(64) NOT NULL, task_id BIGINT REFERENCES com.task(id) ON DELETE SET NULL,
  seq BIGINT NOT NULL, activity VARCHAR(10), activity_at TIMESTAMPTZ,
  handled JSONB NOT NULL DEFAULT '{}',               -- 신호 종류 → 마지막으로 처리한 시각(epoch ms)
  removed_at TIMESTAMPTZ, removed_catalog_id BIGINT, removed_lifted_at TIMESTAMPTZ, -- 사람이 이 세션의 카드를 지운 시각·레포, 그 뒤 새 일 신호 시각
  removed_task_id BIGINT REFERENCES com.task(id) ON DELETE SET NULL,                 -- 그 지운 카드. 그 뒤 카드로 만들지 않은 수정·커밋을 여기에 적어 둔다
  CONSTRAINT uq_work_record_session UNIQUE (device_id, session_id));
CREATE INDEX idx_work_record_session_task ON com.work_record_session (task_id);

-- 큐 통계에서 직접 작업 제외 — V18의 뷰 그대로에 마지막 WHERE만 더한다(QueueStatsRepository가 칸 위치로 읽는다).
DROP VIEW IF EXISTS com.task_queue_stats;
CREATE VIEW com.task_queue_stats AS
SELECT
    COUNT(*) FILTER (WHERE status = '작업대기' AND deleted_at IS NULL)              AS pending,
    COUNT(*) FILTER (WHERE status = '분석중'   AND deleted_at IS NULL)              AS in_progress,
    COUNT(*) FILTER (WHERE status = '분석완료' AND deleted_at IS NULL
                     AND NOT EXISTS (SELECT 1 FROM com.task_analysis a
                                     WHERE a.task_id = com.task.id AND a.approved)) AS awaiting_approval,
    COUNT(*) FILTER (WHERE status = '구현대기' AND deleted_at IS NULL)              AS approved,
    COUNT(*) FILTER (WHERE status = '구현중'   AND deleted_at IS NULL)              AS implementing,
    COUNT(*) FILTER (WHERE status = 'PR생성'   AND deleted_at IS NULL)              AS pr_created,
    COUNT(*) FILTER (WHERE status = '구현실패' AND deleted_at IS NULL)              AS implementation_failed,
    COUNT(*) FILTER (WHERE status = '분석실패' AND deleted_at IS NULL)              AS failed,
    COUNT(*) FILTER (WHERE status = '디자인대기' AND deleted_at IS NULL)            AS design_pending,
    COUNT(*) FILTER (WHERE status = '디자인중'   AND deleted_at IS NULL)            AS designing,
    COUNT(*) FILTER (WHERE status = '디자인승인대기' AND deleted_at IS NULL)        AS design_review,
    COUNT(*) FILTER (WHERE status = '디자인실패' AND deleted_at IS NULL)            AS design_failed,
    COUNT(*) FILTER (WHERE status = '배포대기' AND deleted_at IS NULL)              AS deploy_pending,
    COUNT(*) FILTER (WHERE status = '배포중'   AND deleted_at IS NULL)              AS deploying,
    COUNT(*) FILTER (WHERE status = '배포완료' AND deleted_at IS NULL)              AS deployed,
    COUNT(*) FILTER (WHERE status = '배포실패' AND deleted_at IS NULL)              AS deploy_failed,
    COUNT(*) FILTER (WHERE status = '배포중단됨' AND deleted_at IS NULL)            AS deploy_lost,
    COUNT(*) FILTER (WHERE status = '배포중지대기' AND deleted_at IS NULL)          AS undeploy_pending,
    COUNT(*) FILTER (WHERE status = '배포중지중'   AND deleted_at IS NULL)          AS undeploying,
    COUNT(*) FILTER (WHERE status = '승인대기' AND deleted_at IS NULL)              AS pending_approval,
    COUNT(*) FILTER (WHERE status IN ('인터뷰중', '입력대기') AND deleted_at IS NULL) AS interviewing,
    COUNT(*) FILTER (WHERE status = '플랜승인대기' AND deleted_at IS NULL)          AS plan_review,
    (SELECT AVG(a.duration_ms)::float8
       FROM com.task_analysis a
       JOIN com.task t2 ON t2.id = a.task_id
      WHERE t2.deleted_at IS NULL
        AND a.duration_ms IS NOT NULL)                                              AS avg_duration_ms
FROM com.task WHERE NOT record_only;
