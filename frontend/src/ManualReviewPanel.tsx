import { useCallback, useEffect, useRef, useState } from 'react'
import { ApiError, apiFetch, describeActiveJob, type ActiveJob } from './apiFetch'
import { RunProgress } from './RunProgress'
import { CandidateCard, type Candidate, type Decision, type DecisionBody } from './ManualReviewCandidate'
import { criterionGroupLabels, criterionGroup, criterionNames, roleLabels, unverifiedReasonLabels, type CriterionGroup } from './defectCriteria'

/** 검토 대상 문서(사용자 매뉴얼·제품설명서). 형식은 가리지 않는다 */
export type ReviewDocument = { role: string; fileId: string; originalFilename: string; status: string; format: string }
/** 참고 자료 6종의 등록·처리 상태(status 가 PARSED 면 처리 완료) */
export type ReferenceStatus = { role: string; status: string }
type ClaudeOutput = {
  model?: string | null
  fingerprint?: string
  usage?: { input?: number; cacheRead?: number; cacheWrite?: number; output?: number }
  failures?: { customId: string; code: string }[]
  unverified?: { criterionId?: string; title?: string; reason: string }[]
}
/** 문서 체크리스트 항목별 판정(04 TC 템플릿의 제품설명서·사용자취급설명서 항목) */
type ChecklistRow = { id: string; role: string; item: string; defectSummary: string; severity: string; verdict: string
  evidence: { role: string; blockId: string | null; quote: string }[]; reason: string; coverage: string; note: string }
type Output = {
  checklist?: ChecklistRow[]
  pageCount: number; reviewedChunks?: number; failedChunks?: number; catalogVersion?: string; catalogProducts?: string[]
  candidates: Candidate[]; warnings: string[]; options?: { checks?: string[] }; claude?: ClaudeOutput
}
type Review = { jobId: string; manualFileId: string; filename: string; status: string; createdAt: string; asOf: string; errorCode?: string; stale: boolean; decisions?: Record<string, Decision>; attempt?: number; resumable?: boolean; progress?: { totalPages: number; currentPage: number; completedPages: number; stage: string; elapsedMs: number }; output?: Output }
type View = { job: Review | null; history: Review[]; activeElsewhere?: ActiveJob | null }
type CheckKey = 'TYPO' | 'EOL' | 'DOC_CONTENT' | 'DOC_REFERENCE' | 'DOC_MENU' | 'DOC_EXECUTION' | 'CHECKLIST'
type Availability = { ok: boolean; text: string }
type CrawlAvailability = Availability & { jobId?: string; menuLocation: boolean }
type Readiness = { crawl: CrawlAvailability; execution: Availability }
type CrawlView = { job: { jobId: string; status: string; purpose?: string; updatedAt: string } | null }
type MenuView = { job: { status: string; stale: boolean; generationMode?: string; crawlJobId?: string | null; output?: { completionStatus?: string } | null } | null; crawls?: { jobId: string; pageCount: number; createdAt: string }[] }
type ExecutionView = { run: { status: string; passCount: number; failCount: number; naCount: number } | null }
type DecisionFilter = 'ALL' | 'PENDING' | 'CONFIRMED' | 'DISMISSED'

