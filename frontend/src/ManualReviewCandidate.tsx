import { useState } from 'react'
import { criterionNames, qualityLabels, roleLabels, severityLabels, sourceLabels } from './defectCriteria'

export type Candidate = {
  id: string
  type: string
  source?: string
  criterionId?: string
  targets?: string[]
  title: string
  description?: string
  reason?: string
  page?: number | null
  quote?: string
  original?: string
  suggestion?: string
  typo?: { original: string; suggestion: string } | null
  evidence?: {
    /** 새 형식: role + blockId(검토 대상 블록이면 blockId, 참고 자료면 null). 예전 형식: page 만 있다.
     *  filename·filePage: 블록이 든 파일과 PDF 쪽(매뉴얼이 여러 파일일 때 어느 파일인지) */
    document?: { role?: string | null; page?: number | null; blockId?: string | null; filename?: string | null; filePage?: number | null; quote: string }[]
    screens?: { kind: string; id: string; label?: string; quote: string }[]
    execution?: { runId?: string; caseId: string; quote: string }[]
    documents?: { role: string; quote: string }[]
  }
  reference?: { url: string; scope: string; supportEnd: string; checkedAt: string }
  coverage?: string
  uncertainty?: string
  matchKey?: string
  /** 문서 체크리스트 후보: 체크리스트의 결함 정도·품질 특성(판정할 때 기본값) */
  checklistId?: string
  suggestedSeverity?: string | null
  suggestedQuality?: string | null
  /** 같은 제출의 이전 작업에서 판정한 같은 후보. 검토 당시 기준이며 판정을 옮기지는 않는다 */
  previousDecision?: { decision: 'CONFIRMED' | 'DISMISSED'; jobId: string; decidedAt: string; qualityCharacteristic?: string | null; severity?: string | null } | null
}
/** 판정 저장 본문(PUT). 대상·품질 특성·정도·메모는 선택 */
export type DecisionBody = {
  decision: 'CONFIRMED' | 'DISMISSED'
  note?: string
  targets?: string[]
  qualityCharacteristic?: string | null
  severity?: string | null
}
/** 서버가 돌려주는 저장된 판정 */
export type Decision = {
  decision: 'CONFIRMED' | 'DISMISSED'
  note?: string
  decidedAt?: string
  targets?: string[] | null
  qualityCharacteristic?: string | null
  severity?: string | null
}

type Draft = { targets: string[]; quality: string; severity: string; note: string }

const MAX_TARGETS = 10

/** 문서 근거 표기. 역할·블록이 있으면 "사용자 매뉴얼 M-12 · 관리자 매뉴얼.pdf 3쪽"(참고 자료는 역할 이름만), 예전 형식(page)은 "PDF n페이지" */
function documentLabel(item: { role?: string | null; page?: number | null; blockId?: string | null; filename?: string | null; filePage?: number | null }): string {
  if (item.role) {
    const name = roleLabels[item.role] ?? item.role
    if (!item.blockId) return name
    const where = item.filename ? ` · ${item.filename}${item.filePage != null ? ` ${item.filePage}쪽` : ''}` : ''
    return `${name} ${item.blockId}${where}`
  }
  if (item.page != null) return `PDF ${item.page}페이지`
  return item.blockId ?? '문서'
}

