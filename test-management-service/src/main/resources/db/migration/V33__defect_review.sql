ALTER TABLE manual_review_jobs
  ADD COLUMN options JSONB,
  ADD COLUMN claude_batch_id VARCHAR(100),
  ADD COLUMN claude_fingerprint VARCHAR(200);
ALTER TABLE manual_review_decisions
  ADD COLUMN targets JSONB,
  ADD COLUMN quality_characteristic VARCHAR(30)
    CHECK (quality_characteristic IN ('FUNCTIONAL_SUITABILITY','PERFORMANCE_EFFICIENCY','COMPATIBILITY','USABILITY',
                                      'RELIABILITY','SECURITY','MAINTAINABILITY','PORTABILITY','GENERAL_REQUIREMENTS')),
  ADD COLUMN severity CHAR(1) CHECK (severity IN ('H','M','L'));
