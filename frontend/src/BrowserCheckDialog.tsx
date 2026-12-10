import { apiFetch as fetch } from './apiFetch'
import { browserCheckMessage } from './browserCheckMessages'
import { useEffect, useRef, useState } from 'react'
import type { BrowserCheck, CheckType } from './RemoteCrawlPanel'

type Step = { label: string; note: string; url: string; title: string; at: number; shot?: string }
type Trace = { steps: Step[]; responses: { url: string; status: number }[]; blocked: { url: string; method: string; reason: string }[]; checks: { rule: string; ok: boolean; detail: string }[] }
type Props = {
  open: boolean; onClose: () => void; submissionId: string; memberId: string; needLogin: boolean; capturing: boolean
  checks: Partial<Record<CheckType, BrowserCheck>>; errors: Partial<Record<CheckType, string>>; onAllowHost: (host: string) => void
}
const stageName: Record<CheckType, string> = { CONNECTION: '접속', LOGIN: '로그인' }
const blockedReason: Record<string, string> = { OTHER_SITE_PAGE: '허용 사이트 밖 화면', OTHER_SITE_REQUEST: '허용 사이트 밖 요청', WRITE_REQUEST: '데이터 변경 요청(안전 차단)' }
const running = (check?: BrowserCheck) => check?.status === 'QUEUED' || check?.status === 'RUNNING'

/** 테스트 한 단계의 과정 기록. 진행 중에는 1.5초마다 새 화면을 받아 온다 */
function useTrace(submissionId: string, memberId: string, check?: BrowserCheck) {
  const [trace, setTrace] = useState<Trace | null>(null)
  const jobId = check?.jobId, active = running(check), status = check?.status
  useEffect(() => {
    setTrace(null)
  }, [jobId])
  useEffect(() => {
    if (!jobId) return
    const controller = new AbortController()
    const load = () => fetch(`/api/submissions/${submissionId}/playwright-crawls/${jobId}/trace`, { headers: { 'X-Member-Id': memberId }, signal: controller.signal })
      .then(response => response.ok ? response.json() : null).then(body => { if (body?.trace && !controller.signal.aborted) setTrace(body.trace) }).catch(() => {})
    void load()
    const timer = active ? window.setInterval(load, 1500) : undefined
    return () => { controller.abort(); if (timer) window.clearInterval(timer) }
  }, [submissionId, memberId, jobId, active, status])
  return trace
}

