-- 종료 작업 메뉴(/closed)의 종료일 — 정렬·날짜 조회 기준.
-- updated_at은 종료 뒤에도 바뀔 수 있고 상태 이력은 조인이 필요해, 종료(작업종료) 전이 때 한 번 적는 칸을 둔다.
ALTER TABLE com.task ADD COLUMN IF NOT EXISTS closed_at TIMESTAMPTZ;

-- 이미 종료된 작업은 상태 이력의 종료 전이 시각으로 채운다.
-- 종료 뒤 같은 상태로 남는 기록(작업종료 → 작업종료, 메일 건너뜀 등)은 종료 시각이 아니라 뺀다.
UPDATE com.task t
SET closed_at = h.closed_at
FROM (SELECT task_id, MAX(at) AS closed_at
      FROM com.task_status_history
      WHERE to_status = '작업종료' AND from_status IS DISTINCT FROM to_status
      GROUP BY task_id) h
WHERE h.task_id = t.id
  AND t.status = '작업종료'
  AND t.closed_at IS NULL;
