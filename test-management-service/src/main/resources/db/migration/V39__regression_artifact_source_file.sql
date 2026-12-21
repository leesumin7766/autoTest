-- 08 패치 판을 01 문서 파일별로 센다(매뉴얼이 사용자용·관리자용처럼 여러 파일일 때 각 파일의 2판·3판…).
-- source_file_id: 이 패치 판이 고친 01 파일. 기존 행은 그 종류의 01 파일이 하나뿐이면 그 파일로 채운다(여럿이면 NULL = 예전 방식).
ALTER TABLE regression_artifacts ADD COLUMN source_file_id UUID;
UPDATE regression_artifacts a SET source_file_id = (
    SELECT f.file_id FROM submission_files f WHERE f.submission_id = a.submission_id AND f.role = a.role)
WHERE source_file_id IS NULL
  AND (SELECT count(*) FROM submission_files f WHERE f.submission_id = a.submission_id AND f.role = a.role) = 1;
ALTER TABLE regression_artifacts DROP CONSTRAINT IF EXISTS regression_artifacts_submission_id_role_version_key;
CREATE UNIQUE INDEX regression_artifacts_source_version
    ON regression_artifacts (submission_id, role, COALESCE(source_file_id, '00000000-0000-0000-0000-000000000000'::uuid), version);
