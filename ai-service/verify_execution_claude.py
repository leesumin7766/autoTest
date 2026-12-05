"""Opt-in: Claude planner + real browser against the disposable synthetic fixture (same 5 cases as dev5 Qwen runs).

Jev is the decisive judge; with --claude-judge the Claude judge runs as a shadow on the same evidence so the
two verdicts can be compared case by case. EVAL_REPEAT repeats the whole set. Synthetic data only.
"""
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
from test_execution import Execute, execute_feature, judge_with_jev, judge_with_claude

SAVE = {'id': 'save-case', 'tcId': 'TC-SMOKE-001', 'scenario': '저장 버튼을 클릭한 후 저장 완료 문구가 표시되는지 확인', 'inputs': '저장 버튼 클릭. 추가 데이터 입력 없음.', 'expectedResult': '저장 버튼 클릭 후 화면에 저장 완료 문구가 표시된다.'}
READ = {'id': 'detail-case', 'tcId': 'TC-SMOKE-002', 'scenario': '상세 보기 버튼을 눌러 신청 상태를 확인한다.', 'inputs': '추가 입력 없음. 신청 상태의 정답은 승인이다.', 'expectedResult': '상세 보기 클릭 후 상태: 승인이 표시된다.'}
FILE = {'id': 'file-case', 'tcId': 'TC-SMOKE-003', 'scenario': '제공된 시험 파일을 전송한다.', 'inputs': '시험 파일이 필요하지만 현재 파일을 제공하지 않았다.', 'expectedResult': '선택한 시험 파일이 전송된다.'}
CASES = [('good', 'P', ['저장 기능 시험', '저장'], True, SAVE), ('broken', 'F', ['저장 기능 시험', '저장'], True, SAVE),
         ('goodread', 'P', ['신청 상세 조회'], False, READ), ('badread', 'F', ['신청 상세 조회'], False, READ),
         ('missing', None, ['파일 전송'], True, FILE)]


def correct(expected, result, status):
    return result == expected and (expected is not None or status == 'NEEDS_CONTEXT')


async def main():
    report = []
    claude_judge = '--claude-judge' in sys.argv
    for round_number in range(int(os.getenv('EVAL_REPEAT', '1'))):
        for mode, expected, path, mutation, tc in CASES:
            usage.clear(); started = time.monotonic(); answers = {}; shadow_answers = {}
            def judge(cases, evidence, feature_path):
                value = judge_with_jev(cases, evidence, feature_path); answers.update(value); return value
            def shadow(cases, evidence, feature_path):
                value = judge_with_claude(cases, evidence, feature_path); shadow_answers.update(value); return value
            shadow.judge_name = 'CLAUDE'
            request = Execute(runId='claude-eval', attempt='isolated', targetUrl=f'http://crawler-service:8017/fixture/{mode}', featureId=tc['id'],
                              featurePath=path, allowMutation=mutation, cases=[dict(tc)])
            result = await execute_feature(request, judge=judge, check_active=False, shadow_judge=shadow if claude_judge else None)
            item = result['items'][0]
            shadow_item = item.get('shadowJudgment') or {}
            entry = {'round': round_number + 1, 'fixture': mode, 'expected': expected, 'actual': item.get('result'), 'executionStatus': item.get('executionStatus'),
                     'judgmentStatus': item.get('judgmentStatus'), 'judgedBy': item.get('judgedBy', 'JEV'), 'confidence': item.get('confidence'),
                     'reason': item.get('reason'), 'elapsedSeconds': round(time.monotonic() - started, 2),
                     'claudeJudge': {k: shadow_item.get(k) for k in ('result', 'judgmentStatus', 'proposedResult', 'confidence', 'reason', 'error')} if claude_judge else None,
                     'planners': [p.get('planner') for p in result['plans']], 'claudeCalls': len(usage), 'claudeUsage': list(usage),
                     'plans': result['plans'], 'conditions': item.get('conditionAssessments'), 'judgeAnswers': answers, 'claudeJudgeAnswers': shadow_answers}
            report.append(entry)
            print(json.dumps({k: entry[k] for k in ('round', 'fixture', 'expected', 'actual', 'confidence', 'claudeJudge', 'elapsedSeconds', 'claudeCalls', 'reason')}, ensure_ascii=False), flush=True)
    executed = [r for r in report if r['executionStatus'] == 'COMPLETED']
    summary = {'planner': os.getenv('EXECUTION_CLAUDE_MODEL', 'claude-opus-5-5') + ' effort=' + os.getenv('EXECUTION_CLAUDE_EFFORT', 'medium'),
               'judge': 'Jev (real API, decisive)', 'total': len(report),
               'jevCorrect': sum(correct(r['expected'], r['actual'], r['executionStatus']) for r in report),
               'jevFailedProductPassed': sum(r['expected'] == 'F' and r['actual'] == 'P' for r in report)}
    if claude_judge:
        summary.update({'claudeJudge': os.getenv('EXECUTION_CLAUDE_JUDGE_MODEL', 'claude-opus-5-5') + ' effort=' + os.getenv('EXECUTION_CLAUDE_JUDGE_EFFORT', 'high') + ' (shadow)',
                        'claudeCorrect': sum(correct(r['expected'], r['claudeJudge']['result'], r['executionStatus']) if r['executionStatus'] == 'COMPLETED' else correct(r['expected'], r['actual'], r['executionStatus']) for r in report),
                        'claudeFailedProductPassed': sum(r['expected'] == 'F' and r['claudeJudge']['result'] == 'P' for r in executed),
                        'agreement': sum(r['actual'] == r['claudeJudge']['result'] for r in executed), 'judgedCases': len(executed)})
    summary['results'] = report
    (Path(os.getenv('EXECUTION_VALIDATION_OUTPUT', '/tmp')) / 'claude-synthetic.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding='utf-8')
    print(json.dumps({k: v for k, v in summary.items() if k != 'results'}, ensure_ascii=False))

asyncio.run(main())
