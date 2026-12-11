import { apiFetch as fetch } from './apiFetch'
import { useCallback, useEffect, useRef, useState } from 'react'
import { HelpTip } from './HelpTip'

type Row = { featureType?: string; targetUrl?: string; rowId: string; originRowId?: string; included: boolean; menuPath: string[]; functionName: string; menuDescription: string
  validationIssues?: {code:string;message:string;sourceId?:string;quote?:string}[]
  placementReview?: { method: string; proposedMenuPath: string[]; reason: string; menuSourceId?: string; documentSourceId?: string }
  location: string; verificationStatus: string; rowType?: string; placementStatus?: string; evidenceStatus?: string; connectionStatus?: string; evidence: { sourceId: string; quote: string }[]; matchedMenuKeys: string[]; reviewNotes: string[] }
type Source = { id: string; kind: string; filename?: string; role?: string; pageIndex?: number; text?: string }
type Job = { jobId: string; crawlJobId: string; productName: string; status: string; revision: number; stale: boolean; generationMode: string
  authentication?: {required:boolean;targetUrl?:string;loginUrl?:string;verifiedCrawlAuthentication?:boolean}
  newerCrawlAvailable?: boolean
  targetUrl?: string
  webStructure?: { version: string; nodes: { path: string[]; kind: string; depthReviewRequired?: boolean }[] }
  errorCode?: string; warnings: string[]; sources: Source[]; progress?: { completed: number; total: number }; output?: { rows: Row[]; coverageReport?: { documentSourceCount:number; referencedDocumentSourceCount:number; note:string; unreferencedDocumentSources:{sourceId:string;filename:string;role:string}[] }; completionStatus?: string; issueCount?: number; diagnosticsTruncated?: boolean; issues?: { sourceId?: string; segmentStart?: number; code: string; rowIndex?: number; proposedRow?: unknown; expectedSpanIds?: string[]; fields?: unknown }[] } }
type View = { job: Job | null; history: { jobId: string; productName: string; status: string }[]; crawls: { jobId: string; pageCount: number; createdAt: string; targetUrl?: string; complete?: boolean }[] }
const locations: Record<string,string> = { HEADER: '상단', FOOTER: '하단', SIDEBAR: '측면', CONTENT: '본문·탭', UNKNOWN: '미분류' }
const verification: Record<string,string> = { UNVERIFIED:'근거 미확인 · 사용자 판단 필요', DOCUMENT_ONLY:'문서 근거 확인 · 화면 연결 미확인', SCREEN_OBSERVED:'화면에서 발견', MATCH_PROPOSED:'문서·화면 연결 제안', INCOMPLETE:'화면 확인 불완전' }
// 서버가 모든 초안에 붙이는 안내. 경고가 아니므로 화면에서는 제목 옆 ? 로 옮긴다
const GENERIC_WARNING='메뉴·문서 연결과 메뉴 설명은 사용자 검토가 필요한 제안입니다. 클릭 확인은 기능의 합격 판정이 아닙니다.'
type MenuBranch={title:string;children:MenuBranch[]}
function observedBranches(paths:string[][]){const roots:MenuBranch[]=[];for(const path of paths){let level=roots;for(const title of path){let item=level.find(node=>node.title===title);if(!item){item={title,children:[]};level.push(item)}level=item.children}}return roots}
function renderBranches(nodes:MenuBranch[]){return <ul>{nodes.map(node=><li key={node.title}>{node.title}{node.children.length>0&&renderBranches(node.children)}</li>)}</ul>}

