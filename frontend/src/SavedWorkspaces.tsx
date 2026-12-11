import { useRef, useState } from 'react'
import { apiFetch } from './apiFetch'

export type SavedWorkspace = { id:string; productId:number; name:string; lastPage:string; createdAt:string; updatedAt:string;
  documentCount:number; parsedDocumentCount:number; deliveryStatus:string; crawlCount:number; menuCount:number; tcSetCount:number; runCount:number }

// 시험 작업 = 한 제품 시험의 자료·수집·메뉴트리·TC·시험 이력 묶음. 화면은 이 이름 하나로 부른다.
// section: name = 왼쪽 위 이름 칸, actions = 진행 단계 아래 불러오기·새 시험 작업
export function SavedWorkspaces({section,memberId,workspace,name,onNameChange,onRename,onOpen,onNew,busy}:{section:'name'|'actions';memberId:string;workspace:SavedWorkspace|null;
  name:string;onNameChange:(name:string)=>void;onRename:()=>Promise<void>;onOpen:(id:string)=>Promise<void>;onNew:()=>void;busy:boolean}) {
  const dialog=useRef<HTMLDialogElement>(null)
  const [items,setItems]=useState<SavedWorkspace[]>([]),[offset,setOffset]=useState(0),[more,setMore]=useState(false)
  const [loading,setLoading]=useState(false),[error,setError]=useState(''),[search,setSearch]=useState('')
  const load=async(next:number,text=search)=>{setLoading(true);setError('');try{
    const query=new URLSearchParams({offset:String(next),limit:'20'});if(text.trim())query.set('search',text.trim())
    const response=await apiFetch(`/api/submissions/workspaces?${query}`,{headers:{'X-Member-Id':memberId}})
    const body=await response.json();setItems(body.workspaces);setMore(body.hasMore);setOffset(next)
  }catch(e){setError(e instanceof Error?e.message:'시험 작업 목록을 불러오지 못했습니다.')}finally{setLoading(false)}}
  const open=async(id:string)=>{setError('');try{await onOpen(id);dialog.current?.close()}catch(e){setError(e instanceof Error?e.message:'시험 작업을 불러오지 못했습니다.')}}
  const renamed=!!workspace&&!!name.trim()&&name.trim()!==workspace.name
  if(section==='name')return <section className="saved-workspace" aria-label="시험 작업 이름">
    <label><span>이름</span><input aria-label="시험 작업 이름" value={name} maxLength={120} disabled={busy} onChange={e=>onNameChange(e.target.value)} placeholder={workspace?'':'예: NeoFlow Server 1.0.3'} /></label>
    {workspace?<button type="button" className="quiet-button" disabled={busy||!renamed} onClick={()=>void onRename()}>이름 저장</button>
      :<small>첫 자료를 등록하면 이 이름으로 저장됩니다. 비워 두면 자동으로 이름을 붙입니다.</small>}
  </section>
  return <section className="saved-workspace saved-workspace-actions" aria-label="시험 작업 불러오기">
      <button type="button" className="quiet-button" disabled={busy} onClick={()=>{setItems([]);setError('');dialog.current?.showModal();void load(0)}}>시험 작업 불러오기</button>
      <button type="button" className="quiet-button" disabled={busy||!workspace} onClick={onNew}>＋ 새 시험 작업</button>
    <dialog ref={dialog} className="saved-workspace-dialog" aria-labelledby="saved-workspace-title">
      <div className="section-heading"><h2 id="saved-workspace-title">시험 작업 불러오기</h2><button type="button" className="quiet-button" onClick={()=>dialog.current?.close()}>닫기</button></div>
      <form className="saved-workspace-search" role="search" onSubmit={e=>{e.preventDefault();void load(0)}}>
        <input aria-label="시험 작업 검색" value={search} maxLength={120} onChange={e=>setSearch(e.target.value)} placeholder="이름 또는 작업 ID 앞자리로 찾기" />
        <button type="submit" className="quiet-button" disabled={loading||busy}>찾기</button>
        {search&&<button type="button" className="text-button" disabled={loading||busy} onClick={()=>{setSearch('');void load(0,'')}}>전체 보기</button>}
      </form>
      <p>최근에 만든 작업부터 표시합니다. 불러오면 저장된 자료·수집·메뉴트리·TC·시험 이력을 이어서 씁니다.</p>
      {error&&<p role="alert" className="error-copy">{error}</p>}
      {(loading||busy)&&<p role="status"><span className="spinner" /> 불러오는 중…</p>}
      {!loading&&!items.length&&!error&&<p>{search.trim()?'찾는 시험 작업이 없습니다.':'저장된 시험 작업이 없습니다.'}</p>}
      <div className="saved-workspace-list">{items.map(item=><article key={item.id} aria-current={workspace?.id===item.id?'true':undefined}>
        <div><strong>{item.name}</strong><small>{new Date(item.createdAt).toLocaleString('ko-KR')} · ID {item.id.slice(0,8)}</small>
          <p>자료 {item.parsedDocumentCount}/{item.documentCount} · 수집 {item.crawlCount} · 메뉴트리 {item.menuCount} · TC 세트 {item.tcSetCount} · 시험 이력 {item.runCount}</p></div>
        <button type="button" className="primary-button" aria-label={`${item.name} 불러오기`} disabled={busy||loading||workspace?.id===item.id} onClick={()=>void open(item.id)}>{workspace?.id===item.id?'열려 있음':'불러오기'}</button>
      </article>)}</div>
      <div className="tc-pagination"><button type="button" className="quiet-button" disabled={loading||busy||offset===0} onClick={()=>void load(offset-20)}>이전</button><span>{offset/20+1}쪽</span><button type="button" className="quiet-button" disabled={loading||busy||!more} onClick={()=>void load(offset+20)}>다음</button></div>
      <small>저장하지 않은 편집 내용·파일 선택은 복원되지 않습니다. 표시 개수는 저장 이력이며 승인·실행 준비 완료를 뜻하지 않습니다.</small>
    </dialog>
  </section>
}
