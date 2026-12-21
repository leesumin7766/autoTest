import { useCallback, useEffect, useMemo, useState } from 'react'
import { ApiError, apiFetch } from './apiFetch'

/**
 * 08 회귀 시험(docs/manual-defect/REGRESSION.md).
 * 결함리포트(업체 응답 포함)를 올려 결함 대장을 만들고, 업체가 준 패치 문서(매뉴얼·제품설명서)를 올리면
 * 이전 판과 결함 대장으로 수정 여부를 대조한다. 결과는 제안이며 확정은 시험원이 다음 차수 리포트에서 한다.
 */
type Defect = {
  defectId: string; target: string; location: string; title: string; description: string; expected: string
  documentQuote: string; severity: string; vendorStatus: string; vendorResponse: string
  latestRound?: number; history?: { round: number; vendorStatus: string; vendorResponse: string }[]
}
type Report = { reportId: string; round: number; filename: string; status: string; errorCode?: string | null; createdAt: string; proposal: { defects?: Defect[]; droppedCount?: number; model?: string } }
type Artifact = { artifactId: string; role: string; version: number; filename: string; createdAt: string; chars: number; sourceFileId?: string | null; sourceFilename?: string | null }
/** 01 자료의 매뉴얼·제품설명서 파일. 패치 판은 이 파일마다 2판·3판…으로 센다 */
type SourceFile = { fileId: string; role: string; filename: string }
type CheckRow = { defectId: string; target: string; verdict: string; source: string; reason: string; evidenceBlockId: string; evidenceQuote: string; programCheckNeeded?: boolean }
type Candidate = { blockId: string; quote: string; problem: string; suggestion: string }
type Check = {
  checkId: string; artifactId: string; role: string; version: number; filename: string; previousLabel: string; status: string; errorCode?: string | null; createdAt: string
  result: { checks?: CheckRow[]; newCandidates?: Candidate[]; diff?: { summary?: Record<string, number> }; model?: string | null }
}
type View = { configured: boolean; reports: Report[]; defects: Defect[]; artifacts: Artifact[]; checks: Check[]; sourceFiles?: SourceFile[] }

const TARGETS: Record<string, string> = { PROGRAM: '프로그램', MANUAL: '매뉴얼', PRODUCT_DESCRIPTION: '제품설명서', MISMATCH: '불일치', UNKNOWN: '미정' }
const VENDOR: Record<string, string> = { FIXED: '수정 완료', WILL_FIX: '다음 패치에 수정', WONT_FIX: '수정 안 함', DISPUTED: '이견', NO_RESPONSE: '응답 없음' }
const VERDICTS: Record<string, string> = { FIXED: '수정됨', NOT_FIXED: '미수정', PARTIAL: '부분 수정', UNSURE: '확인 불가', PENDING_PATCH: '패치 대기' }
const ROLES: Record<string, string> = { MANUAL: '매뉴얼', PRODUCT_DESCRIPTION: '제품설명서' }
const STATUS: Record<string, string> = { RUNNING: '처리 중', PARSED: '확인 대기', CONFIRMED: '저장됨', FAILED: '실패', COMPLETED: '완료' }
const ERRORS: Record<string, string> = {
  REGRESSION_NOT_CONFIGURED: '매뉴얼 검토 서비스(Claude)가 설정되지 않았습니다.',
  REGRESSION_EXTRACT_FAILED: '파일에서 글자를 읽지 못했습니다. 글자층이 있는 파일인지 확인해 주세요.',
  REGRESSION_TEXT_TOO_LARGE: '문서 글자가 너무 많습니다.',
  REGRESSION_BASE_REQUIRED: '비교할 이전 판이 없습니다. 01 자료 등록에 최초 문서를 먼저 올려 주세요.',
  REGRESSION_SOURCE_REQUIRED: '같은 종류 파일이 여러 개입니다. 어느 01 파일의 새 판인지 골라 주세요.',
  REGRESSION_SOURCE_INVALID: '고른 파일이 01 자료의 해당 종류 파일이 아닙니다.',
  REGRESSION_DEFECTS_REQUIRED: '결함리포트를 먼저 올리고 결함을 저장해 주세요.',
  REGRESSION_CHECK_RUNNING: '진행 중인 대조가 끝난 뒤 다시 시도해 주세요.',
  REGRESSION_DEFECT_ID_INVALID: '결함 번호가 비었거나 겹칩니다.',
  REGRESSION_REPORT_NOT_READY: '결함 분해가 끝난 리포트만 저장할 수 있습니다.',
  MANUAL_REVIEW_UNREACHABLE: '매뉴얼 검토 서비스에 연결하지 못했습니다(서비스가 꺼져 있을 수 있음).',
  CLAUDE_RATE_LIMIT: 'Claude 요청 한도에 걸렸습니다. 잠시 후 다시 대조해 주세요.',
  INPUT_TOO_LARGE: '문서가 Claude 입력 한도를 넘었습니다.',
  SERVER_RESTARTED: '처리 중 서버가 다시 시작되었습니다.',
}
const message = (error: unknown) => error instanceof ApiError ? ERRORS[error.code] ?? error.message : '요청을 처리하지 못했습니다.'
const errorText = (code?: string | null) => code ? ERRORS[code] ?? code : ''

