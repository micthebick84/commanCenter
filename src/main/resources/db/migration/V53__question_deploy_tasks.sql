-- 질문 세션에 붙인 배포 작업 id와, 등록 때 요청자의 관리자 여부(선택 검증·claim이 같은 규칙을 쓰려는 박제값)
ALTER TABLE com.interview_session
    ADD COLUMN IF NOT EXISTS deploy_task_ids JSONB   NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS owner_is_admin  BOOLEAN NOT NULL DEFAULT false;