const labels: Record<string, string> = { RUNNING: '검토 진행 중', PAUSING: '중단 확인 중', PAUSED: '검토 중단됨', COMPLETED: '검사 완료', PARTIAL: '일부 검사 미완료', FAILED: '분석 실패', INTERRUPTED: '분석 중단' }
// EXTRACTING·PAGE_DONE·COUNTING 은 예전 페이지 단위 작업(totalPages > 0)의 기록을 보여 줄 때만 쓴다
const stages: Record<string, string> = { PREPARING: '준비 중', EOL: '지원 종료 표기 확인 중', REVIEWING: '지원 종료 표기 검토 중', CLAUDE_SUBMITTING: 'Claude 검토 요청 중', CLAUDE_WAITING: 'Claude 검토 대기 중(배치 처리)', CLAUDE_VERIFYING: '근거 확인·후보 정리 중', FINALIZING: '최종 결과 저장 중', PAUSING: '현재 처리 중단 확인 중', PAUSED: '중단됨', INTERRUPTED: '중단됨', FAILED: '처리 실패', COMPLETED: '검토 완료', PARTIAL: '검토 종료 · 확인 필요', EXTRACTING: 'PDF 텍스트·OCR 확인 중', PAGE_DONE: '페이지 결과 저장 중' }
const failures: Record<string, string> = {
  OCR_BUSY: '이전 OCR 작업이 처리 중입니다. 잠시 후 다시 시작해 주세요.',
  SERVER_RESTARTED: '서버가 재시작되어 중단됐습니다. 이어서 검토할 수 있습니다.',
  RESULT_TOO_LARGE: '결과 크기 한도를 초과했습니다. 문서를 나누어 다시 등록해 주세요.',
  TEXT_TOO_LARGE: '추출 텍스트 한도를 초과했습니다. 문서를 나누어 다시 등록해 주세요.',
  CONTEXT_CHANGED: '근거 자료나 검사 기준이 바뀌었습니다. 기존 결과는 보존되며 새 검토가 필요합니다.',
  FINGERPRINT_CHANGED: '검토 기준(프롬프트·모델)이 바뀌어 결과를 저장하지 않았습니다. 새로 검토해 주세요.',
  CLAUDE_BATCH_TIMEOUT: 'Claude 배치 처리가 26시간 안에 끝나지 않아 중단했습니다. 새로 검토해 주세요.',
  PAGE_TEXT_UNAVAILABLE: '글자를 읽지 못한 페이지가 있어 Claude 검토에서 빠졌습니다.',
  CLAUDE_AUTH: 'Claude 인증에 실패했습니다. 서버의 연결 설정을 확인해 주세요.',
  CLAUDE_RATE_LIMIT: 'Claude 요청 한도에 걸렸습니다. 잠시 후 다시 시도해 주세요.',
  CLAUDE_CREDIT_EXHAUSTED: 'Anthropic API 크레딧이 부족합니다. 충전한 뒤 다시 시도해 주세요.',
  CLAUDE_UNAVAILABLE: 'Claude 서비스에 연결하지 못했습니다. 잠시 후 다시 시도해 주세요.',
  CLAUDE_NOT_CONFIGURED: 'Claude 연결 설정이 없어 검토를 실행할 수 없습니다.',
  INPUT_TOO_LARGE: '검토 입력이 한도를 넘었습니다. 문서를 나누어 다시 등록하거나 검사 항목을 줄여 주세요.',
  SERVICE_UNAVAILABLE: '매뉴얼 검토 서비스에 연결할 수 없어 중단했습니다. 서비스가 켜진 뒤 이어서 검토할 수 있습니다.',
  STOP_NOT_CONFIRMED: '처리 중단을 아직 확인하지 못했습니다. 중단 확인을 재시도해 주세요. 15분 안에 확인되지 않으면 자동으로 정리됩니다.',
  STOP_CONFIRMED_LATE: '처리 중단이 늦게 확인되어 정리했습니다. 저장된 결과부터 이어서 검토할 수 있습니다.',
  STOP_TIMEOUT: '15분 동안 처리 중단을 확인하지 못해 정리했습니다. 저장된 결과부터 이어서 검토할 수 있습니다.',
}
const claudeFailureLabels: Record<string, string> = { CHECKLIST_INPUT_TOO_LARGE: '문서가 너무 커서 체크리스트 검수를 하지 못함', CLAUDE_ERRORED: '모델 처리 오류', CLAUDE_CANCELED: '취소됨', CLAUDE_EXPIRED: '배치 만료', CLAUDE_REFUSED: '모델이 처리를 거절함', CLAUDE_TRUNCATED: '결과가 한도를 넘어 잘림' }
const documentStatusLabels: Record<string, string> = { PARSED: '처리 완료', FAILED: '처리 실패', UPLOADED: '처리 전' }
const checkOptions: { value: CheckKey; name: string; description: string; requires?: 'crawl' | 'execution'; requirement?: string }[] = [
  { value: 'TYPO', name: '오탈자·용어 표기', description: '철자·띄어쓰기·같은 대상의 다른 표기' },
  { value: 'EOL', name: '지원 종료 SW 표기', description: '기준표(lifecycle.json)로 코드 판단' },
  { value: 'DOC_CONTENT', name: '설명서 필수 내용', description: '목차·공급자·지원·설치·문제해결 정보 등 누락' },
  { value: 'CHECKLIST', name: '문서 체크리스트 검수', description: '04 TC 템플릿의 제품설명서·사용자취급설명서 항목을 문서 전체로 판정(제공·미제공·해당 없음)' },
  { value: 'DOC_REFERENCE', name: '참고 자료와 다른 내용', description: '시험합의서·기능리스트 등 참고 자료와 다르게 적힌 내용' },
  { value: 'DOC_MENU', name: '설명서 ↔ 실제 화면(02 수집)', description: '메뉴 경로·버튼명·화면 구성 차이', requires: 'crawl', requirement: '화면 수집 근거' },
  { value: 'DOC_EXECUTION', name: '설명서 ↔ 시험 실행 결과', description: '설명서 동작과 05 실행 결과 차이', requires: 'execution', requirement: '시험 실행 근거' },
]
// 예전 작업의 검사 항목(문서 간 차이)도 이름으로 보여 준다
const checkNames: Record<string, string> = { ...Object.fromEntries(checkOptions.map(option => [option.value, option.name])), DOC_DOC: '문서 간 차이(예전 검사)' }
const defaultChecks: CheckKey[] = ['TYPO', 'EOL', 'DOC_CONTENT', 'DOC_REFERENCE', 'CHECKLIST']
const verdictLabels: Record<string, string> = { PROVIDED: '제공', NOT_PROVIDED: '미제공', NOT_APPLICABLE: '해당 없음', UNSURE: '판단 보류', TARGET_MISSING: '문서 없음' }
const checklistNotes: Record<string, string> = { NOT_ANSWERED: 'Claude 가 판정하지 않음', EVIDENCE_NOT_VERIFIED: '근거 인용을 원문에서 확인하지 못함' }
const referenceRoleCount = Object.keys(roleLabels).length
const unknownAvailability: Availability = { ok: false, text: '확인하지 못함' }
const unknownCrawl: CrawlAvailability = { ...unknownAvailability, menuLocation: false }
const checking: Availability = { ok: false, text: '확인 중' }