/** 다음 차수 리포트 초안(CSV, 엑셀용 BOM). 결함마다 업체 응답과 최근 대조 제안·근거. 확정 칸은 시험원이 채운다. */
function nextRoundCsv(defects: Defect[], latest: Record<string, { row: CheckRow; check: Check }>): string {
  const cell = (value: unknown) => `"${String(value ?? '').replace(/"/g, '""')}"`
  const rows = [['결함 번호', '대상', '위치', '제목', '내용', '업체 응답 차수', '업체 응답', '업체 응답 내용', '대조 문서', '수정 여부 제안', '근거 문단', '근거 인용', '판단', '판단 주체', '확정(시험원)']]
  for (const d of defects) {
    const last = latest[d.defectId]
    rows.push([d.defectId, TARGETS[d.target] ?? d.target, d.location, d.title, d.description, d.latestRound ? `${d.latestRound}차` : '', VENDOR[d.vendorStatus] ?? d.vendorStatus, d.vendorResponse,
      last ? `${ROLES[last.check.role] ?? last.check.role} ${last.check.version}판` : '', last ? VERDICTS[last.row.verdict] ?? last.row.verdict : '대조 전',
      last?.row.evidenceBlockId ?? '', last?.row.evidenceQuote ?? '', last?.row.reason ?? '', last ? (last.row.source === 'CODE' ? '코드' : 'Claude') : '', ''])
  }
  return '﻿' + rows.map(r => r.map(cell).join(',')).join('\r\n')
}

function blank(): Defect {
  return { defectId: '', target: 'MANUAL', location: '', title: '', description: '', expected: '', documentQuote: '', severity: '', vendorStatus: 'NO_RESPONSE', vendorResponse: '' }
}

