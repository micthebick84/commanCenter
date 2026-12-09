-- 공용 레포(여러 고객사가 같이 쓰는 제품 레포)는 노트가 들어갈 폴더가 작업마다 다르다. 켜면 종료 때마다 작업 내용을 보고
-- 볼트 폴더를 고르고(카탈로그에는 기록하지 않는다), 노트 폴더 칸은 고르지 못했을 때의 대체값이 된다.
-- 스펙 2026-12-09 close-note-folder-per-task.
ALTER TABLE com.repo_catalog
    ADD COLUMN IF NOT EXISTS note_folder_per_task BOOLEAN NOT NULL DEFAULT FALSE;
