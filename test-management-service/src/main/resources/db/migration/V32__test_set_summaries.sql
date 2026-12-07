CREATE TABLE test_set_summaries (
  summary_id UUID PRIMARY KEY,
  submission_id UUID NOT NULL REFERENCES submissions(submission_id),
  member_id BIGINT NOT NULL,
  input_digest CHAR(64) NOT NULL,
  status VARCHAR(16) NOT NULL CHECK (status IN ('RUNNING','COMPLETED','FAILED')),
  model VARCHAR(80),
  fingerprint VARCHAR(200),
  output JSONB,
  usage JSONB,
  error VARCHAR(80),
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  finished_at TIMESTAMPTZ
);
CREATE INDEX test_set_summaries_history ON test_set_summaries(submission_id, created_at DESC);
CREATE UNIQUE INDEX test_set_summaries_one_running ON test_set_summaries(submission_id) WHERE status='RUNNING';
