import { useCallback, useEffect, useState } from 'react'
import { apiFetch } from './apiFetch'

type Evidence = { role: string; quote: string }
type Fact = { evidence: Evidence[] }
type Output = {
  product: ({ name: string | null; version: string | null; supplier: string | null } & Fact) | null
  documents: { role: string; present: boolean; readable: boolean; note: string }[]
  environment: ({ item: string } & Fact)[]
  features: ({ name: string; description: string; sources: string[] } & Fact)[]
  terminology: ({ term: string; variants: string[] } & Fact)[]
  scope: { included: ({ item: string } & Fact)[]; excluded: ({ item: string } & Fact)[] }
  crossDocumentDifferences: { topic: string; statements: Evidence[]; note: string }[]
  requests: { item: string; reason: string }[]
  uncertainties: string[]
  unverified: { section: string; value: Record<string, unknown> }[]
  verification?: { quotes: number; passed: number; removed: number; unverifiedItems: number }
}
type Summary = {
  summaryId: string
  status: 'RUNNING' | 'COMPLETED' | 'FAILED'
  model: string | null
  error: string | null
  createdAt: string
  finishedAt?: string
  output?: Output
  usage?: { input: number; cacheRead: number; cacheWrite: number; output: number }
}
type View = { eligible: boolean; running: boolean; summary: Summary | null; stale: boolean | null }

const roleLabels: Record<string, string> = {
  AGREEMENT: '시험합의서', FUNCTION_LIST: '기능리스트', MANUAL: '사용자 매뉴얼', CONSULTATION: '상담서',
  PRODUCT_INFO: '제품 정보 기재사항', PRODUCT_DESCRIPTION: '제품설명서',
}
const sectionLabels: Record<string, string> = {
  product: '제품 정보', environment: '지원 환경', features: '기능', terminology: '용어 표기',
  'scope.included': '시험 범위(포함)', 'scope.excluded': '시험 범위(제외)', crossDocumentDifferences: '문서 간 차이',
}
const failures: Record<string, string> = {
  INTERRUPTED: '서버가 재시작되어 요약이 중단됐습니다. 다시 만들어 주세요.',
  INPUT_TOO_LARGE: '문서 분량이 요약 한도를 넘었습니다. 문서를 나누거나 줄인 뒤 다시 만들어 주세요.',
  TIMEOUT: '요약 호출이 15분 안에 끝나지 않아 중단됐습니다. 다시 만들어 주세요.',
  CLAUDE_REFUSED: '모델이 이 자료의 처리를 거절했습니다. 자료 내용을 확인해 주세요.',
  CLAUDE_TRUNCATED: '요약 결과가 한도를 넘어 완성되지 않았습니다.',
  FINGERPRINT_CHANGED: '검사 기준이 바뀌어 결과를 저장하지 않았습니다. 다시 만들어 주세요.',
}

function EvidenceList({ items }: { items: Evidence[] }) {
  if (items.length === 0) return <span className="test-set-summary-muted">근거 없음</span>
  return (
    <details className="test-set-evidence">
      <summary>근거 {items.length}개 보기</summary>
      <ul>
        {items.map((item, index) => (
          <li key={index}><strong>{roleLabels[item.role] ?? item.role}</strong><blockquote>{item.quote}</blockquote></li>
        ))}
      </ul>
    </details>
  )
}

function unverifiedLabel(value: Record<string, unknown>): string {
  const text = value.name ?? value.item ?? value.term ?? value.topic ?? value.description
  return typeof text === 'string' && text ? text : '이름 없는 항목'
}