export function FunctionalMenuPanel({ submissionId, memberId, ready, active = true }: { submissionId: string; memberId: string; ready: boolean; active?: boolean }) {
  const base = `/api/submissions/${submissionId}/functional-menu`
  const [view, setView] = useState<View>({ job:null, history:[], crawls:[] })
  const [selected, setSelected] = useState(''), [crawl, setCrawl] = useState(''), [product, setProduct] = useState('')
  const [rows, setRows] = useState<Row[]>([]), [dirty, setDirty] = useState(false), [busy, setBusy] = useState(false), [error, setError] = useState('')
  const [prompt, setPrompt] = useState(''), [external, setExternal] = useState(''), [source, setSource] = useState<Source | null>(null), [image, setImage] = useState('')
  const [notice, setNotice] = useState(''), [loadFailed, setLoadFailed] = useState(false)
  const promptArea = useRef<HTMLTextAreaElement>(null)
  const modal = useRef<HTMLDialogElement>(null)
  const job = view.job, running = job?.status === 'GENERATING'
  const needsPlacement = (row: Row) => !!job?.webStructure && row.menuPath.length === 0
  const includedCount = rows.filter(row=>row.included).length
  const canIncludeCount = rows.filter(row=>!row.included&&!needsPlacement(row)).length
  const placementCount = rows.filter(needsPlacement).length
  const includeAll = () => {
    setRows(current=>current.map(row=>needsPlacement(row)||row.included?row:{...row,included:true}))
    setDirty(true)
  }
  const request = useCallback(async (url: string, options?: RequestInit) => {
    const response = await fetch(url, { ...options, headers: { 'X-Member-Id': memberId, ...(options?.body ? {'Content-Type':'application/json'} : {}) } })
    let body
    try { body = await response.json() } catch { throw new Error('서비스에 다시 연결하고 있습니다. 잠시 후 다시 시도해 주세요.') }
    if (!response.ok) throw new Error(body.message || '통합 메뉴트리 요청을 처리하지 못했습니다.')
    return body
  }, [memberId])
  const apply = (next: View) => { setView(next); setRows(next.job?.output?.rows || []); setDirty(false) }
  const refresh = useCallback(async (signal?: AbortSignal) => {
    const next = await request(`${base}${selected ? `?job=${selected}` : ''}`, { signal }) as View
    if (!signal?.aborted) { setLoadFailed(false); setView(current => dirty ? {...current, history:next.history, crawls:next.crawls} : next); if (!dirty) setRows(next.job?.output?.rows || []) }
  }, [request, base, selected, dirty])
  useEffect(() => { if (!ready || !active) return; const controller = new AbortController(); void refresh(controller.signal).catch(failure => { if (!controller.signal.aborted) { setError(String(failure.message)); setLoadFailed(true) } }); return () => controller.abort() }, [ready, refresh, active])
  useEffect(() => { if (!running) return; const timer = window.setInterval(() => { void refresh().catch(failure => { setError(failure.message); setLoadFailed(true) }) }, 3000); return () => window.clearInterval(timer) }, [running, refresh])
  useEffect(() => () => { if (image) URL.revokeObjectURL(image) }, [image])
  // 불러오기 실패일 때만 오류 옆에 '다시 시도'를 둔다(저장 실패는 다시 불러오기로 풀리지 않는다)
  const retry = () => void action(async () => { try { await refresh() } catch (failure) { setLoadFailed(true); throw failure } })
  const action = async (work: () => Promise<void>) => { setBusy(true); setError(''); setLoadFailed(false); try { await work() } catch (failure) { setError(failure instanceof Error ? failure.message : '요청 실패') } finally { setBusy(false) } }
  const makePrompt = async (jobId: string) => { setPrompt(''); setNotice(''); const result=await request(`${base}/${jobId}/prompt`,{method:'POST'}); if(result.instructionVersion!=='self-llm-v4')throw new Error('공통 지침 버전이 다릅니다. 화면과 서비스를 최신 버전으로 갱신하세요.'); setPrompt(result.prompt) }
  const start = async (mode: string) => { const next = await request(base,{method:'POST',body:JSON.stringify({ productName:product, crawlJobId:crawl || view.crawls[0]?.jobId, mode })}); setSelected(next.job.jobId); apply(next); setPrompt(''); setExternal(''); setNotice(''); if(mode==='EXTERNAL')await makePrompt(next.job.jobId) }
  const copyPrompt = async () => { try { await navigator.clipboard.writeText(prompt); setNotice('제품별 프롬프트 전체를 복사했습니다. 공통 지침을 등록한 LLM에 붙여넣으세요.') } catch { promptArea.current?.focus(); promptArea.current?.select(); setNotice('자동 복사를 사용할 수 없어 전체 내용을 선택했습니다. Ctrl+C로 복사하세요.') } }
  const savePrompt = () => { const url=URL.createObjectURL(new Blob([prompt],{type:'text/plain;charset=utf-8'})); const link=document.createElement('a');link.href=url;link.download=`menu-tree-${job?.jobId || 'request'}.txt`;link.click();window.setTimeout(()=>URL.revokeObjectURL(url),1000) }
  const save = async (approve: boolean) => { if (!job) return; apply(await request(`${base}/${job.jobId}/${approve ? 'approval' : 'draft'}`,{method:'PUT',body:JSON.stringify({revision:job.revision,rows})})) }
  const update = (index: number, values: Partial<Row>) => { setRows(current => current.map((row,i) => i===index ? {...row,...values} : row)); setDirty(true) }
  const pathChange = (index: number, depth: number, value: string) => { const path = [0,1,2].map(i => rows[index].menuPath[i] || ''); path[depth]=value; while(path.length && !path.at(-1)) path.pop(); update(index,{menuPath:path}) }
  const download = async (draft: boolean) => { if (!job) return; const response = await fetch(`${base}/${job.jobId}/download?draft=${draft}`,{headers:{'X-Member-Id':memberId}}); if(!response.ok){const body=await response.json();throw new Error(body.message)} const url=URL.createObjectURL(await response.blob()); const anchor=document.createElement('a');anchor.href=url;anchor.download=`${job.productName}-메뉴트리${draft?'-초안':''}.xlsx`;anchor.click();window.setTimeout(()=>URL.revokeObjectURL(url),1000) }
  const showEvidence = async (id: string) => { if (!job) return; const evidence=await request(`${base}/${job.jobId}/evidence?sourceId=${encodeURIComponent(id)}`);setSource(evidence);setImage('');modal.current?.showModal(); if(evidence.pageIndex!==undefined){const response=await fetch(`/api/submissions/${submissionId}/playwright-crawls/${job.crawlJobId}/pages/${evidence.pageIndex}/screenshot`,{headers:{'X-Member-Id':memberId}});if(response.ok)setImage(URL.createObjectURL(await response.blob()))} }
  if (!ready) return null
  const statusLabel=(status:string)=>({DRAFT:'초안',APPROVED:'승인됨',GENERATING:'생성 중',FAILED:'실패',CANCELED:'중단'} as Record<string,string>)[status]||status
  // 서버가 모든 행에 붙이는 같은 안내는 화면에서 빼고, 같은 메모는 한 번만 보인다(저장·Excel 에는 그대로 남는다)
  const notesOf=(row:Row)=>[...new Set(row.reviewNotes)].filter(note=>!note.startsWith('근거 번호·원문은 서버에서 복원했습니다')&&!(needsPlacement(row)&&note.startsWith('웹 메뉴에서 위치를 확인하지 못해')))
  const unverified=rows.filter(row=>row.evidenceStatus==='UNVERIFIED')
  const coverage=job?.output?.coverageReport
  return <section className="functional-menu-panel" aria-label="통합 메뉴트리 작성">
    <h2>1. 메뉴트리 만들기 <HelpTip>02 화면 수집 결과와 기능리스트·매뉴얼로 내 LLM에 줄 프롬프트를 만들고, LLM이 준 JSON 응답을 가져옵니다. 자료는 자동으로 외부에 보내지 않습니다. Excel에는 제품명이 1depth, 분류가 2~4depth, 기능이 5depth로 나갑니다.</HelpTip></h2>
    <p className="menu-rules"><a className="quiet-button" href="/downloads/menu-tree-common-rules.md" download>공통 작성 규칙 받기</a>
      <HelpTip label="공통 작성 규칙 도움말"><strong>처음 한 번만 하면 됩니다.</strong>
        <ol><li>이 파일(menu-tree-common-rules.md, 규칙 버전 self-llm-v4)을 받습니다.</li>
          <li>쓰려는 LLM(ChatGPT·Claude·사내 LLM 등)의 프로젝트 지침·사용자 지정 지침·시스템 프롬프트에 내용을 붙여 넣거나 파일로 첨부합니다.</li>
          <li>그다음부터는 제품마다 아래 <b>프롬프트 만들기</b>로 만든 프롬프트만 그 LLM에 붙여 넣고, 돌아온 JSON을 2단계의 <b>LLM JSON 응답</b>에 붙여 넣습니다.</li></ol>
        규칙에는 응답 JSON 형식, depth 규칙(1depth 제품명 · 2~4depth 실제 웹 메뉴 · 5depth 기능), 기능을 나누는 기준(조회·등록·수정·삭제는 각각 한 행), 화면 위치를 못 찾은 기능을 남기는 방법이 들어 있습니다.
        LLM은 근거 번호(E0001 등)만 고르고 원문 인용은 프로그램이 복원하므로, 원문을 옮겨 쓰지 않아도 됩니다. 화면 이미지는 보내지 않습니다.
        예전 v1 규칙을 등록해 두었다면 이 파일로 바꾸세요. 버전이 다르면 LLM이 갱신을 요청합니다.</HelpTip></p>
    <div className="playwright-grid"><label>제품명<input value={product} maxLength={120} placeholder="예: 업무노트 v1.0" onChange={event=>setProduct(event.target.value)} disabled={busy||running} /></label>
      <label>사용할 화면 수집<select value={crawl || view.crawls[0]?.jobId || ''} disabled={busy||running} onChange={event=>setCrawl(event.target.value)}>
        {!view.crawls.length && <option value="">사용할 02 화면 수집이 없습니다</option>}{view.crawls.map(item=><option key={item.jobId} value={item.jobId}>{item.targetUrl} · {new Date(item.createdAt).toLocaleString()} · {item.pageCount}개 화면{item.complete===false?' · 미완료':''}</option>)}
      </select></label></div>
    <div className="dialog-actions"><button type="button" className="primary-button" disabled={busy||running||dirty||!product.trim()||!view.crawls.length} onClick={()=>void action(()=>start('EXTERNAL'))}>프롬프트 만들기</button></div>
    {error&&<p className="error-copy" role="alert">{error}{loadFailed&&<button type="button" className="text-button retry-button" onClick={retry}>다시 시도</button>}</p>}
    {notice&&<p role="status">{notice}</p>}
    {job&&<>
      <h2>2. 검토·승인 <HelpTip>메뉴·문서 연결과 메뉴 설명은 검토가 필요한 제안입니다. 화면에서 메뉴를 눌러 본 것은 기능 합격 판정이 아닙니다. 포함할 기능을 고르고 승인하면 04 TC 생성에 쓰입니다.</HelpTip></h2>
      {view.history.length>1&&<label>작성 이력<select value={selected||job.jobId} disabled={busy||dirty} onChange={event=>{setSelected(event.target.value);setPrompt('');setExternal('')}}>{view.history.map(item=><option key={item.jobId} value={item.jobId}>{item.productName} · {statusLabel(item.status)} · {item.jobId.slice(0,8)}</option>)}</select></label>}
      <p role="status" className="menu-job-status"><strong>{job.productName}</strong> · {statusLabel(job.status)}{running&&` · ${job.progress?.completed||0}/${job.progress?.total||job.sources.length}개 근거 분석`}</p>
      {job.stale&&<p className="error-copy">문서가 바뀌었습니다. 다시 만들어 주세요.</p>}
      {job.newerCrawlAvailable&&<p className="functional-menu-warning">더 최근 화면 수집이 있습니다. 이 초안은 이전 수집 결과 기준입니다.</p>}
      {job.generationMode==='MOCK'&&<p className="error-copy">개발용 모의 결과라 승인할 수 없습니다.</p>}
      {job.errorCode&&<p className="error-copy">생성 오류: {job.errorCode}. 근거 자료는 남아 있어 프롬프트로 이어갈 수 있습니다.</p>}
      {job.output?.completionStatus==='PARTIAL'&&<p className="functional-menu-warning">부분 초안입니다. 아래 진단의 빠진 구간을 보완해야 승인할 수 있습니다.</p>}
      {!!job.output?.issues?.length&&<details><summary>미확인 구간·검증 진단 ({job.output.issueCount || job.output.issues.length}건)</summary>
        {job.output.issues.map((issue,index)=><article key={index}><p>{issue.code} · {issue.sourceId || '생성 행'}{issue.segmentStart!==undefined&&` · 구간 내 위치 ${issue.segmentStart}`}{issue.rowIndex!==undefined&&` · ${issue.rowIndex+1}행`}</p>
          {issue.sourceId&&<button type="button" className="text-button" onClick={()=>void action(()=>showEvidence(issue.sourceId!))}>입력 근거 보기</button>}
          {issue.proposedRow!==undefined&&<pre>{JSON.stringify({검증필드:issue.fields,허용근거ID:issue.expectedSpanIds,생성응답:issue.proposedRow},null,2)}</pre>}</article>)}
        {job.output.diagnosticsTruncated&&<p>화면 진단은 최대 100건이며 전체 실패 건수는 위에 표시됩니다.</p>}</details>}
      {job.warnings?.filter(warning=>warning!==GENERIC_WARNING).map((warning,index)=><p className="functional-menu-warning" key={index}>{warning}</p>)}
      {coverage&&coverage.referencedDocumentSourceCount<coverage.documentSourceCount&&<details><summary>참조하지 않은 문서 구간 {coverage.documentSourceCount-coverage.referencedDocumentSourceCount}개</summary><p>{coverage.note}</p>{coverage.unreferencedDocumentSources.map(item=><button type="button" className="text-button" key={item.sourceId} onClick={()=>void action(()=>showEvidence(item.sourceId))}>{item.filename || item.role} · {item.sourceId}</button>)}</details>}
      {job.webStructure&&<details><summary>수집한 웹 메뉴 구조</summary>
        {renderBranches(observedBranches(job.webStructure.nodes.map(node=>node.path)))}</details>}
      {running&&<button type="button" disabled={busy} onClick={()=>void action(async()=>apply(await request(`${base}/${job.jobId}/cancel`,{method:'POST'})))}>생성 중단</button>}
      {!running&&job.generationMode!=='UPLOADED'&&<details open={(job.generationMode==='EXTERNAL'&&job.status!=='APPROVED')||!!prompt}><summary>프롬프트·LLM 응답</summary>
        <button type="button" disabled={busy||dirty} onClick={()=>void action(()=>makePrompt(job.jobId))}>프롬프트 다시 만들기</button>
        {prompt&&<><small>{prompt.length.toLocaleString()}자 · 줄이지 않은 전체입니다.</small><textarea ref={promptArea} readOnly rows={10} value={prompt} aria-label="제품별 메뉴트리 프롬프트"/><button type="button" onClick={()=>void copyPrompt()}>복사</button><button type="button" onClick={savePrompt}>TXT로 받기</button></>}
        <label>LLM JSON 응답<textarea rows={5} value={external} onChange={event=>setExternal(event.target.value)} placeholder={'{"requestId":"요청 ID","rows":[...]}'} /></label>
        <button type="button" disabled={busy||dirty||!external.trim()} onClick={()=>void action(async()=>{const text=external.trim().replace(/^```(?:json)?\s*/i,'').replace(/\s*```$/,''); const parsed=JSON.parse(text);if(!Array.isArray(parsed.rows)||!parsed.rows.length)throw new Error('rows 배열에 기능 행이 포함된 JSON 응답을 붙여넣으세요.');const next=await request(`${base}/${job.jobId}/import`,{method:'POST',body:JSON.stringify({revision:job.revision,rows:parsed.rows,requestId:parsed.requestId})});apply(next);const count=next.job.output.rows.filter((row:Row)=>row.evidenceStatus==='UNVERIFIED').length;setNotice(count?`가져왔습니다. 근거 미확인 ${count}개는 직접 확인하세요.`:'가져왔습니다.')})}>응답 가져오기</button></details>}
      {rows.length>0&&<><div className="menu-selection-toolbar" role="group" aria-label="메뉴트리 포함 선택">
          <div><strong>포함 {includedCount}개</strong><span>전체 {rows.length}개{rows.some(row=>row.rowType==='MENU_OBSERVATION')&&` · 메뉴 구조 ${rows.filter(row=>row.rowType==='MENU_OBSERVATION').length}개`}</span></div>
          <button type="button" className="quiet-button" disabled={busy||running||!canIncludeCount} aria-describedby="menu-include-all-note" onClick={includeAll}>{canIncludeCount?`전체 포함 (+${canIncludeCount})`:'전체 포함'}</button>
          {!canIncludeCount&&<span id="menu-include-all-note" className="menu-include-note">{placementCount?'배치 필요 행을 빼고 모두 포함됨':'모두 포함됨'}</span>}
          {placementCount>0&&<span className="menu-placement-count">메뉴 배치 필요 {placementCount}개 · 2depth 칸에서 웹 메뉴 위치를 고르면 포함할 수 있습니다</span>}
          {dirty&&<span className="menu-selection-dirty" role="status">저장하지 않은 변경</span>}
        </div>
        {unverified.length>0&&<details open><summary>근거 미확인 {unverified.length}개 기능 · 포함 여부를 직접 판단하세요</summary>
          {unverified.map(row=><article key={row.rowId}><strong>{row.functionName}</strong>{row.validationIssues?.map((issue,i)=><p key={i}>{issue.message} {issue.sourceId&&`근거 ID: ${issue.sourceId}`} {issue.quote&&`인용: ${issue.quote}`}</p>)}</article>)}</details>}
        <div className="functional-menu-table-wrap"><table className="functional-menu-table"><thead><tr><th>포함</th><th>1depth</th><th>2depth</th><th>3depth</th><th>4depth</th><th>5depth 기능</th><th>메뉴 설명</th><th>위치·근거</th></tr></thead>
          <tbody>{rows.map((row,index)=><tr key={row.rowId} className={row.included?'is-included':'is-excluded'}><td className="menu-inclusion-cell"><label><input type="checkbox" aria-label={`${index+1}행 ${row.functionName} 포함`} checked={row.included} disabled={busy||running||needsPlacement(row)} onChange={event=>update(index,{included:event.target.checked})}/><span>{needsPlacement(row)?'배치 필요':row.included?'포함':'미포함'}</span></label></td><td>{job.productName}</td>
            {job.webStructure&&row.placementStatus==='UNASSIGNED'?<td colSpan={3}><select aria-label={`${index+1}행 웹 메뉴 배치`} disabled={busy||running} value={JSON.stringify(row.menuPath)} onChange={event=>{const path=JSON.parse(event.target.value);update(index,{menuPath:path,included:path.length>0})}}>
              <option value="[]">웹 위치 미확인 · 문서 검토 항목</option>{job.authentication?.required&&job.authentication.loginUrl&&(/(?:로그인|login)(?:\s*기능)?$/i.test(row.functionName)||row.featureType==='로그인')&&<option value={JSON.stringify(['로그인 화면'])}>로그인 화면 · {job.authentication.loginUrl}</option>}{job.webStructure.nodes.filter(node=>node.path.length<=3).map(node=><option key={JSON.stringify(node.path)} value={JSON.stringify(node.path)}>{node.path.join(' / ')}</option>)}</select></td>:
              [0,1,2].map(depth=><td key={depth}><input aria-label={`${index+1}행 ${depth+2}depth`} value={row.menuPath[depth]||''} placeholder="-" maxLength={120} disabled={busy||running||!!job.webStructure} onChange={event=>pathChange(index,depth,event.target.value)}/></td>)}
            <td><input aria-label={`${index+1}행 기능명`} value={row.rowType==='MENU_OBSERVATION'?'':row.functionName} placeholder={row.rowType==='MENU_OBSERVATION'?'메뉴 구조 항목':''} maxLength={160} disabled={busy||running||row.rowType==='MENU_OBSERVATION'} onChange={event=>update(index,{functionName:event.target.value})}/><button type="button" disabled={busy||running||row.rowType==='MENU_OBSERVATION'} onClick={()=>{setRows(current=>[...current.slice(0,index+1),{...row,rowId:crypto.randomUUID(),originRowId:row.originRowId||row.rowId},...current.slice(index+1)]);setDirty(true)}}>기능 분리</button></td>
            <td><textarea aria-label={`${index+1}행 메뉴 설명`} rows={3} value={row.menuDescription} maxLength={600} disabled={busy||running} onChange={event=>update(index,{menuDescription:event.target.value})}/></td>
            <td><select value={row.location} disabled={busy||running} onChange={event=>update(index,{location:event.target.value})}>{Object.entries(locations).map(([key,label])=><option key={key} value={key}>{label}</option>)}</select>
              {row.verificationStatus!=='USER_UPLOADED'&&<small>{verification[row.verificationStatus]||row.verificationStatus}</small>}{row.placementStatus==='AUTHENTICATION_ROUTE'&&<small>로그인 화면 · {row.targetUrl}</small>}{row.evidenceStatus==='UNVERIFIED'&&<small>⚠ 근거 미확인</small>}
              {row.placementReview&&<details><summary>{row.placementReview.method==='EXACT_PATH_DOCUMENT_REFERENCE'?'자동 배치 · 검토 필요':'배치 판단 근거'}</summary><small>{row.placementReview.reason}</small>{row.placementReview.proposedMenuPath.length>0&&<small>가져온 경로: {row.placementReview.proposedMenuPath.join(' / ')}</small>}</details>}
              {row.evidence.map((ref,i)=><button type="button" className="text-button" key={i} disabled={busy||!job.sources.some(source=>source.id===ref.sourceId)} onClick={()=>void action(()=>showEvidence(ref.sourceId))} title={ref.quote.slice(0,300)}>근거 {i+1}</button>)}
              {notesOf(row).map((note,i)=><small key={i}>{note}</small>)}</td></tr>)}</tbody></table></div>
        <div className="dialog-actions"><button type="button" disabled={busy||running||job.stale||!dirty} onClick={()=>void action(()=>save(false))}>저장</button>
          <button type="button" className="primary-button" disabled={busy||running||job.stale||job.generationMode==='MOCK'||job.output?.completionStatus==='PARTIAL'} onClick={()=>void action(()=>save(true))}>포함한 기능 승인</button>
          <button type="button" disabled={busy||running||dirty||job.stale||!['DRAFT','APPROVED'].includes(job.status)} onClick={()=>void action(()=>download(job.status!=='APPROVED'))}>{job.status==='APPROVED'?'Excel 받기':'초안 Excel 받기'}</button>
          {dirty&&<button type="button" onClick={()=>{setDirty(false);setRows(job.output?.rows||[])}}>편집 취소</button>}</div>
      </>}
    </>}
    <dialog ref={modal} className="crawl-preview"><h3>근거 원문</h3><button type="button" onClick={()=>modal.current?.close()}>닫기</button>{source&&<><p>{source.kind} · {source.filename||source.id}</p><pre>{source.text}</pre></>}{image&&<img src={image} alt="기능 근거 화면"/>}</dialog>
  </section>
}
