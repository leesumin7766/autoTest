-- 02 화면 수집을 03·04·06 에 쓸지: NULL=정상 종료면 사용·미완료면 사용 안 함(사용자가 고르기 전), USE=사용, SKIP=사용 안 함
ALTER TABLE playwright_crawl_jobs ADD COLUMN usage_decision VARCHAR(8) CHECK (usage_decision IN ('USE','SKIP'));
-- 지금까지 쓰이던 완료 수집은 그대로 쓰이게 둔다(미완료였던 것도). 앞으로 끝나는 미완료 수집만 사용자가 고른다
UPDATE playwright_crawl_jobs SET usage_decision='USE' WHERE purpose='CRAWL' AND status='COMPLETED';