function Result({ output, usage, model, stale }: { output: Output; usage?: Summary['usage']; model: string | null; stale: boolean | null }) {
  const featureCount = output.features.length
  return (
    <div className="test-set-summary-grid">
      <section aria-label="제품 정보">
        <h3>제품 정보</h3>
        {output.product ? (
          <>
            <p>{output.product.name ?? '제품명 미기재'} {output.product.version ? `· ${output.product.version}` : ''}</p>
            <p className="test-set-summary-muted">공급자: {output.product.supplier ?? '미기재'}</p>
            <EvidenceList items={output.product.evidence} />
          </>
        ) : <p>문서에서 제품 정보를 찾지 못했습니다.</p>}
      </section>
      <section aria-label="문서별 상태">
        <h3>문서별 상태</h3>
        <ul>
          {output.documents.map((row) => (
            <li key={row.role}>
              {roleLabels[row.role] ?? row.role}: {!row.present ? '미등록' : row.readable ? '읽음' : `읽지 못함${row.note ? ` (${row.note})` : ''}`}
            </li>
          ))}
        </ul>
      </section>
      <section aria-label="지원 환경">
        <h3>지원 환경</h3>
        {output.environment.length === 0 ? <p>지원 환경 정보가 없습니다.</p> : (
          <ul>{output.environment.map((item, index) => <li key={index}>{item.item}<EvidenceList items={item.evidence} /></li>)}</ul>
        )}
      </section>
      <section aria-label="기능" className="test-set-summary-wide">
        <h3>기능 {featureCount}개</h3>
        {featureCount === 0 ? <p>기능 정보가 없습니다.</p> : (
          <details>
            <summary>기능 목록 펼치기</summary>
            <ul>
              {output.features.map((feature, index) => (
                <li key={index}>
                  <strong>{feature.name}</strong> — {feature.description}
                  <br /><small>출처: {feature.sources.map((role) => roleLabels[role] ?? role).join(', ') || '미기재'}</small>
                  <EvidenceList items={feature.evidence} />
                </li>
              ))}
            </ul>
          </details>
        )}
      </section>
      <section aria-label="용어 표기">
        <h3>용어 표기</h3>
        {output.terminology.length === 0 ? <p>용어 표기 차이가 없습니다.</p> : (
          <ul>{output.terminology.map((term, index) => (
            <li key={index}>{term.term}{term.variants.length > 0 && <> · 다른 표기: {term.variants.join(', ')}</>}<EvidenceList items={term.evidence} /></li>
          ))}</ul>
        )}
      </section>
      <section aria-label="시험 범위">
        <h3>시험 범위</h3>
        <p>포함</p>
        {output.scope.included.length === 0 ? <p className="test-set-summary-muted">없음</p> : (
          <ul>{output.scope.included.map((item, index) => <li key={index}>{item.item}<EvidenceList items={item.evidence} /></li>)}</ul>
        )}
        <p>제외</p>
        {output.scope.excluded.length === 0 ? <p className="test-set-summary-muted">없음</p> : (
          <ul>{output.scope.excluded.map((item, index) => <li key={index}>{item.item}<EvidenceList items={item.evidence} /></li>)}</ul>
        )}
      </section>
      <section aria-label="문서 간 차이" className="test-set-summary-wide">
        <h3>문서 간 차이</h3>
        {output.crossDocumentDifferences.length === 0 ? <p>문서끼리 다르게 적힌 내용이 찾아지지 않았습니다.</p> : (
          <ul>{output.crossDocumentDifferences.map((difference, index) => (
            <li key={index}>
              <strong>{difference.topic}</strong>
              <EvidenceList items={difference.statements} />
              {difference.note && <small>{difference.note}</small>}
            </li>
          ))}</ul>
        )}
        <p className="test-set-summary-muted">어느 문서가 맞는지는 판단하지 않았습니다.</p>
      </section>
      <section aria-label="업체 요청 후보" className="test-set-summary-wide">
        <h3>업체 요청 후보</h3>
        {output.requests.length === 0 ? <p>추가로 요청할 정보가 없습니다.</p> : (
          <ul>{output.requests.map((request, index) => <li key={index}><strong>{request.item}</strong> — {request.reason}</li>)}</ul>
        )}
      </section>
      <section aria-label="확인하지 못한 것">
        <h3>확인하지 못한 것</h3>
        {output.uncertainties.length === 0 ? <p>없음</p> : (
          <ul>{output.uncertainties.map((text, index) => <li key={index}>{text}</li>)}</ul>
        )}
        {output.unverified.length > 0 && (
          <details>
            <summary>근거를 찾지 못해 뺀 항목 {output.unverified.length}개</summary>
            <ul>{output.unverified.map((entry, index) => (
              <li key={index}>{sectionLabels[entry.section] ?? entry.section}: {unverifiedLabel(entry.value)}</li>
            ))}</ul>
          </details>
        )}
      </section>
      <section aria-label="근거 검증과 사용량" className="test-set-summary-wide">
        <h3>근거 검증과 사용량</h3>
        {output.verification && (
          <p className="test-set-summary-stats">
            <span>인용 {output.verification.quotes.toLocaleString()}개</span>
            <span>통과 {output.verification.passed.toLocaleString()}개</span>
            <span>제거 {output.verification.removed.toLocaleString()}개</span>
            <span>근거 없이 뺀 항목 {output.verification.unverifiedItems.toLocaleString()}개</span>
          </p>
        )}
        <p className="test-set-summary-muted">
          {stale === true ? '문서가 바뀌었습니다. 이 요약은 이전 문서 기준입니다. ' : ''}
          모델 {model ?? '미기록'}
          {usage && ` · 입력 ${usage.input.toLocaleString()} · 캐시 읽기 ${usage.cacheRead.toLocaleString()} · 캐시 쓰기 ${usage.cacheWrite.toLocaleString()} · 출력 ${usage.output.toLocaleString()} 토큰`}
        </p>
      </section>
    </div>
  )
}

