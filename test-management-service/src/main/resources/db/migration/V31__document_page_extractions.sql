CREATE TABLE document_page_extractions (
  sha256 CHAR(64) NOT NULL,
  extractor_version VARCHAR(80) NOT NULL,
  page_no INT NOT NULL,
  page_count INT NOT NULL,
  extraction JSONB NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (sha256, extractor_version, page_no)
);
