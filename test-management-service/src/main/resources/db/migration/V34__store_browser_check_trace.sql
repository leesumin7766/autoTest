-- 연결·로그인 테스트 과정(단계별 화면, 응답, 막힌 요청, 판정 근거). 목록 조회에는 싣지 않고 따로 읽는다.
ALTER TABLE playwright_crawl_jobs ADD COLUMN check_trace jsonb;
