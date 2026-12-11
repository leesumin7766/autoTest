import { apiFetch as fetch } from './apiFetch'
import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { classifyTcFeature } from './tcClassification'
import { ReadBindingsEditor } from './ReadBindingsEditor'
import { HelpTip } from './HelpTip'

// Refresh persisted sources on tab entry while retaining local review state.

type Authentication = {required:boolean;targetUrl?:string;loginUrl?:string;failedAttemptLimit?:number;policyNote?:string;loginConfigured?:boolean;verifiedCrawlAuthentication?:boolean}
type FeatureType = '로그인' | '주요기능' | '부가기능' | 'CRUD'
type MenuRow = { rowId: string; included: boolean; rowType?: string; functionName: string; menuPath: string[]; menuDescription: string; featureType?: FeatureType }
type Menu = { authentication?:Authentication; jobId: string; productName: string; status: string; revision: number; stale: boolean; generationMode: string; output?: { rows: MenuRow[]; completionStatus?: string } }
type MenuView = { job: Menu | null; history: { jobId: string; productName: string; status: string }[] }
type Tc = { id: string; tcId: string; featureId: string; featurePath: string[]; featureType: string; qualityCharacteristic: string; subCharacteristic: string; scenario: string; inputs: string; expectedResult: string; result: null; scopeDescription: string; ruleId: string; evidence: unknown[]; defectExample: { summary: string; severity: string; content: string }; executionPlan: { targetUrl: string; steps: string[]; applicability: string; requiredContext: string[]; specificationVersion?: string }; executionReadiness?: string; decision?: { mode: Mode; defaultMode: Mode; source: 'USER' | 'DEFAULT'; reason?: string }; context?: { status: ContextStatus; items: { need: string; value: string }[]; note: string; revision: number } }
type ContextStatus = 'NOT_NEEDED' | 'MISSING' | 'PARTIAL' | 'COMPLETE' | 'READ_BINDING'
type Mode = 'AUTO' | 'MANUAL' | 'EXCLUDED'
type Output = { decisionRevision?: number; decisionSummary?: Record<Mode, number> & { contextNeeded?: number }; productName: string; featureCount: number; caseCount: number; templateVersion: string; testCases: Tc[]; summary: Record<string, number>; source?: {authentication?: Authentication} }
type SetView = { set: { setId: string; stale: boolean; menuJobId: string; menuRevision: number; output: Output } | null; history: { setId: string; createdAt: string; menuRevision: number }[] }
const featureTypes: FeatureType[] = ['로그인', '주요기능', '부가기능', 'CRUD']
const modeLabels: Record<Mode, string> = { AUTO: '자동', MANUAL: '수동', EXCLUDED: '제외' }
const modeHelp = '자동: 프로그램이 브라우저로 수행 · 수동: 시험원이 직접 확인하고 결과 입력 · 제외: 이 제품에 해당하지 않음(사유 필수)'
const modeOf = (tc: Tc): Mode => tc.decision?.mode || 'AUTO'
// 자동 TC 인데 실행 시 필요한 정보가 아직 채워지지 않음(조회 명세는 근거 연결이 끝나지 않음)
const needsInfo = (tc: Tc) => modeOf(tc) === 'AUTO' && (tc.context ? ['MISSING', 'PARTIAL'].includes(tc.context.status) || (tc.context.status === 'READ_BINDING' && tc.executionReadiness !== 'READY') : tc.executionReadiness === 'NEEDS_CONTEXT')
const contextLabels: Record<ContextStatus, string> = { NOT_NEEDED: '필요 정보 없음', MISSING: '정보 필요', PARTIAL: '정보 일부 입력', COMPLETE: '시험 자료 입력됨', READ_BINDING: '조회 근거 연결' }
const statusLabels: Record<string, string> = { APPROVED: '승인 완료', DRAFT: '초안', GENERATING: '생성 중', FAILED: '실패', CANCELED: '중단' }