/** 후보 한 건. 근거 2열(문서 ↔ 프로그램)과 판정 입력을 보여 준다. 예전 형식 후보는 이전 화면대로 보여 준다 */
export function CandidateCard({ candidate, decision, onSave, onClear }: {
  candidate: Candidate
  decision?: Decision
  onSave: (body: DecisionBody) => Promise<boolean>
  onClear: () => Promise<boolean>
}) {
  const [editing, setEditing] = useState(false)
  const [draft, setDraft] = useState<Draft>({ targets: [], quality: '', severity: '', note: '' })
  const confirmed = decision?.decision === 'CONFIRMED'
  const dismissed = decision?.decision === 'DISMISSED'
  const structured = Boolean(candidate.evidence)
  const request = candidate.criterionId === 'REQUEST'
  const criterion = candidate.criterionId && candidate.criterionId.startsWith('D-') ? `${candidate.criterionId} · ${criterionNames[candidate.criterionId]}` : candidate.criterionId ? criterionNames[candidate.criterionId] : ''
  const documents = candidate.evidence?.document ?? []
  const documentQuotes = candidate.evidence?.documents ?? []
  const screens = candidate.evidence?.screens ?? []
  const executions = candidate.evidence?.execution ?? []
  const programCount = screens.length + executions.length

  const previous = candidate.previousDecision
  const previousLabel = previous?.decision === 'CONFIRMED' ? '이전 검토에서 확인됨' : previous?.decision === 'DISMISSED' ? '이전 검토에서 기각됨' : ''
  const previousDetail = previous?.decision === 'CONFIRMED'
    ? `${previous.qualityCharacteristic ? qualityLabels[previous.qualityCharacteristic] : '품질 특성 미정'} · ${previous.severity ? severityLabels[previous.severity] : '결함 정도 미정'}`
    : ''

  const openEditor = () => {
    // 현재 판정이 없을 때만 이전에 확인한 품질 특성·정도를 기본값으로 쓴다(사용자가 바꿀 수 있다)
    const prior = !decision && previous?.decision === 'CONFIRMED' ? previous : undefined
    setDraft({
      targets: decision?.targets ?? candidate.targets ?? [],
      quality: decision?.qualityCharacteristic ?? prior?.qualityCharacteristic ?? candidate.suggestedQuality ?? '',
      severity: decision?.severity ?? prior?.severity ?? candidate.suggestedSeverity ?? '',
      note: decision?.note ?? '',
    })
    setEditing(true)
  }
  const save = async () => {
    const ok = await onSave({
      decision: 'CONFIRMED',
      targets: draft.targets.map(target => target.trim()).filter(Boolean),
      qualityCharacteristic: draft.quality || null,
      severity: draft.severity || null,
      note: draft.note.trim() || undefined,
    })
    if (ok) setEditing(false)
  }
  const dismiss = async () => {
    setEditing(false)
    await onSave({ decision: 'DISMISSED' })
  }
  const clear = async () => {
    setEditing(false)
    await onClear()
  }

  return <article>
    <div className="manual-review-target"><h4>{candidate.title}</h4><span className="workspace-badge">확인 필요</span></div>
    <div className="manual-review-chips-row">
      {criterion && <span className="manual-review-criterion">{criterion}</span>}
      {candidate.source && <span className="manual-review-source">{sourceLabels[candidate.source] ?? candidate.source}</span>}
      {previous && <span className="manual-review-previous" title="검토 당시 기준: 이전 검토의 판정이며 지금 판정에는 반영되지 않습니다">
        {previousLabel}{previousDetail && ` (${previousDetail})`} <small>검토 당시 기준</small>
      </span>}
    </div>
    {candidate.targets && candidate.targets.length > 0 && <ul className="manual-review-chips" aria-label="결함 대상 제안">
      {candidate.targets.map((target, index) => <li key={index}>{target}</li>)}
    </ul>}
    {candidate.description && !request && <p>{candidate.description}</p>}
    {candidate.original !== undefined && <p><del>{candidate.original}</del> → <strong>{candidate.suggestion}</strong></p>}
    {structured && candidate.typo && <p><del>{candidate.typo.original}</del> → <strong>{candidate.typo.suggestion}</strong></p>}

    {structured && request && <section aria-label="업체 요청">
      <p>자료에 없어 업체에 요청할 정보</p>
      <p>{candidate.description}</p>
    </section>}

    {structured && !request && <>
      {/* 양쪽을 대조한 후보(프로그램 근거가 있거나 서로 다른 문서 인용이 있는 경우)에만 붙인다. 오탈자·누락 후보에는 맞지 않는다 */}
      {(programCount > 0 || new Set([...documents.flatMap(item => item.role ? [item.role] : []), ...documentQuotes.map(item => item.role)]).size >= 2) && <p className="manual-review-fixed">서로 다르게 기재·관찰된 내용입니다. 어느 쪽을 고칠지는 시험자가 판단합니다.</p>}
      <div className="manual-review-evidence">
        <section aria-label="문서 근거">
          <h5>문서 근거</h5>
          {documents.length + documentQuotes.length === 0 && <p>문서 근거 없음</p>}
          <ul>
            {documents.map((item, index) => <li key={`d${index}`}><strong>{documentLabel(item)}</strong><blockquote>{item.quote}</blockquote></li>)}
            {documentQuotes.map((item, index) => <li key={`s${index}`}><strong>{roleLabels[item.role] ?? item.role}</strong><blockquote>{item.quote}</blockquote></li>)}
          </ul>
        </section>
        <section aria-label="프로그램 근거">
          <h5>프로그램 근거</h5>
          {programCount === 0 ? <p>프로그램 근거 없음(문서만으로 제시된 후보)</p> : <ul>
            {screens.map((item, index) => <li key={`n${index}`}><strong>{item.kind === 'PAGE' ? '수집 페이지' : '메뉴 위치'}</strong> {item.label || item.id}<blockquote>{item.quote}</blockquote></li>)}
            {executions.map((item, index) => <li key={`e${index}`}><strong>시험 실행 TC {item.caseId}</strong>{item.runId ? ` · ${item.runId}` : ''}<blockquote>{item.quote}</blockquote></li>)}
          </ul>}
        </section>
      </div>
    </>}

    {!structured && <>
      <p>PDF {candidate.page}페이지</p><blockquote>{candidate.quote}</blockquote>
      <p>{candidate.reason}</p>
    </>}

    {candidate.coverage && <p className="manual-review-note">확인한 범위: {candidate.coverage}</p>}
    {candidate.uncertainty && <p className="manual-review-note">확정하지 못한 점: {candidate.uncertainty}</p>}

    <div className="manual-review-toolbar" role="group" aria-label={`${candidate.title} 판정`}>
      <button type="button" className={confirmed ? 'primary-button' : 'quiet-button'} aria-pressed={confirmed} onClick={() => { if (!editing) openEditor() }}>결함으로 확인</button>
      <button type="button" className={dismissed ? 'primary-button' : 'quiet-button'} aria-pressed={dismissed} onClick={() => void dismiss()}>결함 아님으로 기각</button>
      {decision && <button type="button" className="quiet-button" onClick={() => void clear()}>판정 취소</button>}
    </div>
    {!editing && confirmed && <div className="manual-review-decided">
      <p>저장된 판정: 결함으로 확인 · 대상 {decision?.targets?.length ?? candidate.targets?.length ?? 0}개</p>
      {decision?.targets && decision.targets.length > 0 && <ul className="manual-review-chips" aria-label="저장된 결함 대상">
        {decision.targets.map((target, index) => <li key={index}>{target}</li>)}
      </ul>}
      <p>{decision?.qualityCharacteristic ? qualityLabels[decision.qualityCharacteristic] : '품질 특성 미정'} · {decision?.severity ? severityLabels[decision.severity] : '결함 정도 미정'}</p>
      {(!decision?.qualityCharacteristic || !decision?.severity) && <p className="manual-review-note">품질 특성·정도 미정</p>}
      {decision?.note && <p>메모: {decision.note}</p>}
      <button type="button" className="quiet-button" onClick={openEditor}>수정</button>
    </div>}
    {editing && <fieldset className="manual-review-decision-form" aria-label={`${candidate.title} 결함 입력`}>
      <legend>결함 대상</legend>
      {draft.targets.map((target, index) => <div className="manual-review-row" key={index}>
        <input aria-label={`결함 대상 ${index + 1}`} maxLength={200} value={target}
          onChange={e => setDraft(current => ({ ...current, targets: current.targets.map((item, i) => i === index ? e.target.value : item) }))} />
        <button type="button" className="quiet-button" onClick={() => setDraft(current => ({ ...current, targets: current.targets.filter((_, i) => i !== index) }))}>삭제</button>
      </div>)}
      <button type="button" className="quiet-button" disabled={draft.targets.length >= MAX_TARGETS}
        onClick={() => setDraft(current => ({ ...current, targets: [...current.targets, ''] }))}>대상 추가</button>
      <label className="manual-review-field">품질 특성 (선택)
        <select aria-label="품질 특성" value={draft.quality} onChange={e => setDraft(current => ({ ...current, quality: e.target.value }))}>
          <option value="">미정</option>
          {Object.entries(qualityLabels).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
        </select>
      </label>
      <div className="manual-review-field" role="radiogroup" aria-label="결함 정도 (선택)">
        <span>결함 정도 (선택)</span>
        {[['', '미정'], ...Object.entries(severityLabels)].map(([value, label]) => <label key={value || 'none'}>
          <input type="radio" name={`severity-${candidate.id}`} checked={draft.severity === value} onChange={() => setDraft(current => ({ ...current, severity: value }))} /> {label}
        </label>)}
      </div>
      <label className="manual-review-field">메모 (선택)
        <textarea maxLength={500} rows={2} value={draft.note} onChange={e => setDraft(current => ({ ...current, note: e.target.value }))} />
      </label>
      <div className="manual-review-toolbar">
        <button type="button" className="primary-button" onClick={() => void save()}>저장</button>
        <button type="button" className="quiet-button" onClick={() => setEditing(false)}>취소</button>
      </div>
    </fieldset>}

    {candidate.reference && <p>일반 지원 종료일 {candidate.reference.supportEnd} · 기준 확인일 {candidate.reference.checkedAt}<br />{candidate.reference.scope} · <a href={/^https:\/\/learn\.microsoft\.com\//.test(candidate.reference.url) ? candidate.reference.url : undefined} target="_blank" rel="noreferrer">공식 지원 기준</a></p>}
  </article>
}
