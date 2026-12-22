-- 01 자료 등록 직후 로컬 LLM이 등록 자료에서 정리한 시험별 제품 지식.
-- 02 화면 수집 검토·06 매뉴얼 검토가 입력 맨 앞에 prefix_text 를 붙여 "자료를 아는 LLM"으로 쓴다.
-- document_digest 는 submission_ai_deliveries.verified_document_digest 와 같다: 자료가 바뀌면 다시 만든다.
CREATE TABLE product_knowledge (
    submission_id UUID PRIMARY KEY REFERENCES submissions(submission_id),
    document_digest CHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL CHECK (status IN ('QUEUED', 'RUNNING', 'READY', 'FAILED')),
    attempts INTEGER NOT NULL DEFAULT 0,
    knowledge JSONB,
    prefix_text TEXT,
    model VARCHAR(80),
    error_code VARCHAR(80),
    started_at TIMESTAMPTZ,
    completed_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