export function TestSetSummaryPanel({ submissionId, memberId, parsedCount, revision, active }: { submissionId: string; memberId: string; parsedCount: number; revision: string; active: boolean }) {
  const [view, setView] = useState<View | null>(null)
  const [error, setError] = useState('')
  const [starting, setStarting] = useState(false)
  const base = `/api/submissions/${submissionId}/test-set-summary`
  const running = view?.running === true || view?.summary?.status === 'RUNNING'
  const load = useCallback(async (signal?: AbortSignal) => {
    try {
      const response = await apiFetch(base, { signal, headers: { 'X-Member-Id': memberId } })
      const value = await response.json() as View
      if (!signal?.aborted) { setView(value); setError('') }
    } catch (e) {
      if (!signal?.aborted) setError(e instanceof Error ? e.message : '시험 세트 요약을 불러오지 못했습니다.')
    }
  }, [base, memberId])

  // 자료가 바뀌면(업로드·교체) 서버의 최신성 판정을 다시 받는다
  useEffect(() => {
    const controller = new AbortController()
    void load(controller.signal)
    return () => controller.abort()
  }, [load, revision])

  // 만드는 중에는 3초마다 조회한다. 화면이 보이지 않을 때는 건너뛰고, 다시 보이면 바로 조회한다
  useEffect(() => {
    if (!running || !active) return
    const refresh = () => { if (document.visibilityState === 'visible') void load() }
    const timer = window.setInterval(refresh, 3000)
    document.addEventListener('visibilitychange', refresh)
    return () => { window.clearInterval(timer); document.removeEventListener('visibilitychange', refresh) }
  }, [running, active, load])

  const start = async () => {
    setStarting(true)
    setError('')
    try {
      await apiFetch(base, { method: 'POST', headers: { 'X-Member-Id': memberId } })
      await load()
    } catch (e) {
      setError(e instanceof Error ? e.message : '시험 세트 요약을 만들지 못했습니다.')
    } finally {
      setStarting(false)
    }
  }

  const summary = view?.summary ?? null
  const stale = view?.stale ?? null
  // 같은 문서 기준의 완료 요약은 다시 만들 필요가 없다. 다시 만들기는 실패했거나 문서가 바뀌었을 때만 보인다
  const needsBuild = !summary || summary.status === 'FAILED' || stale === true
  const badge = running ? '만드는 중' : summary?.status === 'COMPLETED' ? (stale === true ? '다시 만들기 필요' : '완료')
    : summary?.status === 'FAILED' ? '실패' : '없음'

  return (
    <section className="test-set-summary" aria-label="시험 세트 요약">
      <div className="test-set-summary-head">
        <div>
          <h2>시험 세트 요약</h2>
          <p>등록된 모든 문서를 한 번 읽어 정리한 사실 요약입니다. 결함 판정이 아니며, 각 항목은 원문 근거와 함께 보여 줍니다.</p>
        </div>
        <div className="test-set-summary-actions">
          <span className="workspace-badge" role="status">{badge}</span>
          {needsBuild && (
            <button type="button" className="primary-button" disabled={!view || !view.eligible || parsedCount === 0 || starting || running} onClick={() => void start()}>
              {starting ? '요청 중…' : summary ? '다시 만들기' : '요약 만들기'}
            </button>
          )}
        </div>
      </div>
      {!view && !error && <p role="status"><span className="spinner" aria-hidden="true" /> 시험 세트 요약을 불러오는 중입니다.</p>}
      {view && !view.eligible && <p className="test-set-summary-warning" role="status">읽을 수 있는 문서가 없어 요약을 만들 수 없습니다. 문서를 먼저 등록해 주세요.</p>}
      {error && <p role="alert" className="error-copy">{error}</p>}
      {running && <p role="status"><span className="spinner" aria-hidden="true" /> 요약을 만드는 중입니다. 문서가 많으면 몇 분 걸릴 수 있으며, 화면을 떠나도 서버에서 계속 처리합니다.</p>}
      {summary?.status === 'FAILED' && <p role="alert" className="error-copy">{failures[summary.error ?? ''] ?? '요약 서비스에 연결하지 못했거나 오류가 발생했습니다. 잠시 후 다시 만들어 주세요.'}</p>}
      {summary?.status === 'COMPLETED' && stale === true && <p role="status" className="test-set-summary-warning">문서가 바뀌었습니다. 아래 내용은 이전 문서 기준이므로 다시 만들어 주세요.</p>}
      {summary?.status === 'COMPLETED' && stale === null && <p role="status" className="test-set-summary-muted">검사 기준을 확인하지 못해 문서 변경 여부를 알 수 없습니다.</p>}
      {!summary && view?.eligible && !running && <p>아직 만든 요약이 없습니다. 요약 만들기를 누르면 등록된 문서를 모두 읽어 정리합니다.</p>}
      {summary?.status === 'COMPLETED' && summary.output && <Result output={summary.output} usage={summary.usage} model={summary.model} stale={stale} />}
    </section>
  )
}
