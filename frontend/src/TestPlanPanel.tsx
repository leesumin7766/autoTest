import { apiFetch as fetch } from './apiFetch'
import { useCallback, useEffect, useState } from 'react'

// 05 시험 계획(LLM: Claude 또는 로컬 Gemma·Qwen): TC마다 실행·해당 없음 제안·자료 필요·수동을 정하고, 실행 TC에는 화면 기준의 구체 절차를 붙인다.
type Decision = { caseId: string; tcId: string; decision: 'EXECUTE' | 'NOT_APPLICABLE' | 'NEEDS_INPUT' | 'MANUAL'; answered: boolean; reason: string; evidence: string; steps: string[]; check: string; missing: string[] }
type Feature = { featureId: string; featurePath: string[]; screen?: { pageIndex: number; url: string }; model?: string; error?: string; decisions?: Decision[] }
type Model = { provider?: string; model?: string; paid?: boolean }
type Plan = { status: 'NONE' | 'RUNNING' | 'COMPLETED' | 'PARTIAL' | 'FAILED' | 'INTERRUPTED'; configured: boolean; screensAvailable?: boolean; updatedAt?: string; model?: Model
  plan?: { featureCount?: number; doneCount?: number; features?: Feature[]; counts?: Record<string, number>; usage?: Record<string, number> } }

export const planLabels: Record<string, string> = { EXECUTE: '자동 실행', NOT_APPLICABLE: '해당 없음 제안', NEEDS_INPUT: '시험 자료 필요', MANUAL: '수동 시험' }
const statusLabels: Record<string, string> = { NONE: '아직 없음', RUNNING: '만드는 중', COMPLETED: '완료', PARTIAL: '일부 기능 실패', FAILED: '실패', INTERRUPTED: '중단됨(만든 부분까지 반영)' }
const errors: Record<string, string> = { CLAUDE_NOT_CONFIGURED: 'LLM 연결 설정이 없거나 로컬 모델이 설치되지 않았습니다.', TC_PLAN_UNAVAILABLE: 'LLM 검토 서비스에 연결하지 못했습니다.', CLAUDE_CREDIT_EXHAUSTED: 'Anthropic API 크레딧 부족 · 충전 후 다시 만들기', CLAUDE_RATE_LIMIT: '요청 한도 초과 · 잠시 후 다시 만들기', CLAUDE_UNAVAILABLE: 'LLM 일시 장애(로컬이면 Ollama 실행 여부 확인)', CLAUDE_BAD_OUTPUT: 'LLM 응답 형식 오류', CLAUDE_TRUNCATED: 'LLM 응답이 길이 한도에서 잘림' }