function statusLabel(status: string): string {
  return documentStatusLabels[status] ?? status
}
// 02 화면 수집: 서버와 같은 기준(완료됐고 수집 페이지가 있는 가장 최근 CRAWL)으로 본다. 완료 목록은 functional-menu 의 crawls 를 쓰고,
// 최근 작업 상태(진행 중 등)는 playwright-crawls 로 덧붙인다. 메뉴 위치는 승인 메뉴트리가 그 수집으로 만들어졌을 때만 표시한다
function crawlAvailability(crawl: CrawlView | null, menu: MenuView | null): CrawlAvailability {
  const latest = crawl?.job && (!crawl.job.purpose || crawl.job.purpose === 'CRAWL') ? crawl.job : null
  const running = !!latest && ['QUEUED', 'RUNNING'].includes(latest.status)
  const completed = menu?.crawls?.find(item => item.pageCount > 0)
    ?? (latest?.status === 'COMPLETED' ? { jobId: latest.jobId, createdAt: latest.updatedAt } : undefined)
  if (!completed) return { ok: false, text: running ? '수집 진행 중 — 끝난 뒤 위 ↻ 로 다시 불러오세요' : '없음 — 02 화면 수집을 완료해 주세요', menuLocation: false }
  const menuJob = menu?.job
  const menuLocation = !!menuJob && menuJob.status === 'APPROVED' && !menuJob.stale && menuJob.crawlJobId === completed.jobId
    && menuJob.generationMode !== 'MOCK' && menuJob.output?.completionStatus !== 'PARTIAL'
  const note = running ? ' · 새 수집 진행 중(끝나기 전까지는 이 결과 사용)' : latest && latest.jobId !== completed.jobId ? ' · 최근 수집은 완료되지 않아 이전 결과 사용' : ''
  return { ok: true, text: `완료 (${new Date(completed.createdAt).toLocaleString('ko-KR')})${note}`, jobId: completed.jobId, menuLocation }
}
function executionAvailability(view: ExecutionView): Availability {
  const run = view.run
  if (!run) return { ok: false, text: '05 시험 실행 후 사용할 수 있습니다' }
  if (!['COMPLETED', 'PARTIAL'].includes(run.status)) return { ok: false, text: '실행이 끝나지 않았습니다' }
  const graded = run.passCount + run.failCount + run.naCount
  if (graded === 0) return { ok: false, text: '판정된 항목이 없습니다' }
  return { ok: true, text: `사용 가능 (판정 ${graded}건)` }
}
// 새 작업은 단계만 보여 준다. 예전 페이지 단위 작업(totalPages > 0)만 페이지 수를 붙인다
function progressLabel(progress: NonNullable<Review['progress']>): string {
  if (progress.stage === 'COUNTING') return progress.totalPages ? '전체 페이지 수와 원본 확인 중' : '전체 페이지 수 확인 중'
  const label = stages[progress.stage] || '처리 중'
  if (progress.totalPages > 0 && !progress.stage.startsWith('CLAUDE_')) return `${label} · 현재 ${progress.currentPage} / ${progress.totalPages}페이지`
  return label
}
function warningText(warning: string): string {
  const page = /^PAGE_TEXT_UNAVAILABLE:p(\d+)$/.exec(warning)
  if (page) return `${page[1]}페이지 글자를 읽지 못해 Claude 검토에서 빠졌습니다.`
  if (warning === 'CLAUDE_NO_PAGE_TEXT') return 'Claude 검토에 쓸 글자가 없어 설명서 검토를 하지 못했습니다.'
  return warning
}
// 시작을 막는 서버 오류 코드: 이 경우 근거 자료 상태를 서버 기준으로 다시 읽는다
const readinessErrors = new Set(['DEFECT_REVIEW_CRAWL_REQUIRED', 'DEFECT_REVIEW_MENU_NOT_APPROVED', 'EXECUTION_NOT_AVAILABLE'])

