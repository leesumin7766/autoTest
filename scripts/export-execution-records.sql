-- 05 시험 실행 기록을 분석용 JSON 한 파일로 뽑는다. 읽기만 한다(SELECT만, 쓰기 없음).
-- 최근 60일 실행의 TC별 상태·사유 코드와, 조작 계획(plans)·관찰 증거(evidence)를 함께 싣는다.
-- 화면 캡처(screenshot)는 크기 때문에 빼고, 비밀번호는 원래 증거에 저장되지 않는다.
-- 사용: 메인 PC에서
--   Get-Content scripts\export-execution-records.sql -Raw | docker exec -i autotest-prodverify-db-1 psql -U test -d autotest -At -o /tmp/execution-records.json
--   docker cp autotest-prodverify-db-1:/tmp/execution-records.json .\execution-records.json
--   docker exec autotest-prodverify-db-1 rm /tmp/execution-records.json
SELECT coalesce(jsonb_agg(row ORDER BY row->>'at'), '[]'::jsonb)
FROM (
  SELECT jsonb_build_object(
    'runId', r.run_id,
    'at', r.created_at,
    'caseId', i->>'caseId',
    'tcId', i->'tc'->>'tcId',
    'ruleId', i->'tc'->>'ruleId',
    'automationMode', i->'tc'->>'automationMode',
    'scenario', i->'tc'->'scenario',
    'expectedResult', i->'tc'->'expectedResult',
    'executionStatus', i->>'executionStatus',
    'judgmentStatus', i->>'judgmentStatus',
    'result', i->>'result',
    'reasonCode', i->>'reasonCode',
    'reason', i->>'reason',
    'planCount', jsonb_array_length(coalesce(e.payload->'plans', '[]'::jsonb)),
    'plans', e.payload->'plans',
    'evidence', (SELECT jsonb_agg(x - 'screenshot') FROM jsonb_array_elements(coalesce(e.payload->'evidence', '[]'::jsonb)) x)
  ) AS row
  FROM test_execution_runs r
  CROSS JOIN LATERAL jsonb_array_elements(r.snapshot->'items') i
  LEFT JOIN test_execution_evidence e ON e.run_id = r.run_id AND e.case_id = i->>'caseId'
  WHERE r.created_at > now() - interval '60 days'
) t;
