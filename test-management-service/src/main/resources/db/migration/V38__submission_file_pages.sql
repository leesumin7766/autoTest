-- PDF 쪽이 추출 글자의 몇 번째 글자에서 시작하는지(0부터). 06 결함 후보에 "어느 파일 몇 쪽"을 붙이는 데 쓴다.
-- 추출 글자 자체는 바꾸지 않으므로 기존 검증 기록(digest)에 영향이 없다. 쪽 개념이 없는 형식(HWP·Word·Excel·TXT)은 행이 없다.
CREATE TABLE IF NOT EXISTS submission_file_pages (
    file_id UUID PRIMARY KEY REFERENCES submission_files (file_id) ON DELETE CASCADE,
    page_starts INTEGER[] NOT NULL
);
