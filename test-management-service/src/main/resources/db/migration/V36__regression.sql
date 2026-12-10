-- 08 회귀 시험(docs/manual-defect/REGRESSION.md): 결함리포트(업체 응답 포함)를 결함 대장으로 쌓고,
-- 업체가 준 패치 문서(매뉴얼·제품설명서)를 판으로 쌓아 결함 수정 여부를 대조한다. 01 문서(submission_files)는 건드리지 않는다.

-- 올린 결함리포트. 분해 결과(proposal)는 시험원이 확인해 저장하기 전까지 대장에 들어가지 않는다.
CREATE TABLE regression_reports (
    report_id UUID PRIMARY KEY,
    submission_id UUID NOT NULL REFERENCES submissions(submission_id),
    member_id BIGINT NOT NULL,
    round INTEGER NOT NULL CHECK (round BETWEEN 1 AND 20),
    filename VARCHAR(255) NOT NULL,
    stored_path TEXT NOT NULL,
    extracted_text TEXT NOT NULL,
    status VARCHAR(20) NOT NULL CHECK (status IN ('RUNNING','PARSED','FAILED','CONFIRMED')),
    error_code VARCHAR(60),
    proposal JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX regression_reports_submission ON regression_reports(submission_id, created_at);

-- 결함 대장: 시험 작업마다 결함 번호 하나에 한 줄. 차수마다의 업체 응답은 history 에 쌓는다.
CREATE TABLE regression_defects (
    submission_id UUID NOT NULL REFERENCES submissions(submission_id),
    defect_id VARCHAR(64) NOT NULL,
    member_id BIGINT NOT NULL,
    target VARCHAR(30) NOT NULL CHECK (target IN ('PROGRAM','MANUAL','PRODUCT_DESCRIPTION','MISMATCH','UNKNOWN')),
    location VARCHAR(300) NOT NULL DEFAULT '',
    title VARCHAR(300) NOT NULL DEFAULT '',
    description TEXT NOT NULL DEFAULT '',
    expected TEXT NOT NULL DEFAULT '',
    document_quote VARCHAR(300) NOT NULL DEFAULT '',
    severity VARCHAR(40) NOT NULL DEFAULT '',
    latest_round INTEGER NOT NULL,
    vendor_status VARCHAR(20) NOT NULL,
    vendor_response TEXT NOT NULL DEFAULT '',
    history JSONB NOT NULL DEFAULT '[]'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (submission_id, defect_id)
);

-- 패치 산출물의 판. 1판(최초)은 01 문서이고 여기에는 업체가 준 패치 판(2판부터)만 쌓는다.
CREATE TABLE regression_artifacts (
    artifact_id UUID PRIMARY KEY,
    submission_id UUID NOT NULL REFERENCES submissions(submission_id),
    member_id BIGINT NOT NULL,
    role VARCHAR(30) NOT NULL CHECK (role IN ('MANUAL','PRODUCT_DESCRIPTION')),
    version INTEGER NOT NULL CHECK (version >= 2),
    filename VARCHAR(255) NOT NULL,
    stored_path TEXT NOT NULL,
    extracted_text TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (submission_id, role, version)
);

-- 패치 판 하나에 대한 대조(결함별 수정 여부 제안·새 결함 후보). 확정은 시험원이 다음 차수 리포트에서 한다.
CREATE TABLE regression_checks (
    check_id UUID PRIMARY KEY,
    submission_id UUID NOT NULL REFERENCES submissions(submission_id),
    member_id BIGINT NOT NULL,
    artifact_id UUID NOT NULL REFERENCES regression_artifacts(artifact_id),
    previous_label VARCHAR(300) NOT NULL,
    status VARCHAR(20) NOT NULL CHECK (status IN ('RUNNING','COMPLETED','FAILED')),
    error_code VARCHAR(60),
    result JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX regression_checks_submission ON regression_checks(submission_id, created_at);
