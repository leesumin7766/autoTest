import { useCallback, useEffect, useState } from 'react'
import { apiFetch as fetch } from './apiFetch'

type Item = { quote: string; role: string; filename: string }
type Knowledge = {
  menus: (Item & { path: string[]; purpose: string })[]
  features: (Item & { name: string; menuPath: string[]; summary: string })[]
  navigation: (Item & { target: string; steps: string[] })[]
  terms: (Item & { term: string; meaning: string })[]
  scope: (Item & { item: string; included: boolean })[]
  droppedUngrounded?: number
  chunks?: number
}
type Status = {
  status: 'WAITING_DOCUMENTS' | 'QUEUED' | 'RUNNING' | 'READY' | 'FAILED' | 'OUTDATED'
  enabled: boolean
  attempts?: number
  maxAttempts?: number
  model?: string
  errorCode?: string
  startedAt?: string
  completedAt?: string
  counts?: Record<'menus' | 'features' | 'navigation' | 'terms' | 'scope', number>
  knowledge?: Knowledge
}

const labels: Record<Status['status'], string> = {
  WAITING_DOCUMENTS: '자료 검증이 끝나면 시작합니다',
  QUEUED: '대기 중',
  RUNNING: 'LLM이 자료를 읽는 중',
  READY: '완료',
  FAILED: '실패',
  OUTDATED: '자료가 바뀌어 다시 만들 예정',
}
const errors: Record<string, string> = {
  REVIEW_UNAVAILABLE: '검토 서비스 또는 로컬 LLM에 연결하지 못했습니다',
  CLAUDE_TRUNCATED: '답변이 길어 중간에 끊겼습니다',
  CLAUDE_BAD_OUTPUT: 'LLM 답변 형식이 올바르지 않습니다',
  LLM_NOT_CONFIGURED: 'LLM 설정이 없습니다',
  PRODUCT_KNOWLEDGE_INVALID: '정리 결과가 올바르지 않습니다',
}
const time = (value?: string) => value ? new Date(value).toLocaleString('ko-KR', { month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit' }) : ''

/** 01 자료 등록: 로컬 LLM이 등록 자료로 만든 시험별 제품 지식. 02 화면 수집·06 매뉴얼 검토가 이 내용을 알고 판단한다. */
export function ProductKnowledgePanel({ submissionId, deliveryStatus }: { submissionId: string; deliveryStatus: string }) {
  const [state, setState] = useState<Status | null>(null)
  const [busy, setBusy] = useState(false)
  const [failure, setFailure] = useState('')
  const base = `/api/submissions/${submissionId}/product-knowledge`

  const refresh = useCallback(async (signal?: AbortSignal) => {
    try {
      const response = await fetch(base, { signal })
      if (response.ok) { setState(await response.json() as Status); setFailure('') }
    } catch { /* The next poll retries. */ }
  }, [base])

  useEffect(() => {
    const controller = new AbortController()
    void refresh(controller.signal)
    return () => controller.abort()
  }, [refresh, deliveryStatus])

  const waiting = state && ['QUEUED', 'RUNNING', 'OUTDATED'].includes(state.status) || (state?.status === 'WAITING_DOCUMENTS' && deliveryStatus === 'PENDING')
  useEffect(() => {
    if (!waiting) return
    const controller = new AbortController()
    const timer = window.setInterval(() => void refresh(controller.signal), 15000)
    return () => { window.clearInterval(timer); controller.abort() }
  }, [waiting, refresh])

  const regenerate = async () => {
    setBusy(true)
    try {
      const response = await fetch(`${base}/regenerate`, { method: 'POST' })
      if (response.ok) setState(await response.json() as Status)
      else setFailure('다시 만들기를 요청하지 못했습니다.')
    } finally { setBusy(false) }
  }

  if (!state) return null
  const knowledge = state.knowledge
  const failedForGood = state.status === 'FAILED' && (state.attempts ?? 0) >= (state.maxAttempts ?? 3)
  return <div className={`product-knowledge product-knowledge-${state.status.toLowerCase()}`} role="status">
    <span>LLM 제품 지식: <strong>{labels[state.status]}</strong>
      {state.status === 'RUNNING' && state.startedAt && ` · ${time(state.startedAt)} 시작, 자료 크기에 따라 수십 분 걸립니다`}
      {state.status === 'READY' && state.completedAt && ` · ${time(state.completedAt)}${state.model ? ` · ${state.model}` : ''}`}
    </span>
    {state.status === 'RUNNING' && <p className="document-progress"><span className="spinner" aria-hidden="true" /> 등록 자료에서 메뉴 구성, 기능, 화면 이동 방법, 용어, 시험 범위를 정리하고 있습니다. 화면 수집과 매뉴얼 검토가 이 내용을 참고합니다.</p>}
    {state.status === 'FAILED' && <span className="error-copy">{errors[state.errorCode || ''] || state.errorCode || '알 수 없는 오류'}{failedForGood ? ` · ${state.attempts}회 실패해 자동 재시도를 멈췄습니다.` : ' · 잠시 뒤 자동으로 다시 시도합니다.'}</span>}
    {!state.enabled && <span className="error-copy">검토 서비스 연결 설정이 없어 만들 수 없습니다.</span>}
    {state.counts && <span>메뉴 {state.counts.menus} · 기능 {state.counts.features} · 화면 이동 {state.counts.navigation} · 용어 {state.counts.terms} · 시험 범위 {state.counts.scope}
      {knowledge?.droppedUngrounded ? ` · 원문에서 확인되지 않아 뺀 항목 ${knowledge.droppedUngrounded}건` : ''}</span>}
    {['READY', 'FAILED'].includes(state.status) && <button className="quiet-button" type="button" disabled={busy} onClick={() => void regenerate()}>다시 만들기</button>}
    {failure && <span className="error-copy">{failure}</span>}
    {knowledge && <details className="product-knowledge-detail">
      <summary>정리된 내용 보기</summary>
      <KnowledgeList title="메뉴 구성" items={knowledge.menus.map(m => [m.path.join(' > '), m.purpose, m])} />
      <KnowledgeList title="기능" items={knowledge.features.map(f => [f.name + (f.menuPath.length ? ` (${f.menuPath.join(' > ')})` : ''), f.summary, f])} />
      <KnowledgeList title="화면 이동 방법" items={knowledge.navigation.map(n => [n.target, n.steps.join(' → '), n])} />
      <KnowledgeList title="용어" items={knowledge.terms.map(t => [t.term, t.meaning, t])} />
      <KnowledgeList title="시험 범위" items={knowledge.scope.map(s => [`${s.included ? '포함' : '제외'}: ${s.item}`, '', s])} />
    </details>}
  </div>
}

function KnowledgeList({ title, items }: { title: string; items: [string, string, Item][] }) {
  if (!items.length) return null
  return <section><h4>{title} <span>{items.length}건</span></h4><ul>{items.map(([head, body, item], index) => <li key={index}>
    <strong>{head}</strong>{body && <span>{body}</span>}<small title={item.filename}>근거: “{item.quote}”</small></li>)}</ul></section>
}