export function MenuTcPanel({ submissionId, memberId, active = true, onGenerated }: { submissionId: string; memberId: string; active?: boolean; onGenerated?: (setId: string) => void }) {
  const [menuView, setMenuView] = useState<MenuView>({ job: null, history: [] })
  const [selectedMenu, setSelectedMenu] = useState('')
  const [loginUrl,setLoginUrl] = useState('')
  const [types, setTypes] = useState<Record<string, FeatureType>>({})
  const [view, setView] = useState<SetView>({ set: null, history: [] })
  const [busy, setBusy] = useState(false), [loading, setLoading] = useState(true), [error, setError] = useState('')
  const [search, setSearch] = useState(''), [page, setPage] = useState(0), [detail, setDetail] = useState<Tc | null>(null)
  const [modeFilter, setModeFilter] = useState<'' | Mode | 'NEEDS'>(''), [bulkType, setBulkType] = useState(''), [bulkMode, setBulkMode] = useState<Mode>('MANUAL')
  const [pending, setPending] = useState<{ ids: string[]; mode: Mode; label: string } | null>(null), [reason, setReason] = useState(''), [notice, setNotice] = useState('')
  const [contextValues, setContextValues] = useState<Record<string, string>>({}), [contextNote, setContextNote] = useState(''), [contextFor, setContextFor] = useState('')
  const menuVersion = useRef('')
  const tcVersion = useRef('')
  useEffect(() => { tcVersion.current = view.set?.setId || '' }, [view.set?.setId])
  const [uploadedFile, setUploadedFile] = useState('')
  const [tcAvailable, setTcAvailable] = useState(false), [loadFailed, setLoadFailed] = useState(false)
  const base = `/api/submissions/${submissionId}/menu-test-cases`
  const request = useCallback(async (url: string, options: RequestInit = {}) => {
    const response = await fetch(url, { ...options, headers: { 'X-Member-Id': memberId, ...(options.body ? { 'Content-Type': 'application/json' } : {}) } })
    let body
    try { body = await response.json() } catch { throw new Error('TC 서비스에 연결하지 못했습니다. 최신 서버가 실행 중인지 확인해주세요.') }
    if (!response.ok) throw new Error(body.message || (response.status === 404 && url.includes('/menu-test-cases') ? '현재 서버에 TC 생성 API가 반영되지 않았습니다. 메뉴트리는 보존되어 있으며 서버 업데이트가 필요합니다. (HTTP 404)' : `TC 요청을 처리하지 못했습니다. (HTTP ${response.status})`))
    return body
  }, [memberId])
  const load = useCallback(async (signal?: AbortSignal) => {
    const [menus, sets] = await Promise.allSettled([
      request(`/api/submissions/${submissionId}/functional-menu${selectedMenu ? `?job=${encodeURIComponent(selectedMenu)}` : ''}`, { signal }) as Promise<MenuView>,
      request(base, { signal }) as Promise<SetView>,
    ])
    if (signal?.aborted) return
    const errors: string[] = []
    if (menus.status === 'fulfilled') {
      setMenuView(menus.value)
      const version = `${menus.value.job?.jobId}:${menus.value.job?.revision}`
      if (version !== menuVersion.current) { setTypes({}); menuVersion.current = version }
    } else errors.push(menus.reason instanceof Error ? menus.reason.message : '메뉴트리 조회 실패')
    if (sets.status === 'fulfilled') { if(tcVersion.current !== (sets.value.set?.setId || '')){setDetail(null);setPage(0)} setView(sets.value); setTcAvailable(true) }
    else { setTcAvailable(false); errors.push(sets.reason instanceof Error ? sets.reason.message : 'TC 조회 실패') }
    setError(errors.join(' ')); setLoadFailed(errors.length > 0)
  }, [base, request, selectedMenu, submissionId])
  useEffect(() => {
    if (!active) return
    const controller = new AbortController(); setLoading(true); setError('')
    void load(controller.signal).catch(failure => { if (!controller.signal.aborted) { setError(failure.message); setLoadFailed(true) } })
      .finally(() => { if (!controller.signal.aborted) setLoading(false) })
    return () => controller.abort()
  }, [load, active])
  const retry = () => void action(async () => { try { await load() } catch (failure) { setLoadFailed(true); throw failure } })
  const action = async (work: () => Promise<void>) => { setBusy(true); setError(''); setLoadFailed(false); try { await work() } catch (failure) { setError(failure instanceof Error ? failure.message : '요청 실패') } finally { setBusy(false) } }
  const menu = menuView.job
  const features = useMemo(() => menu?.output?.rows.filter(row => row.included && row.rowType !== 'MENU_OBSERVATION') || [], [menu])
  const typeFor = (row: MenuRow): FeatureType => classifyTcFeature(row.functionName, types[row.rowId], row.featureType)
  const loginCount = features.filter(row => typeFor(row) === '로그인').length
  const crudCount = features.filter(row => typeFor(row) === 'CRUD').length
  const authentication = menu?.authentication
  const loginUrls = [...new Set([authentication?.targetUrl,authentication?.loginUrl].filter((url):url is string=>!!url))]
  const selectedLoginUrl = loginUrls.includes(loginUrl)?loginUrl:authentication?.loginUrl || authentication?.targetUrl || ''
  const automaticLogin = !!authentication?.required && loginCount===0
  const expectedCount = loginCount * 27 + crudCount * 16 + (features.length - loginCount - crudCount) * 9 + 68 + (automaticLogin?27:0)
  const ready = (!selectedMenu || selectedMenu === menu?.jobId) && menu?.status === 'APPROVED' && !menu.stale && menu.generationMode !== 'MOCK' && menu.output?.completionStatus !== 'PARTIAL' && features.length > 0
  const output = view.set?.output
  const filtered = useMemo(() => (output?.testCases || []).filter(tc => `${tc.tcId} ${tc.featurePath.join(' ')} ${tc.scenario} ${tc.qualityCharacteristic}`.toLowerCase().includes(search.toLowerCase())
    && (!modeFilter || (modeFilter === 'NEEDS' ? needsInfo(tc) : modeOf(tc) === modeFilter))), [output, search, modeFilter])
  const featureTypesInSet = useMemo(() => [...new Set((output?.testCases || []).map(tc => tc.featureType))], [output])
  const needsCount = useMemo(() => (output?.testCases || []).filter(needsInfo).length, [output])
  // 상세를 연 TC 의 시험 자료를 폼에 채운다(다른 TC 를 열면 다시 채움)
  useEffect(() => {
    if (!detail || detail.id === contextFor) return
    setContextFor(detail.id); setContextNote(detail.context?.note || '')
    setContextValues(Object.fromEntries((detail.context?.items || []).map(item => [item.need, item.value])))
  }, [detail, contextFor])
  const saveContext = (tc: Tc) => action(async () => {
    const items = tc.executionPlan.requiredContext.map(need => ({ need, value: (contextValues[need] || '').trim() }))
    const next: SetView = await request(`${base}/${view.set!.setId}/cases/${encodeURIComponent(tc.id)}/context`, { method: 'PUT', body: JSON.stringify({ revision: tc.context?.revision || 0, items, note: contextNote.trim() }) })
    setView(next); const updated = next.set?.output.testCases.find(item => item.id === tc.id) || null; setDetail(updated)
    setNotice(`${tc.tcId} 시험 자료를 저장했습니다 · ${contextLabels[updated?.context?.status || 'MISSING']}`)
  })
  // 수행 방식 저장. 제외는 사유를 받은 뒤 저장한다
  const save = (ids: string[], mode: Mode, why: string, kept = 0) => action(async () => {
    const next: SetView = await request(`${base}/${view.set!.setId}/decisions`, { method: 'PUT', body: JSON.stringify({ revision: output?.decisionRevision || 0, decisions: ids.map(caseId => ({ caseId, mode, reason: why })) }) })
    setView(next); setPending(null); setReason('')
    setDetail(current => current ? next.set?.output.testCases.find(tc => tc.id === current.id) || null : null)
    setNotice(`${ids.length.toLocaleString()}개 TC를 '${modeLabels[mode]}'(으)로 저장했습니다.${kept ? ` 사유를 적어 제외한 ${kept.toLocaleString()}개는 그대로 두었습니다(행에서 직접 바꿀 수 있습니다).` : ''}`)
  })
  // bulk=true: 일괄 지정. 사유를 적어 제외한 TC 는 일괄로 덮어쓰지 않는다
  const decide = (ids: string[], mode: Mode, label: string, bulk = false) => {
    if (!view.set) return
    let kept = 0
    if (bulk && mode !== 'EXCLUDED') {
      const excludedIds = new Set(output!.testCases.filter(tc => modeOf(tc) === 'EXCLUDED').map(tc => tc.id))
      const before = ids.length; ids = ids.filter(id => !excludedIds.has(id)); kept = before - ids.length
    }
    setNotice('')
    if (!ids.length) { if (kept) setNotice(`선택한 TC가 모두 제외 상태라 바꾸지 않았습니다(행에서 직접 바꿀 수 있습니다).`); return }
    if (mode === 'EXCLUDED') { setPending({ ids, mode, label }); setReason(''); return }
    void save(ids, mode, '', kept)
  }
  const pages = Math.max(1, Math.ceil(filtered.length / 25)), activePage = Math.min(page, pages - 1)
  const saveBlob = (blob: Blob, filename: string) => { const url = URL.createObjectURL(blob); const link = document.createElement('a'); link.href = url; link.download = filename; link.click(); window.setTimeout(() => URL.revokeObjectURL(url), 1000) }
  return <section className="menu-tc-panel" aria-label="메뉴트리 기반 TC 생성">
    <div className="section-heading"><h2>1. TC 초안 만들기 <HelpTip>승인한 메뉴트리의 기능마다 기능구분에 맞는 시험 항목을 만듭니다(로그인 27개 · 주요·부가기능 9개 · CRUD 16개, 수집 근거가 있는 조회 화면은 화면 표시 확인 TC 추가). 해당하지 않을 수 있는 항목도 만들어 두고, 아래 2단계에서 제외할 수 있습니다. P/F/N/A 판정은 시험 실행 뒤에 합니다.</HelpTip></h2></div>
    {error && <p className="global-notice error-copy" role="alert">{error}{loadFailed && <button type="button" className="text-button retry-button" onClick={retry}>다시 시도</button>}</p>}
    {loading && <p role="status"><span className="spinner" /> 승인 메뉴트리와 TC를 확인하고 있습니다…</p>}
    <div className="tc-menu-pick">
      <label className="tc-field">메뉴트리<select value={selectedMenu || menu?.jobId || ''} disabled={busy || loading} onChange={event => setSelectedMenu(event.target.value)}>
        {!menuView.history.length && <option value="">03에서 승인한 메뉴트리가 없습니다</option>}
        {menuView.history.map(item => <option key={item.jobId} value={item.jobId}>{item.productName} · {statusLabels[item.status] || item.status}{item.jobId === menu?.jobId ? ` · 버전 ${menu.revision}` : ''}</option>)}
      </select></label>
      <label className="file-picker quiet-button"><input type="file" accept=".xlsx,.json" aria-label="메뉴트리 파일 업로드" disabled={busy || loading} onChange={event => {
        const input = event.currentTarget, file = input.files?.[0]; if (!file) return
        void action(async () => {
          setUploadedFile('')
          const form = new FormData(); form.append('file', file)
          const response = await fetch(`/api/submissions/${submissionId}/functional-menu/upload`, { method: 'POST', headers: { 'X-Member-Id': memberId }, body: form })
          let body; try { body = await response.json() } catch { throw new Error('메뉴트리 업로드 응답을 읽지 못했습니다.') }
          if (!response.ok) throw new Error(body.message || (response.status === 404 ? '현재 서버에 메뉴트리 업로드 API가 반영되지 않았습니다. 서버 업데이트 후 다시 시도해주세요.' : '메뉴트리를 업로드하지 못했습니다.'))
          if (!body.job?.jobId) throw new Error('업로드 결과에 메뉴트리 정보가 없습니다.')
          const history = [...(body.history || menuView.history)].filter((item: {jobId: string}) => item.jobId !== body.job.jobId)
          setMenuView({ job: body.job, history: [{ jobId: body.job.jobId, productName: body.job.productName, status: body.job.status }, ...history] })
          setTypes({}); menuVersion.current = `${body.job.jobId}:${body.job.revision}`
          setSelectedMenu(body.job.jobId)
          setUploadedFile(file.name)
        }).finally(() => { input.value = '' })
      }} /><span>메뉴트리 파일 올리기</span></label>
      <HelpTip>03에서 받은 메뉴트리 .xlsx 나 rows 가 담긴 .json 을 올리면 화면 수집 없이 TC를 만들 수 있습니다. 01 자료 등록은 필요합니다.</HelpTip>
      {uploadedFile && <span role="status" className="tc-upload-done">{uploadedFile} 올림</span>}
    </div>
    {menu?.stale && <p className="functional-menu-warning">메뉴트리를 만든 뒤 문서가 바뀌었습니다. 03에서 다시 승인하세요.</p>}
    {!ready && !loading && <p className="functional-menu-warning">{menu && menu.status !== 'APPROVED' ? '이 메뉴트리는 아직 승인되지 않았습니다. 03에서 승인하세요.' : '03에서 기능을 포함해 승인한 메뉴트리가 필요합니다.'}</p>}
    {!!features.length && <details className="menu-generation-settings"><summary>기능구분 · {features.length}개 기능 <HelpTip>직접 고른 구분과 메뉴트리에 적힌 구분이 먼저입니다. 없으면 로그인 기능인지 보고, 기능명 끝이 조회·생성·삭제·등록·수정이면 CRUD, 나머지는 주요기능으로 제안합니다. 구분에 따라 만들어지는 TC 수가 달라집니다.</HelpTip></summary>
      <div className="tc-feature-list">{features.map(row => <label key={row.rowId}><span>{[...row.menuPath, row.functionName].join(' / ')}<small>{row.menuDescription}</small></span><select aria-label={`${row.functionName} 기능구분`} value={typeFor(row)} disabled={busy || loading} onChange={event => setTypes(current => ({ ...current, [row.rowId]: event.target.value as FeatureType }))}>{featureTypes.map(type => <option key={type}>{type}</option>)}</select></label>)}</div>
    </details>}
    {authentication?.required&&loginUrls.length>0&&<label className="tc-field"><span>로그인 화면 주소 <HelpTip>로그인이 필요한 제품이라 로그인 TC 27개를 함께 만듭니다. 메뉴 배치와 상관없이 들어가며, 로그인 성공 판정을 뜻하지는 않습니다.</HelpTip></span><select aria-label="로그인 화면 주소" value={selectedLoginUrl} disabled={busy||loading} onChange={event=>setLoginUrl(event.target.value)}>{loginUrls.map(url=><option key={url} value={url}>{url===authentication.targetUrl?'기본 URL':'설정된 로그인 URL'} · {url}</option>)}</select>
      {!!output?.source?.authentication?.loginUrl&&output?.source?.authentication?.loginUrl!==selectedLoginUrl&&<small className="error-copy">지금 초안과 주소가 다릅니다. TC 초안을 다시 만들어야 적용됩니다.</small>}</label>}
    <div className="tc-generate-toolbar"><span>{features.length ? `기능 ${features.length}개 · 기본 TC ${expectedCount.toLocaleString()}개` : ''}</span><button className="primary-button" disabled={!ready || !tcAvailable || busy || loading} onClick={() => void action(async () => {
      const featureTypes = Object.fromEntries(features.map(row => [row.rowId, typeFor(row)]))
      const next: SetView = await request(base, { method: 'POST', body: JSON.stringify({ menuJobId: menu!.jobId, featureTypes, loginUrl:authentication?.required?selectedLoginUrl:undefined }) }); setView(next); if(next.set)onGenerated?.(next.set.setId); setSearch(''); setPage(0); setDetail(null)
    })}>{busy ? '처리 중…' : output ? 'TC 초안 다시 만들기' : 'TC 초안 만들기'}</button></div>
    {output && <>
      <div className="section-heading tc-review-heading"><h2>2. TC 검토 · {output.productName} <span className="workspace-badge">{output.caseCount.toLocaleString()}개</span></h2></div>
      {view.set?.stale && <p className="functional-menu-warning">메뉴트리나 문서가 바뀌었습니다. 이 초안은 이전 기준이니 다시 만들어 주세요.</p>}
      {output.source?.authentication?.required&&<p className="tc-login-note">로그인 TC가 맨 앞에 있습니다 · 로그인 화면 {output.source.authentication.loginUrl || '주소 확인 필요'} <HelpTip>{output.source.authentication.policyNote} 계정 잠금 시험은 전용 계정과 잠금 해제 방법을 미리 준비하세요.</HelpTip></p>}
      <div className="tc-output-toolbar">
        {view.history.length > 1 && <label>생성 이력<select aria-label="TC 생성 이력" value={view.set?.setId || ''} disabled={busy || loading} onChange={event => { const id = event.target.value; void action(async () => { setView(await request(`${base}?set=${encodeURIComponent(id)}`)); setPage(0); setDetail(null) }) }}>{view.history.map(item => <option key={item.setId} value={item.setId}>{new Date(item.createdAt).toLocaleString('ko-KR')} · 메뉴트리 버전 {item.menuRevision}</option>)}</select></label>}
        <button className="quiet-button" disabled={busy || view.set?.stale} onClick={() => void action(async () => { const response = await fetch(`${base}/${view.set!.setId}/download`, { headers: { 'X-Member-Id': memberId } }); if (!response.ok) { const body = await response.json(); throw new Error(body.message || '다운로드 실패') } saveBlob(await response.blob(), `${output.productName}-TC-초안.xlsx`) })}>Excel 받기</button>
        <button className="quiet-button" disabled={busy || view.set?.stale} onClick={() => saveBlob(new Blob([JSON.stringify(output, null, 2)], { type: 'application/json' }), `${output.productName}-TC-실행입력.json`)}>실행 입력 JSON</button>
      </div>
      <div className="tc-decision-summary" aria-label="수행 방식">
        <strong>수행 방식</strong> <HelpTip>{modeHelp}. 공통·추가 증거 TC는 처음에 '수동'으로 둡니다.</HelpTip> <span>자동 {(output.decisionSummary?.AUTO || 0).toLocaleString()} · 수동 {(output.decisionSummary?.MANUAL || 0).toLocaleString()} · 제외 {(output.decisionSummary?.EXCLUDED || 0).toLocaleString()}</span>
        {needsCount > 0 && <><button type="button" className="text-button tc-needs-link" onClick={() => { setModeFilter('NEEDS'); setPage(0) }}>자동 중 정보 필요 {needsCount.toLocaleString()}개</button><HelpTip>이대로 실행하면 모델이 빠진 정보를 추측합니다. 상세 보기 → 시험 자료에 입력값·대상 데이터를 적어 주세요.</HelpTip></>}
      </div>
      <div className="tc-output-toolbar">
        <label>보기<select aria-label="수행 방식으로 거르기" value={modeFilter} onChange={event => { setModeFilter(event.target.value as typeof modeFilter); setPage(0) }}>
          <option value="">전체</option><option value="AUTO">자동</option><option value="MANUAL">수동</option><option value="EXCLUDED">제외</option><option value="NEEDS">자동 · 정보 필요</option></select></label>
        <label>일괄 지정<select aria-label="일괄 지정 대상" value={bulkType} onChange={event => setBulkType(event.target.value)}>
          <option value="">지금 보이는 TC 전체({filtered.length.toLocaleString()}개)</option>{featureTypesInSet.map(type => <option key={type} value={type}>기능구분 · {type}</option>)}</select></label>
        <select aria-label="일괄 지정 방식" value={bulkMode} onChange={event => setBulkMode(event.target.value as Mode)}>{(['AUTO', 'MANUAL', 'EXCLUDED'] as Mode[]).map(mode => <option key={mode} value={mode}>{modeLabels[mode]}</option>)}</select>
        <button className="quiet-button" disabled={busy || !!view.set?.stale || !filtered.length} onClick={() => {
          const targets = bulkType ? output.testCases.filter(tc => tc.featureType === bulkType) : filtered
          decide(targets.map(tc => tc.id), bulkMode, bulkType ? `기능구분 '${bulkType}'` : '지금 보이는 TC', true)
        }}>일괄 적용</button>
      </div>
      {pending && <div className="tc-decision-reason" role="group" aria-label="제외 사유">
        <label className="tc-field">{pending.label} {pending.ids.length.toLocaleString()}개를 제외하는 사유<input autoFocus maxLength={500} value={reason} placeholder="예: 다국어를 제공하지 않는 제품" onChange={event => setReason(event.target.value)} /></label>
        <button className="primary-button" disabled={busy || !reason.trim()} onClick={() => void save(pending.ids, 'EXCLUDED', reason.trim())}>제외 저장</button>
        <button className="quiet-button" disabled={busy} onClick={() => { setPending(null); setReason('') }}>취소</button>
      </div>}
      {notice && <p role="status" className="response-empty">{notice}</p>}
      <label className="tc-field">검색<input type="search" value={search} placeholder="TC-ID·기능·시나리오·품질특성" onChange={event => { setSearch(event.target.value); setPage(0) }} /></label>
      <div className="tc-table-scroll"><table className="tc-table"><thead><tr>{['TC-ID', '기능 경로', '기능구분', '품질특성', '시험 시나리오', '기대 결과', '수행 방식', '상세'].map(title => <th key={title}>{title}</th>)}</tr></thead><tbody>{filtered.slice(activePage * 25, (activePage + 1) * 25).map(tc => <tr key={tc.id}><td>{tc.tcId}</td><td>{tc.featurePath.join(' / ')}</td><td>{tc.featureType}</td><td>{tc.qualityCharacteristic}<br /><small>{tc.subCharacteristic}</small></td><td>{tc.scenario}</td><td>{tc.expectedResult || '실행 전 보완 필요'}</td><td><select aria-label={`${tc.tcId} 수행 방식`} value={modeOf(tc)} disabled={busy || !!view.set?.stale} onChange={event => decide([tc.id], event.target.value as Mode, tc.tcId)}>{(['AUTO', 'MANUAL', 'EXCLUDED'] as Mode[]).map(mode => <option key={mode} value={mode}>{modeLabels[mode]}</option>)}</select>{tc.decision?.source === 'USER' && <small> 직접 지정</small>}{modeOf(tc) === 'AUTO' && tc.context && tc.context.status !== 'NOT_NEEDED' && <small className={needsInfo(tc) ? 'error-copy' : ''}><br />{tc.context.status === 'READ_BINDING' ? (tc.executionReadiness === 'READY' ? '조회 근거 연결됨' : '조회 근거 연결 필요') : contextLabels[tc.context.status]}</small>}{tc.decision?.reason && <small><br />{tc.decision.reason}</small>}</td><td><button className="quiet-button" onClick={() => setDetail(tc)}>상세 보기</button></td></tr>)}</tbody></table></div>
      <div className="tc-pagination"><button className="quiet-button" disabled={activePage === 0} onClick={() => setPage(activePage - 1)}>이전</button><span aria-live="polite">{activePage + 1} / {pages}쪽 · {filtered.length}개</span><button className="quiet-button" disabled={activePage + 1 >= pages} onClick={() => setPage(activePage + 1)}>다음</button></div>
      {detail && <section className="tc-case-detail" aria-label="TC 상세"><div className="section-heading"><h3>{detail.tcId} · 상세</h3><button className="quiet-button" onClick={() => setDetail(null)}>상세 닫기</button></div><p>{detail.featurePath.join(' → ')} · {detail.scopeDescription}</p><dl><dt>수행 방식</dt><dd>{modeLabels[modeOf(detail)]}{detail.decision?.source === 'USER' ? ' · 직접 지정' : ' · 기본값'}{detail.decision?.reason ? ` · 사유: ${detail.decision.reason}` : ''}</dd><dt>입력·사전조건</dt><dd>{detail.inputs || '보완 필요'}</dd><dt>기대 결과</dt><dd>{detail.expectedResult || '보완 필요'}</dd><dt>실행 절차</dt><dd><ol>{detail.executionPlan.steps.map((step, i) => <li key={i}>{step}</li>)}</ol></dd><dt>실행 시 필요한 정보</dt><dd>{detail.executionPlan.requiredContext.join(' · ') || '없음'}</dd>
        <dt>시험 자료</dt><dd>{modeOf(detail) !== 'AUTO' ? '자동 TC에만 적습니다. 수동 TC는 07 결함 검토에서 결과와 근거를 입력합니다.'
          : detail.context?.status === 'READ_BINDING' ? '조건 입력 없는 조회 TC입니다. 아래 \'조회 실행 명세 근거 연결\'에서 화면·근거를 연결하세요.'
          : !detail.executionPlan.requiredContext.length ? '이 TC는 추가로 필요한 정보가 없습니다.'
          : <div className="tc-context-form">
            <small>입력값·대상 데이터·기대 데이터·계정 역할을 적습니다. 비밀번호·토큰은 적지 마세요. <HelpTip>실행 때 모델 계획과 판정에 '시험원이 준 자료'로 전달되며, 관찰 증거로는 쓰지 않습니다. 시험 계정은 02 화면 수집의 로그인 정보에 저장합니다.</HelpTip></small>
            {detail.executionPlan.requiredContext.map(need => <label key={need} className="tc-field">{need}<textarea rows={2} maxLength={1000} value={contextValues[need] || ''} placeholder="예: 아이디 qa_user01 / 이름 시험계정 / 저장 후 목록 첫 행에 qa_user01 표시" disabled={busy || !!view.set?.stale} onChange={event => { const value = event.target.value; setContextValues(current => ({ ...current, [need]: value })) }} /></label>)}
            <label className="tc-field">추가 메모(선택)<textarea rows={2} maxLength={2000} value={contextNote} disabled={busy || !!view.set?.stale} onChange={event => setContextNote(event.target.value)} /></label>
            <div className="tc-output-toolbar"><button className="primary-button" disabled={busy || !!view.set?.stale} onClick={() => void saveContext(detail)}>시험 자료 저장</button><span>{contextLabels[detail.context?.status || 'MISSING']}</span></div>
          </div>}</dd><dt>적용 조건</dt><dd>{detail.executionPlan.applicability}</dd><dt>결함 작성 예시 · 실제 결함 아님</dt><dd>{detail.defectExample.severity} · {detail.defectExample.summary}<pre>{detail.defectExample.content}</pre></dd></dl><details><summary>생성 규칙·원본 근거</summary><p>{detail.ruleId} · {detail.featureId}</p><pre>{JSON.stringify(detail.evidence, null, 2)}</pre></details></section>}
      {view.set && <ReadBindingsEditor key={`${submissionId}:${view.set.setId}`} submissionId={submissionId} memberId={memberId} setId={view.set.setId} cases={output.testCases} disabled={busy || !!view.set.stale} onSaved={() => load()} />}
      <small className="tc-template-version">템플릿 {output.templateVersion} · 제외한 TC도 원본에 남습니다.</small>
    </>}
  </section>
}
