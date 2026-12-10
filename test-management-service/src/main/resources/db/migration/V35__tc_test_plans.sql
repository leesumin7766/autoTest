-- 05 시험 계획(Claude): TC 세트마다 TC별 실행·해당 없음·자료 필요·수동 결정과 구체 절차를 둔다.
CREATE TABLE tc_test_plans (
    set_id UUID PRIMARY KEY REFERENCES menu_tc_sets(set_id) ON DELETE CASCADE,
    submission_id UUID NOT NULL REFERENCES submissions(submission_id),
    member_id BIGINT NOT NULL,
    status VARCHAR(20) NOT NULL,
    crawl_job_id UUID,
    plan JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
