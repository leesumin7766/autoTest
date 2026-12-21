-- 한 역할에 파일을 여러 개 받는다(예: 사용자용·관리자용 매뉴얼). 같은 역할 안의 순서는 uploaded_at 이다.
ALTER TABLE submission_files DROP CONSTRAINT IF EXISTS uq_submission_files_role;
CREATE INDEX IF NOT EXISTS idx_submission_files_submission_role ON submission_files (submission_id, role, uploaded_at);
