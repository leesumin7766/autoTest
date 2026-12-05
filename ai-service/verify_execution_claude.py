"""Opt-in: Claude planner + real browser + Jev against the disposable synthetic fixture (same 5 cases as dev5 Qwen runs)."""
import asyncio, json, logging, os, sys, time
from pathlib import Path
sys.path.insert(0, '/app')
os.environ['CRAWLER_SERVICE_URL'] = 'http://crawler-service:8017'
usage = []

class Capture(logging.Handler):
    def emit(self, record):
        usage.append(record.getMessage())

logging.getLogger('execution_llm').setLevel(logging.INFO)
logging.getLogger('execution_llm').addHandler(Capture())
from test_execution import Execute, execute_feature, judge_with_jev

SAVE = {'id': 'save-case', 'tcId': 'TC-SMOKE-001', 'scenario': '저장 버튼을 클릭한 후 저장 완료 문구가 표시되는지 확인', 'inputs': '저장 버튼 클릭. 추가 데이터 입력 없음.', 'expectedResult': '저장 버튼 클릭 후 화면에 저장 완료 문구가 표시된다.'}
READ = {'id': 'detail-case', 'tcId': 'TC-SMOKE-002', 'scenario': '상세 보기 버튼을 눌러 신청 상태를 확인한다.', 'inputs': '추가 입력 없음. 신청 상태의 정답은 승인이다.', 'expectedResult': '상세 보기 클릭 후 상태: 승인이 표시된다.'}
FILE = {'id': 'file-case', 'tcId': 'TC-SMOKE-003', 'scenario': '제공된 시험 파일을 전송한다.', 'inputs': '시험 파일이 필요하지만 현재 파일을 제공하지 않았다.', 'expectedResult': '선택한 시험 파일이 전송된다.'}
CASES = [('good', 'P', ['저장 기능 시험', '저장'], True, SAVE), ('broken', 'F', ['저장 기능 시험', '저장'], True, SAVE),
         ('goodread', 'P', ['신청 상세 조회'], False, READ), ('badread', 'F', ['신청 상세 조회'], False, READ),
         ('missing', None, ['파일 전송'], True, FILE)]

async def main():
    report = []
    for mode, expected, path, mutation, tc in CASES:
        usage.clear(); started = time.monotonic(); answers = {}
        def judge(cases, evidence, feature_path):
            value = judge_with_jev(cases, evidence, feature_path); answers.update(value); return value
        request = Execute(runId='claude-eval', attempt='isolated', targetUrl=f'http://crawler-service:8017/fixture/{mode}', featureId=tc['id'],
                          featurePath=path, allowMutation=mutation, cases=[dict(tc)])
        result = await execute_feature(request, judge=judge, check_active=False)
        item = result['items'][0]
        entry = {'fixture': mode, 'expected': expected, 'actual': item.get('result'), 'executionStatus': item.get('executionStatus'),
                 'judgmentStatus': item.get('judgmentStatus'), 'judgedBy': item.get('judgedBy', 'JEV'), 'confidence': item.get('confidence'),
                 'reason': item.get('reason'), 'elapsedSeconds': round(time.monotonic() - started, 2),
                 'planners': [p.get('planner') for p in result['plans']], 'claudeCalls': len(usage), 'claudeUsage': list(usage),
                 'plans': result['plans'], 'conditions': item.get('conditionAssessments'), 'judgeAnswers': answers}
        report.append(entry)
        print(json.dumps({k: entry[k] for k in ('fixture', 'expected', 'actual', 'executionStatus', 'judgedBy', 'confidence', 'elapsedSeconds', 'planners', 'claudeCalls', 'reason')}, ensure_ascii=False), flush=True)
    ok = lambda r: r['actual'] == r['expected'] and (r['expected'] is not None or r['executionStatus'] == 'NEEDS_CONTEXT')
    summary = {'planner': os.getenv('EXECUTION_CLAUDE_MODEL', 'claude-opus-5-5') + ' effort=' + os.getenv('EXECUTION_CLAUDE_EFFORT', 'medium'),
               'judge': 'Jev (real API)', 'passed': sum(ok(r) for r in report), 'total': len(report),
               'failedProductNeverPassed': all(r['actual'] != 'P' for r in report if r['expected'] == 'F'), 'results': report}
    (Path(os.getenv('EXECUTION_VALIDATION_OUTPUT', '/tmp')) / 'claude-synthetic.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding='utf-8')
    print(json.dumps({k: summary[k] for k in ('planner', 'passed', 'total', 'failedProductNeverPassed')}, ensure_ascii=False))

asyncio.run(main())