export function TestPlanPanel({ submissionId, memberId, setId, disabled }: { submissionId: string; memberId: string; setId: string; disabled: boolean }) {
  const [plan, setPlan] = useState<Plan | null>(null), [error, setError] = useState(''), [busy, setBusy] = useState(false), [filter, setFilter] = useState('NOT_EXECUTE')
  const url = `/api/submissions/${submissionId}/menu-test-cases/${setId}/test-plan`
  const call = useCallback(async (method = 'GET', all = false) => {
    const response = await fetch(all ? `${url}?all=true` : url, { method, headers: { 'X-Member-Id': memberId } })
    const data = await response.json().catch(() => ({}))
    if (!response.ok) throw new Error(data.message || `시험 계획을 불러오지 못했습니다. (HTTP ${response.status})`)
    setPlan(data)
  }, [url, memberId])
  useEffect(() => { setPlan(null); void call().catch(e => setError(e.message)) }, [call])
  useEffect(() => {
    if (plan?.status !== 'RUNNING') return
    const timer = window.setInterval(() => { void call().catch(() => undefined) }, 4000)
    return () => window.clearInterval(timer)
  }, [plan?.status, call])
  const start = async (all = false) => { if (plan?.model?.paid !== false && !window.confirm(`${plan?.model?.model || 'Claude'} API를 기능마다 호출합니다. 호출 비용이 듭니다. 계속할까요?`)) return; setBusy(true); setError(''); try { await call('POST', all) } catch (e) { setError(e instanceof Error ? e.message : '요청 실패') } finally { setBusy(false) } }
  const features = plan?.plan?.features || []
  const rows = features.flatMap(feature => (feature.decisions || []).map(decision => ({ feature, decision })))
    .filter(({ decision }) => filter === 'ALL' || (filter === 'NOT_EXECUTE' ? decision.decision !== 'EXECUTE' : decision.decision === filter))
  const failed = features.filter(feature => feature.error)
  const counts = plan?.plan?.counts || rows.reduce<Record<string, number>>((all, row) => ({ ...all, [row.decision.decision]: (all[row.decision.decision] || 0) + 1 }), {})
  return <details className="test-plan-panel" open={plan?.status === 'RUNNING' || plan?.status === 'NONE'}>
    <summary>시험 계획 (LLM) · {statusLabels[plan?.status || 'NONE']}{plan?.status === 'RUNNING' ? ` ${plan.plan?.doneCount || 0}/${plan.plan?.featureCount || 0}개 기능` : ''}</summary>
    <p className="response-empty">TC는 템플릿에서 만들어져 제품과 딱 맞지 않습니다. 실행 전에 LLM이 기능마다 TC와 02 수집 화면을 보고 TC별로 자동 실행·해당 없음 제안·시험 자료 필요·수동 시험을 정하고, 자동 실행 TC에는 실제 화면 이름으로 쓴 절차를 붙입니다. P/F는 정하지 않습니다. TC 생성 화면에서 수행 방식을 직접 정한 TC는 계획보다 우선합니다. 계획은 다음 "시험 실행 준비"부터 반영됩니다.</p>
    {plan && !plan.configured && <p role="alert">LLM 검토 서비스가 설정되지 않아 계획을 만들 수 없습니다.</p>}
    {plan?.model?.model && <p>사용 모델: <strong>{plan.model.model}</strong> · {plan.model.provider === 'ollama' ? '로컬(비용 없음, 기능 하나씩 처리해 느림)' : 'Anthropic API(유료)'} <small>모델은 서버 설정 LLM_USE_TC_PLAN=local|&lt;로컬 모델 버전&gt;|haiku|sonnet|opus 로 바꿉니다.</small></p>}
    {plan?.screensAvailable === false && <p className="functional-menu-warning">완료된 02 화면 수집이 없어 TC 문구만으로 계획합니다. 실제 화면 이름이 들어간 절차를 받으려면 02 화면 수집을 먼저 완료하세요.</p>}
    {error && <p role="alert">{error}</p>}
    <div className="tc-generate-toolbar">{(!plan || plan.status === 'NONE' || !!failed.length || ['FAILED', 'INTERRUPTED'].includes(plan.status)) && <button className="quiet-button" disabled={disabled || busy || !plan?.configured || plan?.status === 'RUNNING'} onClick={() => void start()}>{plan && plan.status !== 'NONE' ? '못 만든 기능만 다시 만들기' : '시험 계획 만들기'}</button>}
      {plan && plan.status !== 'NONE' && <button className="quiet-button" disabled={disabled || busy || !plan.configured || plan.status === 'RUNNING'} onClick={() => { if (window.confirm('모든 기능의 계획을 처음부터 다시 만듭니다.')) void start(true) }}>전체 다시 만들기</button>}
      {plan?.status === 'RUNNING' && <span role="status"><span className="spinner" /> 기능별로 LLM이 검토하는 중입니다.</span>}</div>
    {!!Object.keys(counts).length && <p>{Object.entries(planLabels).map(([key, label]) => `${label} ${(counts[key] || 0).toLocaleString()}개`).join(' · ')}</p>}
    {!!failed.length && <p role="alert">계획을 만들지 못한 기능 {failed.length}개(기존 방식으로 실행): {failed.map(feature => `${feature.featurePath.slice(1).join(' > ')} (${errors[feature.error || ''] || feature.error})`).join(', ')}</p>}
    {!!features.length && <>
      <div className="tc-output-toolbar" aria-label="계획 결정별 보기">{[['NOT_EXECUTE', '실행 외 결정'], ['ALL', '전체'], ...Object.entries(planLabels)].map(([key, label]) => <button key={key} className="quiet-button" aria-pressed={filter === key} onClick={() => setFilter(key)}>{label}</button>)}</div>
      <div className="table-scroll"><table className="tc-table"><thead><tr><th>TC</th><th>기능</th><th>계획</th><th>이유·근거</th><th>절차·확인</th></tr></thead><tbody>
        {rows.slice(0, 200).map(({ feature, decision }) => <tr key={decision.caseId}><td>{decision.tcId}</td><td>{feature.featurePath.slice(1).join(' > ')}{!feature.screen && <small> · 수집 화면 없음</small>}</td>
          <td><span className={`plan-decision plan-${decision.decision.toLowerCase()}`}>{planLabels[decision.decision]}</span></td>
          <td>{decision.reason}{decision.evidence && <small> 근거: {decision.evidence}</small>}{!!decision.missing.length && <small> 필요: {decision.missing.join(', ')}</small>}</td>
          <td>{!!decision.steps.length && <ol>{decision.steps.map((step, i) => <li key={i}>{step}</li>)}</ol>}{decision.check && <small>확인: {decision.check}</small>}</td></tr>)}
      </tbody></table></div>
      {rows.length > 200 && <p>앞 200개만 표시합니다.</p>}
    </>}
  </details>
}
