-- 질문 턴 입력 폼 surface (스펙 2026-12-03-interview-a2ui-form §6) — A2UI createSurface 메시지 하나. 폼 없는 턴·기존 행은 null.
ALTER TABLE com.interview_turn ADD COLUMN surface JSONB NULL;