export function RegressionPanel({ submissionId, memberId, active }: { submissionId: string; memberId: string; active: boolean }) {
  const base = `/api/submissions/${submissionId}/regression`
  const headers = useMemo(() => ({ 'X-Member-Id': memberId }), [memberId])
  const [view, setView] = useState<View | null>(null)
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  const [round, setRound] = useState(1)
  const [role, setRole] = useState('MANUAL')
  const [sourceFileId, setSourceFileId] = useState('')
  const [editing, setEditing] = useState<{ reportId: string; defects: Defect[] } | null>(null)
  const [selectedCheck, setSelectedCheck] = useState('')

  const load = useCallback(async () => {
    try { setView(await (await apiFetch(base, { headers })).json() as View) }
    catch (failure) { setError(message(failure)) }
  }, [base, headers])
  useEffect(() => { if (active) void load() }, [active, load])
  const running = !!view && (view.reports.some(r => r.status === 'RUNNING') || view.checks.some(c => c.status === 'RUNNING'))
  useEffect(() => {
    if (!active || !running) return
    const timer = window.setInterval(() => void load(), 3000)
    return () => window.clearInterval(timer)
  }, [active, running, load])

  async function upload(path: string, file: File, field: [string, string], extra?: [string, string]) {
    const form = new FormData(); form.append('file', file); form.append(field[0], field[1])
    if (extra) form.append(extra[0], extra[1])
    setBusy(true); setError('')
    try { await apiFetch(`${base}/${path}`, { method: 'POST', headers, body: form }); await load() }
    catch (failure) { setError(message(failure)) }
    finally { setBusy(false) }
  }
  async function confirm() {
    if (!editing) return
    setBusy(true); setError('')
    try {
      const response = await apiFetch(`${base}/reports/${editing.reportId}/defects`, {
        method: 'PUT', headers: { ...headers, 'Content-Type': 'application/json' }, body: JSON.stringify({ defects: editing.defects }),
      })
      setView(await response.json() as View); setEditing(null)
    } catch (failure) { setError(message(failure)) }
    finally { setBusy(false) }
  }
  async function recheck(artifactId: string) {
    setBusy(true); setError('')
    try { await apiFetch(`${base}/artifacts/${artifactId}/checks`, { method: 'POST', headers }); await load() }
    catch (failure) { setError(message(failure)) }
    finally { setBusy(false) }
  }
  const edit = (index: number, key: keyof Defect, value: string) => setEditing(current => current && ({
    ...current, defects: current.defects.map((d, i) => i === index ? { ...d, [key]: value } : d),
  }))

  const latest = useMemo(() => {
    const out: Record<string, { row: CheckRow; check: Check }> = {}
    for (const check of [...(view?.checks ?? [])].reverse()) {
      if (check.status !== 'COMPLETED') continue
      for (const row of check.result.checks ?? []) if (row.verdict !== 'PENDING_PATCH' || !out[row.defectId]) out[row.defectId] = { row, check }
    }
    return out
  }, [view])
  const shown = view?.checks.find(c => c.checkId === selectedCheck) ?? view?.checks.find(c => c.status !== 'RUNNING')
  // 패치 판이 고친 01 파일: 종류별 파일이 여럿이면 고르게 하고, 하나면 서버가 정한다
  const sources = (view?.sourceFiles ?? []).filter(f => f.role === role)
  const source = sources.length > 1 ? (sources.some(f => f.fileId === sourceFileId) ? sourceFileId : sources[0].fileId) : ''
  const sourceOf = (artifactId: string) => {
    const artifact = view?.artifacts.find(a => a.artifactId === artifactId)
    return (view?.sourceFiles ?? []).filter(f => f.role === artifact?.role).length > 1 ? artifact?.sourceFilename ?? '' : ''
  }

  if (!view) return <section className="regression-panel"><p>{error || '불러오는 중…'}</p></section>
  return <section className="regression-panel" aria-label="08 회귀 시험">
    <header className="regression-head">
      <h2>08 회귀 시험</h2>
      <p>결함리포트(업체 응답 포함)를 올려 결함 대장을 만들고, 업체가 준 패치 문서를 올리면 결함 수정 여부와 패치로 생긴 새 결함 후보를 제안합니다. 결과는 제안이며 확정은 다음 차수 리포트에서 합니다.</p>
      {!view.configured && <p className="error-copy">매뉴얼 검토 서비스(Claude)가 설정되지 않아 업로드할 수 없습니다.</p>}
      {error && <p className="error-copy" role="alert">{error}</p>}
    </header>

    <section className="regression-block">
      <h3>1. 결함리포트</h3>
      <div className="regression-toolbar">
        <label>차수 <select value={round} onChange={e => setRound(Number(e.target.value))}>{Array.from({ length: 10 }, (_, i) => <option key={i + 1} value={i + 1}>{i + 1}차</option>)}</select></label>
        <label className="quiet-button">리포트 파일 올리기
          <input type="file" hidden disabled={busy || !view.configured} accept=".docx,.xlsx,.xls,.pdf,.hwp,.hwpx,.txt" onChange={e => { const f = e.target.files?.[0]; e.target.value = ''; if (f) void upload('reports', f, ['round', String(round)]) }} />
        </label>
        <span className="regression-hint">업체 응답이 들어간 리포트가 Claude로 전송됩니다.</span>
      </div>
      {view.reports.length > 0 && <table className="regression-table">
        <thead><tr><th>차수</th><th>파일</th><th>상태</th><th>결함 수</th><th /></tr></thead>
        <tbody>{view.reports.map(r => <tr key={r.reportId}>
          <td>{r.round}차</td><td>{r.filename}</td>
          <td>{STATUS[r.status] ?? r.status}{r.status === 'RUNNING' && <span className="spinner" aria-hidden />} {errorText(r.errorCode)}</td>
          <td>{r.proposal.defects?.length ?? '-'}{r.proposal.droppedCount ? ` (제외 ${r.proposal.droppedCount})` : ''}</td>
          <td>{(r.status === 'PARSED' || r.status === 'CONFIRMED') && <button className="quiet-button" onClick={() => setEditing({ reportId: r.reportId, defects: (r.proposal.defects ?? []).map(d => ({ ...blank(), ...d })) })}>
            {r.status === 'PARSED' ? '확인·저장' : '다시 확인'}</button>}</td>
        </tr>)}</tbody>
      </table>}
      {editing && <div className="regression-edit">
        <p>Claude가 나눈 결함입니다. 내용을 고치거나 행을 지운 뒤 저장하면 결함 대장에 들어갑니다. 같은 번호는 차수 이력으로 이어 붙습니다.</p>
        <table className="regression-table">
          <thead><tr><th>번호</th><th>대상</th><th>위치</th><th>제목·내용</th><th>지적한 문서 문장</th><th>업체 응답</th><th /></tr></thead>
          <tbody>{editing.defects.map((d, i) => <tr key={i}>
            <td><input aria-label="결함 번호" value={d.defectId} onChange={e => edit(i, 'defectId', e.target.value)} /></td>
            <td><select aria-label="대상" value={d.target} onChange={e => edit(i, 'target', e.target.value)}>{Object.entries(TARGETS).map(([k, v]) => <option key={k} value={k}>{v}</option>)}</select></td>
            <td><input aria-label="위치" value={d.location} onChange={e => edit(i, 'location', e.target.value)} /></td>
            <td><input aria-label="제목" value={d.title} onChange={e => edit(i, 'title', e.target.value)} /><textarea aria-label="내용" rows={2} value={d.description} onChange={e => edit(i, 'description', e.target.value)} /></td>
            <td><textarea aria-label="지적한 문서 문장" rows={2} value={d.documentQuote} onChange={e => edit(i, 'documentQuote', e.target.value)} /></td>
            <td><select aria-label="업체 응답 상태" value={d.vendorStatus} onChange={e => edit(i, 'vendorStatus', e.target.value)}>{Object.entries(VENDOR).map(([k, v]) => <option key={k} value={k}>{v}</option>)}</select>
              <textarea aria-label="업체 응답" rows={2} value={d.vendorResponse} onChange={e => edit(i, 'vendorResponse', e.target.value)} /></td>
            <td><button className="quiet-button" onClick={() => setEditing({ ...editing, defects: editing.defects.filter((_, j) => j !== i) })}>삭제</button></td>
          </tr>)}</tbody>
        </table>
        <div className="regression-toolbar">
          <button className="quiet-button" onClick={() => setEditing({ ...editing, defects: [...editing.defects, blank()] })}>행 추가</button>
          <button className="primary-button" disabled={busy} onClick={() => void confirm()}>결함 대장에 저장</button>
          <button className="quiet-button" onClick={() => setEditing(null)}>닫기</button>
        </div>
      </div>}
    </section>

    <section className="regression-block">
      <div className="regression-toolbar"><h3>2. 결함 대장 ({view.defects.length})</h3>
        <button className="quiet-button" disabled={view.defects.length === 0} onClick={() => {
          const url = URL.createObjectURL(new Blob([nextRoundCsv(view.defects, latest)], { type: 'text/csv;charset=utf-8' })), link = document.createElement('a')
          const next = Math.max(0, ...view.defects.map(d => d.latestRound ?? 0)) + 1
          link.href = url; link.download = `결함리포트-${next}차-초안.csv`; link.click(); setTimeout(() => URL.revokeObjectURL(url), 1000)
        }}>다음 차수 리포트 초안(CSV)</button></div>
      {view.defects.length === 0 ? <p className="regression-hint">저장된 결함이 없습니다.</p> : <table className="regression-table">
        <thead><tr><th>번호</th><th>대상</th><th>위치·제목</th><th>업체 응답</th><th>최근 대조</th></tr></thead>
        <tbody>{view.defects.map(d => {
          const last = latest[d.defectId]
          return <tr key={d.defectId}>
            <td>{d.defectId}</td><td>{TARGETS[d.target] ?? d.target}</td>
            <td>{d.location && <small>{d.location}</small>} {d.title || d.description}</td>
            <td>{VENDOR[d.vendorStatus] ?? d.vendorStatus} <small>({d.latestRound}차)</small>{d.vendorResponse && <div><small>{d.vendorResponse}</small></div>}</td>
            <td>{last ? <><span className={`regression-verdict verdict-${last.row.verdict.toLowerCase()}`}>{VERDICTS[last.row.verdict] ?? last.row.verdict}</span> <small>{ROLES[last.check.role]} {last.check.version}판</small></> : '-'}</td>
          </tr>
        })}</tbody>
      </table>}
    </section>

    <section className="regression-block">
      <h3>3. 패치 문서 대조</h3>
      <div className="regression-toolbar">
        <select aria-label="문서 종류" value={role} onChange={e => { setRole(e.target.value); setSourceFileId('') }}>{Object.entries(ROLES).map(([k, v]) => <option key={k} value={k}>{v}</option>)}</select>
        {sources.length > 1 && <select aria-label="고친 01 파일" value={source} onChange={e => setSourceFileId(e.target.value)}>
          {sources.map(f => <option key={f.fileId} value={f.fileId}>{f.filename}의 새 판</option>)}
        </select>}
        <label className="quiet-button">패치 후 문서 올리기
          <input type="file" hidden disabled={busy || !view.configured || view.defects.length === 0} accept=".pdf,.docx,.hwp,.hwpx,.txt,.xlsx" onChange={e => { const f = e.target.files?.[0]; e.target.value = ''; if (f) void upload('artifacts', f, ['role', role], source ? ['sourceFileId', source] : undefined) }} />
        </label>
        <span className="regression-hint">이전 판(직전 패치 판, 없으면 01 자료)과 비교합니다. 프로그램 패치 대조는 아직 없습니다.</span>
      </div>
      {view.checks.length > 0 && <table className="regression-table">
        <thead><tr><th>문서</th><th>비교 대상</th><th>상태</th><th>결과</th><th /></tr></thead>
        <tbody>{view.checks.map(c => {
          const counts: Record<string, number> = {}
          for (const row of c.result.checks ?? []) counts[row.verdict] = (counts[row.verdict] ?? 0) + 1
          return <tr key={c.checkId} className={shown?.checkId === c.checkId ? 'selected' : undefined}>
            <td>{ROLES[c.role]} {c.version}판 <small>{c.filename}</small>{sourceOf(c.artifactId) && <div><small>원본: {sourceOf(c.artifactId)}</small></div>}</td><td>{c.previousLabel}</td>
            <td>{STATUS[c.status] ?? c.status}{c.status === 'RUNNING' && <span className="spinner" aria-hidden />} {errorText(c.errorCode)}</td>
            <td>{Object.entries(counts).map(([k, v]) => `${VERDICTS[k] ?? k} ${v}`).join(' · ')}{c.result.newCandidates?.length ? ` · 새 후보 ${c.result.newCandidates.length}` : ''}</td>
            <td>{c.status !== 'RUNNING' && <button className="quiet-button" onClick={() => setSelectedCheck(c.checkId)}>보기</button>}
              {c.status !== 'RUNNING' && <button className="quiet-button" disabled={busy || running} onClick={() => void recheck(c.artifactId)}>다시 대조</button>}</td>
          </tr>
        })}</tbody>
      </table>}
      {shown?.status === 'COMPLETED' && <div className="regression-result">
        <h4>{ROLES[shown.role]} {shown.version}판 대조 결과 <small>(이전: {shown.previousLabel}{shown.result.diff?.summary ? ` · 바뀐 문단 ${shown.result.diff.summary.CHANGED ?? 0}, 추가 ${shown.result.diff.summary.ADDED ?? 0}, 삭제 ${shown.result.diff.summary.REMOVED ?? 0}` : ''})</small></h4>
        <table className="regression-table">
          <thead><tr><th>결함</th><th>제안</th><th>근거</th><th>판단</th></tr></thead>
          <tbody>{(shown.result.checks ?? []).map(row => <tr key={row.defectId}>
            <td>{row.defectId} <small>{TARGETS[row.target] ?? row.target}</small></td>
            <td><span className={`regression-verdict verdict-${row.verdict.toLowerCase()}`}>{VERDICTS[row.verdict] ?? row.verdict}</span>
              {row.programCheckNeeded && <div><small>프로그램 확인 필요</small></div>}</td>
            <td>{row.evidenceQuote ? <><small>[{row.evidenceBlockId}]</small> <q>{row.evidenceQuote}</q></> : '-'}</td>
            <td>{row.reason} <small>({row.source === 'CODE' ? '코드' : 'Claude'})</small></td>
          </tr>)}</tbody>
        </table>
        <h4>패치로 생긴 새 결함 후보 ({shown.result.newCandidates?.length ?? 0})</h4>
        {(shown.result.newCandidates ?? []).length === 0 ? <p className="regression-hint">없음</p> : <table className="regression-table">
          <thead><tr><th>문단</th><th>인용</th><th>문제</th><th>제안</th></tr></thead>
          <tbody>{shown.result.newCandidates!.map((c, i) => <tr key={i}><td>{c.blockId}</td><td><q>{c.quote}</q></td><td>{c.problem}</td><td>{c.suggestion}</td></tr>)}</tbody>
        </table>}
      </div>}
    </section>
  </section>
}