export function ManualReviewPanel({ targets, references, onDocuments, onCrawl, submissionId, memberId, active = true }: { targets: ReviewDocument[]; references: ReferenceStatus[]; onDocuments: () => void; onCrawl: () => void; submissionId: string; memberId: string; active?: boolean }) {
  const [view, setView] = useState<View>({ job: null, history: [] })
  const [error, setError] = useState(''), [loadFailed, setLoadFailed] = useState(false), [loading, setLoading] = useState(false), [starting, setStarting] = useState(false)
  const [selected, setSelected] = useState(''), [filter, setFilter] = useState<CriterionGroup | 'ALL'>('ALL'), [decisionFilter, setDecisionFilter] = useState<DecisionFilter>('ALL')
  const [novelOnly, setNovelOnly] = useState(false)
  const [checks, setChecks] = useState<CheckKey[]>(defaultChecks)
  const [readiness, setReadiness] = useState<Readiness | null>(null)
  const action = useRef<AbortController | null>(null)
  const mutation = useRef(0)
  const [receivedAt, setReceivedAt] = useState(Date.now())
  const [pendingAction, setPendingAction] = useState('')
  const readyTargets = targets.filter(item => item.status === 'PARSED')
  const hasReadyTarget = readyTargets.length > 0
  const targetKey = targets.map(item => `${item.role}:${item.fileId}`).join('|')
  const readyReferences = references.filter(item => item.status === 'PARSED')
  const base = `/api/submissions/${submissionId}/manual-reviews`
  const load = useCallback(async (signal: AbortSignal) => {
    const generation = mutation.current
    setLoading(true)
    try {
      const response = await apiFetch(base + (selected ? `?job=${encodeURIComponent(selected)}` : ''), { signal, headers: { 'X-Member-Id': memberId } })
      const value = await response.json() as View
      if (!signal.aborted && generation === mutation.current) { setView({job:value.job ?? null,history:value.history ?? [],activeElsewhere:value.activeElsewhere ?? null}); setReceivedAt(Date.now()); setError(''); setLoadFailed(false) }
    } catch (e) { if (!signal.aborted) { setError(e instanceof Error ? e.message : '검토 이력을 불러오지 못했습니다.'); setLoadFailed(true) } }
    finally { if (!signal.aborted) setLoading(false) }
  }, [base, memberId, selected])
  // 근거 자료 준비 상태: 승인 메뉴트리(화면 수집)와 05 시험 실행 결과. 조회 실패는 '확인하지 못함'으로 둔다
  const loadReadiness = useCallback(async (signal: AbortSignal) => {
    const root = `/api/submissions/${submissionId}`
    const headers = { 'X-Member-Id': memberId }
    const [crawl, menu, execution] = await Promise.allSettled([
      apiFetch(`${root}/playwright-crawls`, { signal, headers }).then(r => r.json() as Promise<CrawlView>),
      apiFetch(`${root}/functional-menu`, { signal, headers }).then(r => r.json() as Promise<MenuView>),
      apiFetch(`${root}/executions`, { signal, headers }).then(r => r.json() as Promise<ExecutionView>),
    ])
    if (signal.aborted) return
    // 메뉴 조회가 실패해도 수집 가용성은 그대로 보여 준다(메뉴 위치만 빠진다)
    setReadiness({
      crawl: crawl.status === 'fulfilled' || menu.status === 'fulfilled' ? crawlAvailability(crawl.status === 'fulfilled' ? crawl.value : null, menu.status === 'fulfilled' ? menu.value : null) : unknownCrawl,
      execution: execution.status === 'fulfilled' ? executionAvailability(execution.value) : unknownAvailability,
    })
  }, [submissionId, memberId])
  useEffect(() => {
    if (!active || !hasReadyTarget || !submissionId) return
    const controller = new AbortController()
    void load(controller.signal)
    // 이 문서 세트의 검토가 진행 중이면 3초마다, 다른 곳의 검토가 서비스를 쓰고 있으면 10초마다 다시 읽어 풀리는 즉시 시작할 수 있게 한다
    const every = ['RUNNING', 'PAUSING'].includes(view.job?.status || '') ? 3000 : view.activeElsewhere ? 10000 : 0
    const timer = every ? setInterval(() => void load(controller.signal), every) : undefined
    return () => { controller.abort(); if (timer) clearInterval(timer) }
  }, [active, hasReadyTarget, targetKey, submissionId, load, view.job?.status, view.activeElsewhere])
  useEffect(() => {
    if (!active || !hasReadyTarget || !submissionId) return
    const controller = new AbortController()
    void loadReadiness(controller.signal)
    return () => controller.abort()
  }, [active, hasReadyTarget, targetKey, submissionId, loadReadiness])
  useEffect(() => () => action.current?.abort(), [])
  const busy = ['RUNNING', 'PAUSING'].includes(view.job?.status || '')
  // 화면 수집·실행 결과는 사용 가능할 때만 고른다
  const effectiveChecks = checks.filter(check => check === 'DOC_MENU' ? readiness?.crawl.ok === true : check === 'DOC_EXECUTION' ? readiness?.execution.ok === true : true)
  const toggleCheck = (check: CheckKey) => setChecks(current => current.includes(check) ? current.filter(item => item !== check) : [...current, check])
  const start = async (kind = 'start') => {
    mutation.current++
    const controller = new AbortController(); action.current = controller
    setStarting(true); setPendingAction(kind); setError('')
    try {
      const target = kind === 'start' ? base : `${base}/${view.job!.jobId}/${kind}`
      // 시작 본문은 검사 항목만 보낸다. 메뉴·실행 id는 서버가 최신 것을 고른다
      const init: RequestInit = kind === 'start'
        ? { method: 'POST', signal: controller.signal, headers: { 'X-Member-Id': memberId, 'Content-Type': 'application/json' }, body: JSON.stringify({ checks: effectiveChecks }) }
        : { method: 'POST', signal: controller.signal, headers: { 'X-Member-Id': memberId } }
      const response = await apiFetch(target, init)
      const value = await response.json() as View
      if (!controller.signal.aborted) { mutation.current++; setView(value); setReceivedAt(Date.now()); setSelected(kind === 'start' ? '' : value.job!.jobId); if (kind === 'start') { setFilter('ALL'); setDecisionFilter('ALL'); setNovelOnly(false); void loadReadiness(controller.signal) } }
    } catch (e) {
      if (!controller.signal.aborted) {
        setError(e instanceof Error ? e.message : '검토를 시작하지 못했습니다.')
        // 다른 작업에 막혔으면 화면 상태(막고 있는 작업·이력)를 서버 기준으로 다시 맞춘다
        if (e instanceof ApiError && e.code === 'MANUAL_REVIEW_BUSY') void load(controller.signal)
        if (e instanceof ApiError && readinessErrors.has(e.code)) void loadReadiness(controller.signal)
      }
    }
    finally { if (!controller.signal.aborted) { setStarting(false); setPendingAction('') } }
  }
  const decide = async (candidate: string, body?: DecisionBody): Promise<boolean> => {
    if (!view.job) return false
    mutation.current++
    setError('')
    try {
      const target = `${base}/${view.job.jobId}/candidates/${encodeURIComponent(candidate)}/decision`
      const response = await apiFetch(target, body
        ? { method: 'PUT', headers: { 'X-Member-Id': memberId, 'Content-Type': 'application/json' }, body: JSON.stringify(body) }
        : { method: 'DELETE', headers: { 'X-Member-Id': memberId } })
      const value = await response.json() as View
      mutation.current++; setView(current => ({ job: value.job ?? current.job, history: current.history }))
      return true
    } catch (e) { setError(e instanceof Error ? e.message : '후보 판정을 저장하지 못했습니다.'); return false }
  }
  if (!hasReadyTarget) return <div className="workspace-empty">
    <h2>사용자 매뉴얼 또는 제품설명서를 등록해 주세요</h2>
    <p>01 자료 등록에서 사용자 매뉴얼 또는 제품설명서의 업로드와 문서 처리를 완료하면 검토할 수 있습니다. 파일 형식은 가리지 않습니다.</p>
    {targets.length > 0 && <p role="status">등록된 문서가 아직 처리되지 않았습니다: {targets.map(item => `${roleLabels[item.role]} ${statusLabel(item.status)}`).join(', ')}</p>}
    <button type="button" className="primary-button" onClick={onDocuments}>자료 등록으로 이동</button>
  </div>
  const job = view.job
  const output = job?.output
  const claude = output?.claude
  const candidates = output?.candidates ?? []
  const visible = candidates.filter(item => (filter === 'ALL' || criterionGroup(item) === filter)
    && (decisionFilter === 'ALL' || (job?.decisions?.[item.id]?.decision ?? 'PENDING') === decisionFilter)
    && (!novelOnly || !item.previousDecision))
  const usage = claude?.usage ?? {}
  const targetSummary = readyTargets.map(item => roleLabels[item.role]).join(' · ')
  return <section className="manual-review-panel" aria-label="매뉴얼 검토 설정">
    <div className="manual-review-target">
      <div>
        <h2>검토 대상</h2>
        <ul className="manual-review-target-list">
          {(['MANUAL', 'PRODUCT_DESCRIPTION'] as const).map(role => {
            const document = targets.find(item => item.role === role)
            return <li key={role}>
              <strong>{roleLabels[role]}</strong>
              {document
                ? <><span>{document.originalFilename}</span> <small>{document.format.toUpperCase()} · {statusLabel(document.status)}</small></>
                : <small>등록 안 됨</small>}
            </li>
          })}
        </ul>
      </div>
      <span className="workspace-badge">모든 결과는 확인 필요 후보</span>
    </div>
    <p className="manual-review-reference-line"><strong>참고 자료</strong>: {readyReferences.length > 0 ? readyReferences.map(item => roleLabels[item.role] ?? item.role).join(', ') : '처리된 참고 자료 없음'} <small>({referenceRoleCount}종 중 {readyReferences.length}종 처리됨)</small></p>
    <div className="manual-review-readiness" aria-label="근거 자료 준비 상태">
      <h3>근거 자료 준비 상태</h3>
      <ul>
        <li><strong>01 자료 등록</strong>: 검토 대상 {targetSummary} 처리됨 · 참고 자료 {readyReferences.length} / {referenceRoleCount}종 처리됨</li>
        <li><strong>02 화면 수집</strong>: {readiness ? readiness.crawl.text : checking.text}{readiness && !readiness.crawl.ok && <> <button type="button" className="quiet-button" onClick={onCrawl}>02 화면 수집으로 이동</button></>}</li>
        {readiness?.crawl.ok && readiness.crawl.menuLocation && <li className="manual-review-note">03 승인 메뉴트리의 메뉴 위치 포함</li>}
        <li><strong>05 시험 실행</strong>: {readiness ? readiness.execution.text : checking.text}</li>
      </ul>
    </div>
    <fieldset className="manual-review-checks">
      <legend>검사 항목</legend>
      {checkOptions.map(option => {
        const availability = option.requires ? readiness?.[option.requires] ?? checking : undefined
        const disabled = option.requires ? availability?.ok !== true : false
        return <label key={option.value} className="manual-review-check">
          <input type="checkbox" checked={checks.includes(option.value)} disabled={disabled} onChange={() => toggleCheck(option.value)} />
          <span><strong>{option.name}</strong> <small>{option.description}</small>{availability && <small className="manual-review-note"> · {option.requirement}: {availability.text}</small>}</span>
        </label>
      })}
    </fieldset>
    <div className="manual-review-pending">
      <h3>자동 검토</h3>
      <p>원문은 수정하지 않습니다. 검토 대상 문서는 등록할 때 추출한 글자로 검토하며, 파일 형식(PDF·Word·Excel·HWP 등)은 가리지 않습니다. 참고 자료는 시험 작업을 이해하는 데만 쓰며, 결함 후보는 사용자 매뉴얼·제품설명서 쪽에만 냅니다.</p>
      <p>Claude 검사는 배치로 처리해 비용을 줄입니다. 결과까지 수 분~수 시간 걸릴 수 있으며, 화면을 닫아도 서버에서 계속 진행됩니다. 문서가 길면 처리에 시간이 걸립니다.</p>
      <div className="manual-review-toolbar">
        <button type="button" className="primary-button" disabled={loading || starting || !!view.activeElsewhere || busy || effectiveChecks.length === 0} onClick={() => void start()}>{pendingAction === 'start' ? '검토 요청 중…' : '검토 시작'}</button>
        {busy && <button type="button" className="quiet-button" disabled={starting} onClick={() => void start('pause')}>{pendingAction === 'pause' ? '중단 요청 중…' : view.job?.status === 'PAUSING' ? '중단 확인 재시도' : '검토 중단'}</button>}
        {job?.resumable && !job.stale && !busy && <button type="button" className="primary-button" disabled={starting || loading || !!view.activeElsewhere} onClick={() => void start('resume')}>{pendingAction === 'resume' ? '이어 작업 요청 중…' : '이어서 검토'}</button>}
      </div>
      {view.activeElsewhere && <p role="status" className="manual-review-blocked">검토 서비스는 한 번에 한 문서만 처리합니다. {describeActiveJob(view.activeElsewhere)}</p>}
      {error && <p role="alert" className="error-copy">{error}{loadFailed && <button type="button" className="text-button retry-button" disabled={loading} onClick={() => { const controller=new AbortController(); action.current?.abort(); action.current=controller; void load(controller.signal); void loadReadiness(controller.signal) }}>다시 시도</button>}</p>}
      {view.history.length > 0 && <label className="manual-review-history">검토 이력<select aria-label="검토 이력" value={selected} onChange={e => setSelected(e.target.value)}><option value="">최신 검토</option>{view.history.map(item => <option key={item.jobId} value={item.jobId}>{new Date(item.createdAt).toLocaleString('ko-KR')} · {labels[item.status] || item.status}</option>)}</select></label>}
    </div>
    {!job && !loading && <p>아직 검토 이력이 없습니다. 검토 시작 버튼을 눌러 분석하세요.</p>}
    {job && <section className="manual-review-results" aria-label="매뉴얼 검토 결과">
      <h3>{labels[job.status] || job.status}</h3>
      <p>검토 기준일 {job.asOf} · {job.filename}</p>
      {job.progress && <section aria-label="매뉴얼 검토 진행 현황"><RunProgress
        key={`${job.jobId}:${job.attempt}:${busy}`}
        title={labels[job.status] || job.status} active={busy}
        taskKey={`${job.jobId}:${job.attempt}`} receivedAt={receivedAt} elapsedMs={job.progress.elapsedMs}
        tone={job.status === 'COMPLETED' ? 'success' : busy ? 'active' : 'neutral'}
        completed={job.progress.completedPages} total={job.progress.totalPages || undefined}
        current={progressLabel(job.progress)}
        progressText={job.progress.totalPages ? `완료 ${job.progress.completedPages} / ${job.progress.totalPages}페이지` : undefined}
        progressAriaLabel="매뉴얼 페이지 검토 진행률"
        metrics={job.progress.totalPages ? [{label:'완료 페이지',value:job.progress.completedPages},{label:'남은 페이지',value:Math.max(0,job.progress.totalPages-job.progress.completedPages)}] : []}
        note="완료한 결과와 후보는 저장됩니다. 중단한 부분은 이어서 검토할 때 다시 처리하며, 중단해 둔 시간은 실행 시간에 포함하지 않습니다."
      /></section>}
      {job.stale && <p role="status">등록 문서가 바뀌었습니다. 이 결과는 이전 문서 기준이므로 현재 문서로 다시 검토해 주세요.</p>}
      {job.status === 'RUNNING' && <p role="status"><span className="spinner" /> 검토 대상 준비, 지원 종료 표기 검토, Claude 검토를 진행 중입니다. 다른 탭으로 이동해도 서버에서 계속 처리합니다.</p>}
      {['FAILED', 'INTERRUPTED'].includes(job.status) && <p role="status">{failures[job.errorCode || ''] || '문서 처리 또는 검토 서비스 연결에 실패했습니다. 검사 완료로 취급하지 않습니다.'}</p>}
      {job.status === 'PAUSING' && <p role="status">{failures[job.errorCode || ''] || '현재 처리의 중단을 확인하고 있습니다. 확인되면 이어서 검토할 수 있습니다.'}</p>}
      {output && <>
        <p>{output.pageCount}페이지 · 후보 {candidates.length}건</p>
        {output.options?.checks && <p>검사 항목: {output.options.checks.map(check => checkNames[check] ?? check).join(', ')}</p>}
        {claude && <p>Claude 사용: {claude.model ?? '모델 미확인'} · 입력 {usage.input ?? 0} / 캐시 읽기 {usage.cacheRead ?? 0} / 출력 {usage.output ?? 0} 토큰 · 근거 미확인으로 뺀 후보 {claude.unverified?.length ?? 0}건</p>}
        {claude?.fingerprint?.includes('mode:mock') && <p role="status" className="manual-review-mock">MOCK 결과 — 실제 분석 아님</p>}
        {claude?.failures && claude.failures.length > 0 && <div className="manual-review-warning">
          {claude.failures.map((item, index) => <p key={index}>{item.customId} 묶음: {claudeFailureLabels[item.code] ?? item.code}</p>)}
        </div>}
        {!claude && output.reviewedChunks !== undefined && <p>오탈자 검사 완료 {output.reviewedChunks}구간 · 미완료 {output.failedChunks ?? 0}구간</p>}
        {output.catalogProducts && output.catalogProducts.length > 0 && <p>지원 종료 기준: {output.catalogProducts.join(', ')} · {output.catalogVersion}</p>}
        {output.warnings.map((warning, index) => <p key={index} className="manual-review-warning">{warningText(warning)}</p>)}
        {output.checklist && output.checklist.length > 0 && <details className="manual-review-checklist" open>
          <summary>문서 체크리스트 · 미제공 {output.checklist.filter(row => row.verdict === 'NOT_PROVIDED').length} / 제공 {output.checklist.filter(row => row.verdict === 'PROVIDED').length} / 해당 없음 {output.checklist.filter(row => row.verdict === 'NOT_APPLICABLE').length} / 보류 {output.checklist.filter(row => ['UNSURE', 'TARGET_MISSING'].includes(row.verdict)).length}</summary>
          <p>미제공 항목은 아래 후보 목록(기준 묶음: 문서 체크리스트)에서 확인·기각합니다.</p>
          <table className="manual-review-checklist-table">
            <thead><tr><th>문서</th><th>확인 항목</th><th>판정</th><th>근거·사유</th></tr></thead>
            <tbody>{output.checklist.map(row => <tr key={`${row.role}-${row.id}`} className={`checklist-${row.verdict.toLowerCase()}`}>
              <td>{roleLabels[row.role] ?? row.role}</td>
              <td>{row.item}{row.verdict === 'NOT_PROVIDED' && <><br /><small>{row.defectSummary}{row.severity ? ` · ${row.severity}` : ''}</small></>}</td>
              <td>{verdictLabels[row.verdict] ?? row.verdict}</td>
              <td>{row.evidence.map((item, index) => <q key={index}>{item.blockId ? `${item.blockId} ` : ''}{item.quote}</q>)}
                {row.reason && <span> {row.reason}</span>}{row.note && <small> ({checklistNotes[row.note] ?? row.note})</small>}
                {row.verdict === 'NOT_PROVIDED' && row.coverage && <small> 확인 범위: {row.coverage}</small>}</td>
            </tr>)}</tbody>
          </table>
        </details>}
        <div className="manual-review-filters">
          <label className="manual-review-filter">기준 묶음<select aria-label="기준 묶음" value={filter} onChange={e => setFilter(e.target.value as CriterionGroup | 'ALL')}><option value="ALL">전체</option>{Object.entries(criterionGroupLabels).map(([value, label]) => <option key={value} value={value}>{label}</option>)}</select></label>
          <label className="manual-review-filter">판정 상태<select aria-label="판정 상태" value={decisionFilter} onChange={e => setDecisionFilter(e.target.value as DecisionFilter)}><option value="ALL">전체</option><option value="PENDING">미판정</option><option value="CONFIRMED">확인</option><option value="DISMISSED">기각</option></select></label>
          <label className="manual-review-filter">이전 검토<select aria-label="이전 검토" value={novelOnly ? 'NEW' : 'ALL'} onChange={e => setNovelOnly(e.target.value === 'NEW')}><option value="ALL">전체</option><option value="NEW">새 후보만</option></select></label>
        </div>
        {candidates.length === 0 && <p>완료된 검사 범위에서 후보를 찾지 못했습니다. 문서 전체에 결함이 없다는 뜻은 아닙니다.</p>}
        {candidates.length > 0 && visible.length === 0 && <p>선택한 조건에 맞는 후보가 없습니다.</p>}
        <div className="manual-review-candidates">{visible.map(item => <CandidateCard
          key={item.id}
          candidate={item}
          decision={job.decisions?.[item.id]}
          onSave={body => decide(item.id, body)}
          onClear={() => decide(item.id)}
        />)}</div>
        {claude?.unverified && claude.unverified.length > 0 && <details className="manual-review-unverified">
          <summary>근거 미확인 {claude.unverified.length}건 보기</summary>
          <p>근거를 확인하지 못해 후보로 올리지 않은 항목입니다. 판정 대상이 아닙니다.</p>
          <ul>{claude.unverified.map((item, index) => <li key={index}>{(item.criterionId && criterionNames[item.criterionId]) || item.criterionId || '기준 미상'} · {item.title || '제목 없음'} — {unverifiedReasonLabels[item.reason] ?? item.reason}</li>)}</ul>
        </details>}
      </>}
    </section>}
  </section>
}