function Stage({ type, check, error, trace, capturing, onAllowHost }: { type: CheckType; check?: BrowserCheck; error?: string; trace: Trace | null; capturing: boolean; onAllowHost: (host: string) => void }) {
  const [zoom, setZoom] = useState<Step | null>(null)
  const state = error ? 'FAILED' : check?.status
  const badge = !check && !error ? '대기' : state === 'COMPLETED' ? '성공' : state === 'FAILED' ? '실패' : state === 'CANCELED' ? '중단' : '진행 중'
  const host = check?.result?.blockedHost
  return <section className={`check-stage check-${(state || 'waiting').toLowerCase()}`} aria-label={`${stageName[type]} 테스트`}>
    <header><strong>{stageName[type]}</strong><span className="check-badge">{badge}</span>
      {check && <small>{check.agentName}{check.result?.elapsedMs ? ` · ${(check.result.elapsedMs / 1000).toFixed(1)}초` : ''}</small>}</header>
    {error && <p className="error-copy" role="alert">{error}</p>}
    {running(check) && <p role="status" className="check-live">{type === 'LOGIN' && capturing
      ? '실행 PC에 열린 브라우저 창에서 로그인한 뒤, 오른쪽 아래 "로그인 완료" 버튼을 눌러 주세요(최대 10분).'
      : check?.status === 'QUEUED' ? '실행 대기 중…' : '브라우저가 제품에 접속하는 중… 화면이 단계마다 아래에 나타납니다.'}</p>}
    {check?.status === 'FAILED' && <p className="error-copy" role="alert">{browserCheckMessage(check.errorCode, host)}
      {host && ['LOGIN_REQUEST_BLOCKED', 'CONNECTION_SCOPE_BLOCKED'].includes(check.errorCode || '') &&
        <button type="button" className="quiet-button" onClick={() => onAllowHost(host)}>{host} 허용 사이트에 추가</button>}</p>}
    {check?.status === 'COMPLETED' && check.result?.sessionCaptured && <p role="status">로그인 정보를 받았습니다. 설정을 저장하면 이 로그인 상태로 수집·시험합니다.</p>}
    {trace && trace.steps.length > 0 && <ol className="check-steps">{trace.steps.map((step, index) => <li key={index}>
      {step.shot ? <button type="button" className="check-shot" onClick={() => setZoom(step)} aria-label={`${step.label} 화면 크게 보기`}>
        <img src={`data:image/jpeg;base64,${step.shot}`} alt={`${step.label} 화면`} /></button> : <div className="check-shot check-noshot">화면 없음</div>}
      <strong>{index + 1}. {step.label}</strong>
      <small title={step.url}>{step.title ? `${step.title} · ` : ''}{step.url}</small>
      {step.note && <small>{step.note}</small>}
    </li>)}</ol>}
    {trace && (trace.checks.length > 0 || trace.responses.length > 0) && <details className="check-evidence" open={state !== 'COMPLETED'}>
      <summary>판정 근거</summary>
      {trace.checks.length > 0 && <ul className="check-rules">{trace.checks.map((rule, index) =>
        <li key={index} className={rule.ok ? 'rule-ok' : 'rule-fail'}><span aria-hidden="true">{rule.ok ? '✓' : '✗'}</span> <b>{rule.rule}</b> {rule.detail}</li>)}</ul>}
      {trace.responses.length > 0 && <><h4>화면 문서 응답 (순서대로)</h4><ol className="check-responses">{trace.responses.map((item, index) =>
        <li key={index}><code>HTTP {item.status}</code> {item.url}</li>)}</ol></>}
      {trace.blocked.length > 0 && <><h4>막은 요청</h4><ul className="check-responses">{trace.blocked.map((item, index) =>
        <li key={index}><code>{item.method}</code> {item.url} · {blockedReason[item.reason] || item.reason}</li>)}</ul></>}
      <p className="check-rule-note">성공 기준 — 접속: 마지막 화면 문서가 HTTP 2xx·3xx로 응답하고 허용 사이트 안에 머물면 성공입니다(4xx·5xx도 서버가 응답했으면 접속은 된 것으로 보고 경고만 표시). 로그인: 로그인 요청이 거절되지 않고, 로그인 화면(비밀번호 칸)을 벗어나며, 지정한 경우 로그인 후 시작 주소에 도착해야 성공입니다.</p>
    </details>}
    {check && !running(check) && !trace && check.status !== 'CANCELED' && <small>이 실행기는 과정 기록을 보내지 않았습니다. 원격 실행기라면 새 패키지로 업데이트하면 화면과 판정 근거가 함께 나옵니다.</small>}
    {zoom?.shot && <div className="check-zoom" role="dialog" aria-label={`${zoom.label} 화면`} onClick={() => setZoom(null)}>
      <img src={`data:image/jpeg;base64,${zoom.shot}`} alt={`${zoom.label} 화면 확대`} /><span>{zoom.url} · 닫으려면 누르세요</span></div>}
  </section>
}

export function BrowserCheckDialog({ open, onClose, submissionId, memberId, needLogin, capturing, checks, errors, onAllowHost }: Props) {
  const dialog = useRef<HTMLDialogElement>(null)
  const connectionTrace = useTrace(submissionId, memberId, checks.CONNECTION)
  const loginTrace = useTrace(submissionId, memberId, checks.LOGIN)
  useEffect(() => {
    const element = dialog.current
    if (!element) return
    if (open && !element.open) element.showModal()
    if (!open && element.open) element.close()
  }, [open])
  return <dialog ref={dialog} className="browser-check-dialog" aria-label="접속 테스트" onClose={onClose}>
    <header><h3>접속 테스트</h3><button type="button" className="quiet-button" onClick={onClose}>닫기</button></header>
    <Stage type="CONNECTION" check={checks.CONNECTION} error={errors.CONNECTION} trace={connectionTrace} capturing={false} onAllowHost={onAllowHost} />
    {needLogin && <Stage type="LOGIN" check={checks.LOGIN} error={errors.LOGIN} trace={loginTrace} capturing={capturing} onAllowHost={onAllowHost} />}
  </dialog>
}
