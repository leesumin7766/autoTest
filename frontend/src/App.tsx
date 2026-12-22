import { RegressionPanel } from './RegressionPanel'
import { apiFetch as fetch } from './apiFetch'
import { ExecutorStatus } from './ExecutorStatus'
import { Wordmark } from './Wordmark'
import { useCallback, useEffect, useRef, useState } from 'react'
import { SavedWorkspaces, type SavedWorkspace } from './SavedWorkspaces'
import './App.css'
import './workspace.css'
import { Tabs, TabsContent, TabsList, TabsTrigger } from './components/ui/tabs'
import { PlaywrightSetupPanel } from './PlaywrightSetupPanel'
import { FunctionalMenuPanel } from './FunctionalMenuPanel'
import { MenuTcPanel } from './MenuTcPanel'
import { TestExecutionPanel } from './TestExecutionPanel'
import { ExecutionReviewPanel } from './ExecutionReviewPanel'
import { ManualReviewPanel } from './ManualReviewPanel'
import { ProductKnowledgePanel } from './ProductKnowledgePanel'
import { PreflightWarningDetails, type PreflightDiagnostics, type PreflightWarning } from './PreflightWarningDetails'

type Role = 'CONSULTATION' | 'AGREEMENT' | 'FUNCTION_LIST' | 'MANUAL' | 'PRODUCT_INFO' | 'PRODUCT_DESCRIPTION'
type UploadState = 'idle' | 'uploading' | 'success' | 'error'
type UnresolvedFile = { file: File; reason: string }
type SubmissionStatus = 'UPLOADED' | 'PARSED' | 'FAILED'

type DocumentResult = {
  fileId: string
  role: Role
  fileType: string
  format: string
  originalFilename: string
  storedPath: string
  extractedText: string
  status: SubmissionStatus
  failureReason: string | null
  aiDelivery?: AiDeliveryResult
}

type AiDeliveryResult = {
  status: 'NOT_READY' | 'PENDING' | 'DELIVERED' | 'FAILED' | 'BLOCKED'
  attempts: number
  lastError: string | null
  deliveredAt: string | null
  updatedAt: string | null
  retryable: boolean
  preflight: PreflightResult | null
}

type PreflightResult = {
  decision: 'BLOCKED' | 'READY_WITH_WARNINGS' | 'READY'
  warnings: PreflightWarning[]
  diagnostics?: PreflightDiagnostics
  generationGate?: { allowed: boolean; reasons: { code: string; role: Role | null; message: string }[] }
}

type SubmissionResponse = {
  submissionId: string
  status: SubmissionStatus
  failureReason: string | null
  documents: DocumentResult[]
  aiDelivery: AiDeliveryResult
}

const roles: { id: Role; title: string; number: string; description: string; required: boolean }[] = [
  { id: 'CONSULTATION', title: '상담서', number: '01', description: '상담 내용과 요구 사항', required: false },
  { id: 'AGREEMENT', title: '시험합의서', number: '02', description: '시험 범위와 합의 기준', required: false },
  { id: 'FUNCTION_LIST', title: '기능리스트', number: '03', description: '제품 기능과 요구사항', required: false },
  { id: 'MANUAL', title: '사용자 매뉴얼', number: '04', description: '사용 절차와 제품 안내', required: false },
  { id: 'PRODUCT_INFO', title: '제품 정보 기재사항', number: '05', description: '제품 정보 기재 내용', required: false },
  { id: 'PRODUCT_DESCRIPTION', title: '제품설명서', number: '06', description: '제품 기능과 사용 방법', required: false },
]

const acceptedFiles = '.pdf,.xls,.xlsx,.hwp,.hwpx,.doc,.docx,.txt'
// 문서 검증(Jev)에 함께 보내는 종류. 검증이 시작되면 이 종류의 파일은 더하거나 지울 수 없다(서버와 같은 규칙)
const coreRoles: Role[] = ['AGREEMENT', 'FUNCTION_LIST', 'MANUAL']
const maxFileBytes = 100 * 1024 * 1024

// 파일명 키워드 규칙. 위에서부터 먼저 맞는 규칙의 종류로 추정한다.
const roleKeywords: { role: Role; keywords: string[] }[] = [
  { role: 'PRODUCT_DESCRIPTION', keywords: ['제품설명서', '제품 설명서'] },
  { role: 'PRODUCT_INFO', keywords: ['기재사항', '제품정보', '제품 정보'] },
  { role: 'CONSULTATION', keywords: ['상담'] },
  { role: 'AGREEMENT', keywords: ['합의서'] },
  { role: 'FUNCTION_LIST', keywords: ['기능리스트', '기능 리스트', '기능목록', '기능 목록', '기능명세'] },
  { role: 'MANUAL', keywords: ['매뉴얼', '메뉴얼', 'manual', '취급설명서', '사용자설명서', '사용설명서'] },
]

const guessRole = (filename: string): Role | null => {
  const name = filename.toLowerCase()
  return roleKeywords.find(({ keywords }) => keywords.some((keyword) => name.includes(keyword.toLowerCase())))?.role ?? null
}

const fileProblem = (file: File): string => {
  if (!acceptedFiles.split(',').some((extension) => file.name.toLowerCase().endsWith(extension))) {
    return '허용되지 않은 파일 형식입니다. PDF, Excel, HWP, Word, TXT만 업로드 가능합니다.'
  }
  if (file.size > maxFileBytes) return '파일당 최대 100 MB까지 업로드할 수 있습니다.'
  return ''
}

const upcomingPages = [
  { id: 'tc-generate', title: 'TC 생성', step: '04', description: '승인된 메뉴트리와 문서 근거로 테스트케이스 초안을 생성하고, 검토·수정 및 자동·수동 시험 구분 후 승인합니다.' },
  { id: 'execution', title: '시험 실행', step: '05', description: '승인된 테스트케이스를 실행하고 실제 결과와 화면·API 증거를 기록합니다.' },
  { id: 'manual-review', title: '매뉴얼 검토', step: '06', description: '등록된 사용자 매뉴얼·제품설명서의 오탈자와 지원 종료 SW 표기를 참고 자료와 대조해 검토합니다.' },
  { id: 'defects', title: '결함 검토', step: '07', description: '결함 후보와 재현 근거를 검토하고 확정·기각·추가 시험을 기록합니다.' },
  { id: 'reports', title: '리포트·재시험', step: '08', description: '결함리포트(업체 응답 포함)로 결함 대장을 만들고, 패치 문서가 오면 결함 수정 여부와 새 결함 후보를 대조합니다.' },
]

const workflowPages = [
  { id: 'documents', title: '자료 등록', step: '01' },
  { id: 'crawl', title: '화면 수집', step: '02' },
  { id: 'menu', title: '메뉴트리', step: '03' },
  ...upcomingPages,
]

// 업무 허브가 여는 링크: /?member=<회원>&workspace=<작업>&page=<단계>. 한 번 읽고 주소창에서 지운다.
type HubLink={member:string,workspace:string,page:string}
const hubLink=((): HubLink|null=>{
  try{
    const query=new URLSearchParams(window.location.search)
    if(!query.has('workspace'))return null
    window.history.replaceState(window.history.state,'',window.location.pathname+window.location.hash)
    const link={member:query.get('member')??'',workspace:query.get('workspace')??'',page:query.get('page')??''}
    return /^[1-9]\d{0,17}$/.test(link.member)&&/^[0-9a-f-]{36}$/i.test(link.workspace)?link:null
  }catch{return null}
})()

// 회원은 로그인 세션에서 온다. 허브 링크의 회원이 로그인한 회원과 같을 때만 그 작업을 연다.
function App({ memberId, sessionControls }: { memberId: string; sessionControls: import('react').ReactNode }) {
  const [page, setPage] = useState('documents')
  const [visited, setVisited] = useState<Set<string>>(() => new Set(['documents']))
  const navigate = (next: string) => { setPage(next); setVisited(current => new Set([...current, next])) }
  const [productId, setProductId] = useState('1')
  const [submissionId, setSubmissionId] = useState('')
  const [lookupId,setLookupId]=useState('')
  const [workspace,setWorkspace]=useState<SavedWorkspace|null>(null)
  const [workspaceName,setWorkspaceName]=useState('새 시험 작업')
  const [restoring,setRestoring]=useState(false)
  const restoreRequest=useRef<AbortController|null>(null)
  const pendingHubLink=useRef<HubLink|null>(hubLink)
  const [generatedTc, setGeneratedTc] = useState<{ context: string; setId: string } | null>(null)
  const [fileSelectionGeneration, setFileSelectionGeneration] = useState(0)
  const [files, setFiles] = useState<Partial<Record<Role, File[]>>>({})
  const [states, setStates] = useState<Partial<Record<Role, UploadState>>>({})
  // 한 종류에 파일이 여럿일 수 있다(사용자용·관리자용 매뉴얼 등). 업로드 순서대로 둔다
  const [documents, setDocuments] = useState<Partial<Record<Role, DocumentResult[]>>>({})
  const [errors, setErrors] = useState<Partial<Record<Role, string>>>({})
  const [busy, setBusy] = useState(false)
  const [notice, setNotice] = useState('')
  const [missingCoreRoles, setMissingCoreRoles] = useState<Role[]>([])
  const [pendingUploadRoles, setPendingUploadRoles] = useState<Role[]>([])
  const [unresolvedFiles, setUnresolvedFiles] = useState<UnresolvedFile[]>([])
  const [dragging, setDragging] = useState(false)
  const missingDocumentsDialog = useRef<HTMLDialogElement>(null)
  const [aiDelivery, setAiDelivery] = useState<AiDeliveryResult>({
    status: 'NOT_READY', attempts: 0, lastError: null, deliveredAt: null, updatedAt: null, retryable: false, preflight: null,
  })

  useEffect(() => {
    if (!submissionId || aiDelivery.status !== 'PENDING') return
    const controller = new AbortController()
    const timer = window.setInterval(() => {
      void fetch(`/api/submissions/${submissionId}`, { signal: controller.signal })
        .then(async response => {
          if (response.ok) {
            const value = await response.json() as SubmissionResponse
            if (!controller.signal.aborted) setAiDelivery(value.aiDelivery)
          }
        }).catch(() => undefined)
    }, 3000)
    return () => { window.clearInterval(timer); controller.abort() }
  }, [submissionId, aiDelivery.status])

  const updateAiDelivery = (delivery?: AiDeliveryResult) => {
    if (delivery) setAiDelivery(delivery)
  }

  const updateDocument = (document: DocumentResult, replacedFileId?: string) => {
    setDocuments((current) => {
      const list = (current[document.role] ?? []).filter((item) => item.fileId !== document.fileId)
      const at = replacedFileId ? list.findIndex((item) => item.fileId === replacedFileId) : -1
      if (at >= 0) list[at] = document
      else list.push(document)
      return { ...current, [document.role]: list }
    })
    setStates((current) => ({ ...current, [document.role]: document.status === 'FAILED' ? 'error' : document.status === 'PARSED' ? 'success' : 'idle' }))
    setErrors((current) => ({ ...current, [document.role]: document.failureReason ?? '' }))
  }

  // 올리기만 하고 검증은 시작하지 않는다(deliver=false). 여러 파일을 다 올린 뒤 startVerification 으로 한 번 시작한다
  const sendFile = async (role: Role, file: File, activeSubmissionId: string, replaceFileId?: string): Promise<string> => {
    setStates((current) => ({ ...current, [role]: 'uploading' }))
    setErrors((current) => ({ ...current, [role]: '' }))

    const form = new FormData()
    form.append('file', file)
    form.append('role', role)
    form.append('deliver', 'false')

    let response: Response
    if (activeSubmissionId && replaceFileId) {
      response = await fetch(`/api/submissions/${activeSubmissionId}/documents/${replaceFileId}/replace`, {
        method: 'POST',
        headers: { 'X-Member-Id': memberId },
        body: form,
      })
    } else if (activeSubmissionId) {
      response = await fetch(`/api/submissions/${activeSubmissionId}/files`, {
        method: 'POST',
        headers: { 'X-Member-Id': memberId },
        body: form,
      })
    } else {
      form.append('productId', productId)
      form.append('workspaceName',workspaceName.trim())
      response = await fetch('/api/submissions', {
        method: 'POST',
        headers: { 'X-Member-Id': memberId },
        body: form,
      })
    }

    const responseBody = await response.text()
    if (!response.ok) throw new Error(responseBody || '문서 업로드에 실패했습니다.')

    const payload = JSON.parse(responseBody) as SubmissionResponse | DocumentResult
    if ('submissionId' in payload) {
      const createdSubmissionId = payload.submissionId
      setSubmissionId(createdSubmissionId)
      setLookupId(createdSubmissionId)
      updateAiDelivery(payload.aiDelivery)
      const result = payload.documents.find((document) => document.role === role)
      if (result) updateDocument(result)
      try { localStorage.setItem(`autotest:active-workspace:v1:${memberId}`,createdSubmissionId) } catch { /* Server data remains available from the list. */ }
      try {
        const metadata=await fetch(`/api/submissions/${createdSubmissionId}/workspace`,{headers:{'X-Member-Id':memberId}})
        setWorkspace(await metadata.json())
      } catch { setNotice('자료는 저장됐습니다. 저장 작업 목록을 새로 불러와 작업 정보를 확인하세요.') }
      return createdSubmissionId
    }

    updateDocument(payload, replaceFileId)
    updateAiDelivery(payload.aiDelivery)
    return activeSubmissionId
  }

  const startVerification = async (id: string) => {
    const response = await fetch(`/api/submissions/${id}/ai-delivery/retry`, { method: 'POST', headers: { 'X-Member-Id': memberId } })
    if (!response.ok) throw new Error('문서 검증을 시작하지 못했습니다.')
    updateAiDelivery(await response.json() as AiDeliveryResult)
  }

  const applyDocuments = (list: DocumentResult[]) => {
    const nextDocuments: Partial<Record<Role, DocumentResult[]>> = {}
    const nextStates: Partial<Record<Role, UploadState>> = {}
    const nextErrors: Partial<Record<Role, string>> = {}
    list.forEach((document) => {
      nextDocuments[document.role] = [...(nextDocuments[document.role] ?? []), document]
      const failed = nextDocuments[document.role]!.some((item) => item.status === 'FAILED')
      nextStates[document.role] = failed ? 'error' : document.status === 'PARSED' ? 'success' : 'idle'
      nextErrors[document.role] = nextDocuments[document.role]!.map((item) => item.failureReason ?? '').find(Boolean) ?? ''
    })
    setDocuments(nextDocuments)
    setStates(nextStates)
    setErrors(nextErrors)
  }

  const replaceOne = async (document: DocumentResult, file: File) => {
    const problem = fileProblem(file)
    if (problem) { setNotice(`${file.name}: ${problem}`); return }
    setBusy(true); setNotice('')
    try {
      await sendFile(document.role, file, submissionId, document.fileId)
      setNotice('파일을 교체했습니다. 다 바꾼 뒤 ‘문서 검증 시작’을 눌러 주세요.')
    } catch (error) {
      setStates((current) => ({ ...current, [document.role]: 'error' }))
      setErrors((current) => ({ ...current, [document.role]: error instanceof Error ? error.message : '파일을 교체하지 못했습니다.' }))
    } finally { setBusy(false) }
  }

  const deleteOne = async (document: DocumentResult) => {
    if (!window.confirm(`‘${document.originalFilename}’ 파일을 이 문서 세트에서 뺄까요?`)) return
    setBusy(true); setNotice('')
    try {
      const response = await fetch(`/api/submissions/${submissionId}/documents/${document.fileId}`, { method: 'DELETE', headers: { 'X-Member-Id': memberId } })
      const body = await response.text()
      if (!response.ok) throw new Error(body || '파일을 빼지 못했습니다.')
      const result = JSON.parse(body) as SubmissionResponse
      applyDocuments(result.documents)
      updateAiDelivery(result.aiDelivery)
    } catch (error) {
      setNotice(error instanceof Error ? error.message : '파일을 빼지 못했습니다.')
    } finally { setBusy(false) }
  }

  const stageFiles = (role: Role, picked: File[]) => {
    const problems: string[] = []
    const accepted = picked.filter((file) => { const problem = fileProblem(file); if (problem) problems.push(`${file.name}: ${problem}`); return !problem })
    if (accepted.length) {
      setFiles((current) => ({ ...current, [role]: [...(current[role] ?? []), ...accepted] }))
      setStates((current) => ({ ...current, [role]: 'idle' }))
      setErrors((current) => ({ ...current, [role]: '' }))
    }
    if (problems.length) setNotice(problems.join(' / '))
  }

  const unstage = (role: Role, index: number) =>
    setFiles((current) => ({ ...current, [role]: (current[role] ?? []).filter((_, position) => position !== index) }))

  // verify: 다 올린 뒤 문서 검증을 시작한다(일괄 업로드). 카드별 업로드는 올리기만 한다
  const uploadRoles = async (selectedRoles: Role[], verify: boolean) => {
    if (!productId.trim() || !memberId.trim() || !workspaceName.trim()) {
      setNotice('시험 작업 이름과 제품 ID를 입력해 주세요.')
      return
    }
    setBusy(true)
    setNotice('')
    let activeSubmissionId = submissionId
    let uploaded = 0
    for (const role of selectedRoles) {
      for (const file of files[role] ?? []) {
        try {
          activeSubmissionId = await sendFile(role, file, activeSubmissionId)
          setSubmissionId(activeSubmissionId)
          uploaded += 1
          setFiles((current) => ({ ...current, [role]: (current[role] ?? []).filter((item) => item !== file) }))
        } catch (error) {
          const message = error instanceof Error ? error.message : '문서 업로드에 실패했습니다.'
          setStates((current) => ({ ...current, [role]: 'error' }))
          setErrors((current) => ({ ...current, [role]: `${file.name}: ${message}` }))
          setNotice('일부 문서를 업로드하지 못했습니다. 오류가 있는 종류를 확인해 주세요.')
        }
      }
    }
    if (verify && uploaded && activeSubmissionId) {
      try { await startVerification(activeSubmissionId) } catch (error) { setNotice(error instanceof Error ? error.message : '문서 검증을 시작하지 못했습니다.') }
    }
    setBusy(false)
  }

  const requestUpload = (selectedRoles: Role[], verify: boolean) => {
    const rolesToUpload = selectedRoles.filter((role) => files[role]?.length)
    if (!rolesToUpload.length) return
    // 매뉴얼만 확인한다(기능리스트는 없어도 된다). 카드별 업로드는 검증을 시작하지 않으므로 묻지 않는다
    const missing = verify && !(documents.MANUAL ?? []).some((item) => item.status === 'PARSED') && !rolesToUpload.includes('MANUAL') ? ['MANUAL' as Role] : []
    if (missing.length) {
      setMissingCoreRoles(missing)
      setPendingUploadRoles(rolesToUpload)
      missingDocumentsDialog.current?.showModal()
      return
    }
    void uploadRoles(rolesToUpload, verify)
  }

  const continueUploadWithMissingDocuments = () => {
    const rolesToUpload = pendingUploadRoles
    setPendingUploadRoles([])
    missingDocumentsDialog.current?.close()
    void uploadRoles(rolesToUpload, true)
  }

  const restoreWorkspace = useCallback(async (id: string) => {
    if(!/^[a-z0-9-]{1,80}$/i.test(id))throw new Error('올바른 작업 ID를 입력해 주세요.')
    restoreRequest.current?.abort()
    const controller=new AbortController();restoreRequest.current=controller
    setBusy(true);setRestoring(true);setNotice('')
    try {
      const metadata=await fetch(`/api/submissions/${id}/workspace`,{headers:{'X-Member-Id':memberId},signal:controller.signal})
      const saved=await metadata.json() as SavedWorkspace
      const response = await fetch(`/api/submissions/${id}`,{headers:{'X-Member-Id':memberId},signal:controller.signal})
      const result = await response.json() as SubmissionResponse
      if(controller.signal.aborted)return
      applyDocuments(result.documents)
      setFiles({});setUnresolvedFiles([]);setFileSelectionGeneration(generation=>generation+1);setGeneratedTc(null)
      setSubmissionId(result.submissionId)
      setLookupId(result.submissionId)
      updateAiDelivery(result.aiDelivery)
      setWorkspace(saved);setWorkspaceName(saved.name);setProductId(String(saved.productId))
      const linkPage=pendingHubLink.current?.workspace===id?pendingHubLink.current.page:''
      const wanted=workflowPages.some(item=>item.id===linkPage)?linkPage:saved.lastPage
      const nextPage=workflowPages.some(item=>item.id===wanted)?wanted:'documents'
      setPage(nextPage);setVisited(new Set(['documents',nextPage]))
      try{localStorage.setItem(`autotest:active-workspace:v1:${memberId}`,id)}catch{ /* List still restores server data. */ }
      if(pendingHubLink.current?.workspace===id)pendingHubLink.current=null
      setNotice(`‘${saved.name}’ 작업을 불러왔습니다. 각 단계의 저장 이력을 이어서 사용할 수 있습니다.`)
    } catch (error) {
      if(!controller.signal.aborted)setNotice(error instanceof Error ? error.message : '작업을 불러오지 못했습니다.')
      if(!controller.signal.aborted&&pendingHubLink.current?.workspace===id)pendingHubLink.current=null
      throw error
    } finally {
      if(restoreRequest.current===controller){setBusy(false);setRestoring(false)}
    }
  },[memberId])

  // Remember only the ID locally; documents, artifacts and names remain server-side.
  useEffect(()=>{
    restoreRequest.current?.abort();setSubmissionId('');setLookupId('');setWorkspace(null);setWorkspaceName('새 시험 작업')
    setDocuments({});setStates({});setErrors({});setFiles({});setUnresolvedFiles([]);setGeneratedTc(null);setNotice('')
    setAiDelivery({status:'NOT_READY',attempts:0,lastError:null,deliveredAt:null,updatedAt:null,retryable:false,preflight:null})
    setPage('documents');setVisited(new Set(['documents']));setBusy(false);setRestoring(false)
    let id='';try{id=localStorage.getItem(`autotest:active-workspace:v1:${memberId}`)||''}catch{ /* Optional convenience. */ }
    if(pendingHubLink.current?.member===memberId)id=pendingHubLink.current.workspace
    if(id)void restoreWorkspace(id).catch(()=>{})
    return()=>restoreRequest.current?.abort()
  },[memberId,restoreWorkspace])

  useEffect(()=>{
    if(!workspace||workspace.id!==submissionId||restoring)return
    const controller=new AbortController()
    const timer=setTimeout(()=>{void fetch(`/api/submissions/${submissionId}/workspace`,{method:'PATCH',headers:{'X-Member-Id':memberId,'Content-Type':'application/json'},body:JSON.stringify({lastPage:page}),signal:controller.signal})
      .catch(error=>{if(!controller.signal.aborted)setNotice(`현재 화면 위치를 저장하지 못했습니다. 산출물은 보존됩니다. ${error.message}`)})},350)
    return()=>{clearTimeout(timer);controller.abort()}
  },[page,submissionId,memberId,workspace?.id,restoring])

  const renameWorkspace=async()=>{
    if(!workspace)return
    setBusy(true)
    try{const response=await fetch(`/api/submissions/${workspace.id}/workspace`,{method:'PATCH',headers:{'X-Member-Id':memberId,'Content-Type':'application/json'},body:JSON.stringify({name:workspaceName.trim()})});const saved=await response.json() as SavedWorkspace;setWorkspace(saved);setWorkspaceName(saved.name);setNotice('시험 작업 이름을 저장했습니다.')}
    catch(error){setNotice(error instanceof Error?error.message:'작업 이름 저장 실패')}
    finally{setBusy(false)}
  }

  const retryAiDelivery = async () => {
    if (!submissionId) return
    setBusy(true)
    try {
      const response = await fetch(`/api/submissions/${submissionId}/ai-delivery/retry`, {
        method: 'POST',
        headers: { 'X-Member-Id': memberId },
      })
      if (!response.ok) throw new Error('AI 전달 재시도에 실패했습니다.')
      updateAiDelivery(await response.json() as AiDeliveryResult)
    } catch (error) {
      setNotice(error instanceof Error ? error.message : 'AI 전달 재시도에 실패했습니다.')
    } finally {
      setBusy(false)
    }
  }

  const startNewSet = () => {
    restoreRequest.current?.abort()
    try{localStorage.removeItem(`autotest:active-workspace:v1:${memberId}`)}catch{ /* Optional convenience. */ }
    setWorkspace(null);setWorkspaceName('새 시험 작업');setGeneratedTc(null)
    setPage('documents');setVisited(new Set(['documents']))
    setSubmissionId('')
    setLookupId('')
    setFileSelectionGeneration((generation) => generation + 1)
    setFiles({})
    setUnresolvedFiles([])
    setStates({})
    setDocuments({})
    setErrors({})
    setNotice('')
    setAiDelivery({ status: 'NOT_READY', attempts: 0, lastError: null, deliveredAt: null, updatedAt: null, retryable: false, preflight: null })
  }

  const selectedCount = roles.reduce((total, { id }) => total + (files[id]?.length ?? 0), 0)
  const registeredCount = roles.filter(({ id }) => documents[id]?.length).length
  const fileCount = roles.reduce((total, { id }) => total + (documents[id]?.length ?? 0), 0)
  const manualParsed = (documents.MANUAL ?? []).some((item) => item.status === 'PARSED')
  const validating = aiDelivery.status === 'PENDING' && !aiDelivery.retryable
  // 06 검토 대상은 사용자 매뉴얼·제품설명서뿐이다. 나머지 4종(참고 자료)은 Claude 가 시험 세트를 이해하는 데만 쓴다
  const reviewTargets: DocumentResult[] = !busy && submissionId ? [...(documents.MANUAL ?? []), ...(documents.PRODUCT_DESCRIPTION ?? [])] : []
  const manualReady = Boolean(submissionId && reviewTargets.some((item) => item.status === 'PARSED'))
  const referenceStatuses = roles.flatMap(({ id }) => (documents[id] ?? []).map((item) => ({ role: id, status: item.status })))
  const validationReady = aiDelivery.status === 'DELIVERED' && ['READY', 'READY_WITH_WARNINGS'].includes(aiDelivery.preflight?.decision || '')
  const pageTitle = workflowPages.find(item => item.id === page)?.title || '자료 등록'
  const validationLabel = validating ? 'Jev 문서 검증 중' : aiDelivery.status === 'BLOCKED' ? '검증 차단' : aiDelivery.status === 'FAILED' ? '전달 실패' : validationReady ? aiDelivery.preflight?.decision === 'READY_WITH_WARNINGS' ? '검증 완료 · 경고 있음' : '검증 완료' : '문서 준비 대기'
  // 검증이 진행 중이거나 끝났으면 검증 대상 종류(시험합의서·기능리스트·매뉴얼)는 잠긴다. 차단(BLOCKED)되면 다시 열린다
  const deliveryLocked = aiDelivery.status === 'PENDING' || aiDelivery.status === 'DELIVERED'
    || (aiDelivery.attempts > 0 && aiDelivery.status !== 'BLOCKED' && aiDelivery.status !== 'NOT_READY')
  const canStage = (role: Role) => !(coreRoles.includes(role) && deliveryLocked)
  const canReplace = (document: DocumentResult) => canStage(document.role)
    && (document.status === 'FAILED' || (coreRoles.includes(document.role) && aiDelivery.status === 'BLOCKED'))
  const canVerify = Boolean(submissionId) && manualParsed && !busy && (aiDelivery.status === 'NOT_READY' || (aiDelivery.status === 'FAILED' && aiDelivery.retryable))

  const assignUnresolvedFile = (index: number, role: Role) => {
    const item = unresolvedFiles[index]
    if (!item) return
    if (!canStage(role)) {
      setNotice('문서 검증이 시작되어 이 종류에는 파일을 더할 수 없습니다.')
      return
    }
    setFiles((current) => ({ ...current, [role]: [...(current[role] ?? []), item.file] }))
    setStates((current) => ({ ...current, [role]: 'idle' }))
    setErrors((current) => ({ ...current, [role]: '' }))
    setUnresolvedFiles((current) => current.filter((_, position) => position !== index))
  }

  const stageBulkFiles = (selected: File[]) => {
    const problems: string[] = []
    const accepted = selected.filter((file) => {
      const problem = fileProblem(file)
      if (problem) problems.push(`${file.name}: ${problem}`)
      return !problem
    })
    // 같은 종류로 추정된 파일이 여럿이면 모두 그 종류에 넣는다(사용자용·관리자용 매뉴얼 등)
    const staged: Partial<Record<Role, File[]>> = {}
    const unresolved: UnresolvedFile[] = []
    accepted.forEach((file) => {
      const role = guessRole(file.name)
      if (!role) unresolved.push({ file, reason: '파일명으로 종류를 알 수 없습니다' })
      else if (!canStage(role)) unresolved.push({ file, reason: '문서 검증이 시작되어 이 종류에는 더할 수 없습니다' })
      else staged[role] = [...(staged[role] ?? []), file]
    })
    const stagedRoles = Object.keys(staged) as Role[]
    if (stagedRoles.length) setFiles((current) => {
      const next = { ...current }
      for (const role of stagedRoles) next[role] = [...(current[role] ?? []), ...(staged[role] ?? [])]
      return next
    })
    for (const role of stagedRoles) {
      setStates((current) => ({ ...current, [role]: 'idle' }))
      setErrors((current) => ({ ...current, [role]: '' }))
    }
    if (unresolved.length) setUnresolvedFiles((current) => [...current, ...unresolved])
    if (problems.length) setNotice(problems.join(' / '))
  }

  return (
    <div className="workspace">
      <header className="topbar">
        <Wordmark />
        <ExecutorStatus memberId={memberId} />
        <span className="system-state"><span /> {validationLabel}</span>
        {sessionControls}
      </header>

      <div className="app-shell">
      <aside className="workspace-sidebar" aria-label="작업 탐색">
        <div className="sidebar-title">시험 문서 작업</div>
        <nav className="workspace-nav" aria-label="작업 단계">
          {workflowPages.map(({ id: value, title: label, step }) =>
            <button key={value} type="button" aria-current={page === value ? 'page' : undefined} onClick={() => navigate(value)}>
              <span className="nav-step">{step}</span>{label}
              {value === 'documents' && <span className="nav-count">{registeredCount}/6</span>}
            </button>)}
        </nav>
        <SavedWorkspaces memberId={memberId} workspace={workspace} name={workspaceName} onNameChange={setWorkspaceName} onRename={renameWorkspace} onOpen={restoreWorkspace} busy={busy} />
        <details className="workspace-connection" open>
        <summary>문서 세트 · 연결 정보</summary>
      <section className="submission-meta" aria-label="제출 정보">
        <label>
          <span>제품 ID</span>
          <input value={productId} onChange={(event) => setProductId(event.target.value)} inputMode="numeric" />
        </label>
        <div className="set-lookup"><label><span>문서 세트 ID</span><input value={lookupId} onChange={event=>setLookupId(event.target.value)} placeholder="작업 ID로 직접 불러오기" /></label><button className="quiet-button" type="button" disabled={busy||!lookupId.trim()} onClick={()=>void restoreWorkspace(lookupId.trim()).catch(()=>{})}>세트 조회</button></div>
      </section>
        </details>
        <button className="quiet-button new-set-button" type="button" onClick={startNewSet} disabled={busy}>＋ 새 문서 세트</button>
        <p className="sidebar-help">모든 문서는 선택이며 한 종류에 여러 파일을 올릴 수 있습니다<br />메뉴트리·TC 생성에는 사용자 매뉴얼이 필요합니다</p>
      </aside>
      <main className="workspace-main">
        <div className="workspace-document-tab"><span className="tab-marker" />{pageTitle}<span className="workspace-tab-caption">{restoring?'저장 작업 불러오는 중…':workspace?workspace.name:submissionId?'문서 세트 연결됨':'새 시험 작업'}</span></div>
        <div className="workspace-page-heading"><div><p>시험 작업 / {pageTitle}</p><h1>{pageTitle}</h1></div>
          <span className={`workspace-badge ${validationReady ? 'badge-success' : validating ? 'badge-pending' : ''}`} role="status">{validating && <span className="spinner" aria-hidden="true" />}{validationLabel}</span>
        </div>
      <section className="document-section">
      {restoring&&<p className="global-notice" role="status"><span className="spinner" /> 저장된 시험 작업과 자료를 복원하고 있습니다…</p>}
      {notice && <p className="global-notice" role="alert">{notice}</p>}
      <div hidden={page !== 'documents'}>
        <div className="section-heading">
          <div>
            <h2>문서 선택 <span>{registeredCount} / 6종 · 파일 {fileCount}개</span></h2>
          </div>
          {submissionId && <button className="text-button" type="button" onClick={startNewSet} disabled={busy}>새 문서 세트</button>}
        </div>

        <div className={`bulk-drop ${dragging ? 'is-dragging' : ''}`}
          onDragOver={(event) => { event.preventDefault(); if (!busy) setDragging(true) }}
          onDragLeave={() => setDragging(false)}
          onDrop={(event) => { event.preventDefault(); setDragging(false); if (!busy) stageBulkFiles(Array.from(event.dataTransfer.files)) }}>
          <label className="file-picker bulk-picker">
            <input type="file" multiple accept={acceptedFiles} disabled={busy} onChange={(event) => { stageBulkFiles(Array.from(event.target.files ?? [])); event.target.value = '' }} />
            <span>여러 파일 선택</span>
          </label>
          <p>여러 파일을 여기에 끌어다 놓으면 파일명으로 종류를 추정해 각 카드에 넣습니다. 같은 종류 파일이 여럿이면 모두 그 카드에 들어갑니다. 추정하지 못한 파일은 아래에서 종류를 고르세요.</p>
        </div>
        {unresolvedFiles.length > 0 && (
          <div className="unresolved-list" role="group" aria-label="종류 확인 필요">
            <h3>종류 확인 필요 <span>{unresolvedFiles.length}개</span></h3>
            {unresolvedFiles.map((item, index) => (
              <div className="unresolved-row" key={`${item.file.name}-${index}`}>
                <span className="document-filename">{item.file.name}</span>
                <span className="unresolved-reason">{item.reason}</span>
                <select aria-label={`${item.file.name} 문서 종류`} value="" disabled={busy} onChange={(event) => { if (event.target.value) assignUnresolvedFile(index, event.target.value as Role) }}>
                  <option value="">종류 선택</option>
                  {roles.map(({ id, title }) => <option key={id} value={id} disabled={!canStage(id)}>{title}</option>)}
                </select>
              </div>
            ))}
          </div>
        )}
        <div className="document-list">
          {roles.map(({ id, title }) => {
            const state = states[id] ?? 'idle'
            const list = documents[id] ?? []
            const staged = files[id] ?? []
            return (
              <article className={`document-row state-${state} ${validating && list.some((item) => item.status === 'PARSED') ? 'is-validating' : ''}`} key={id}>
                <div className="document-info">
                  <div className="document-title-line">
                    <h3>{title}</h3>
                    <span className={`status-label status-${state}`}>
                      {state === 'uploading' ? '업로드 중' : state === 'success' ? '완료' : state === 'error' ? '오류' : list.length ? `${list.length}개 등록` : '선택'}
                    </span>
                  </div>
                  {!list.length && !staged.length && <p className="document-filename">선택한 파일 없음</p>}
                  {list.map((document, index) => (
                    <div className="document-file" key={document.fileId}>
                      <p className="document-filename">{list.length > 1 ? `${index + 1}. ` : ''}{document.originalFilename}</p>
                      <details className="document-result-details"><summary>문서 처리 상세</summary><div className="result-detail">
                        <span>{document.format} · {document.fileType}</span>
                        {document.status === 'FAILED' ? <span className="error-copy">{document.failureReason}</span> : <span>텍스트 {document.extractedText.length.toLocaleString()}자 추출</span>}
                      </div>
                      </details>
                      {document.status === 'PARSED' && (
                        <details className="document-preview">
                          <summary>추출 텍스트 및 저장 경로 보기</summary>
                          <pre>{document.extractedText || '추출된 텍스트가 없습니다.'}</pre>
                          <code>{document.storedPath}</code>
                        </details>
                      )}
                      {(canReplace(document) || canStage(id)) && (
                        <div className="document-file-actions">
                          {canReplace(document) && (
                            <label className="file-picker">
                              <input type="file" accept={acceptedFiles} disabled={busy} onChange={(event) => { const next = event.target.files?.[0]; event.target.value = ''; if (next) void replaceOne(document, next) }} />
                              <span>{document.status === 'FAILED' ? '실패 파일 교체' : '파일 교체'}</span>
                            </label>
                          )}
                          {canStage(id) && <button className="text-button" type="button" disabled={busy} onClick={() => void deleteOne(document)}>빼기</button>}
                        </div>
                      )}
                    </div>
                  ))}
                  {staged.map((file, index) => (
                    <p className="document-filename" key={`${file.name}-${index}`}>
                      {file.name} <small>업로드 대기</small>{' '}
                      <button className="text-button" type="button" disabled={busy} onClick={() => unstage(id, index)}>취소</button>
                    </p>
                  ))}
                  {errors[id] && <p className="error-copy" role="alert">{errors[id]}</p>}
                </div>
                <div className="document-actions">
                  <label className={`file-picker ${list.length ? 'is-complete' : ''}`}>
                    <input
                      key={`${id}-${fileSelectionGeneration}`}
                      type="file"
                      multiple
                      accept={acceptedFiles}
                      disabled={busy || !canStage(id)}
                      onChange={(event) => { const picked = Array.from(event.target.files ?? []); event.target.value = ''; stageFiles(id, picked) }}
                    />
                    <span>{!canStage(id) ? '검증 중·완료' : list.length || staged.length ? '파일 추가' : '파일 선택'}</span>
                  </label>
                  {staged.length > 0 && (
                    <button className="upload-one" type="button" disabled={busy} onClick={() => requestUpload([id], false)}>업로드</button>
                  )}
                </div>
                {state === 'uploading' && <p className="document-progress" role="status"><span className="spinner" aria-hidden="true" /> 문서 업로드·텍스트 추출 중…</p>}
                {validating && list.some((item) => item.status === 'PARSED') && <p className="document-progress" role="status"><span className="spinner" aria-hidden="true" /> Jev 가독성·제품 일치 여부 검증 중…</p>}
              </article>
            )
          })}
        </div>

        <p className="reference-role-note">6종 문서는 Claude가 시험 세트를 이해하기 위한 참고 자료입니다. 결함 후보는 사용자 매뉴얼·제품설명서에만 냅니다.</p>
        <div className="upload-footer">
          <div className="format-note">
            <span className="note-mark">i</span>
            <span>PDF · Excel · HWP · Word <small>파일당 최대 100 MB</small></span>
          </div>
          {selectedCount === 0 && canVerify ? (
            <button className="primary-button" type="button" onClick={() => { setBusy(true); void startVerification(submissionId).catch((error) => setNotice(error instanceof Error ? error.message : '문서 검증을 시작하지 못했습니다.')).finally(() => setBusy(false)) }}>
              문서 검증 시작
            </button>
          ) : (
            <button className="primary-button" type="button" disabled={busy || selectedCount === 0} onClick={() => requestUpload(roles.map(({ id }) => id), true)}>
              {busy ? '업로드·추출 중…' : `자료 업로드·검증${selectedCount ? ` · ${selectedCount}` : ''}`}
            </button>
          )}
        </div>
        {manualReady && <div className="manual-review-shortcut"><p>검토 대상 문서(사용자 매뉴얼·제품설명서)가 등록되었습니다. 오탈자·지원 종료 SW 표기 등을 검토하는 화면을 확인할 수 있습니다.</p><button type="button" className="primary-button" onClick={() => navigate('manual-review')}>매뉴얼 검토로 이동</button></div>}
        <dialog ref={missingDocumentsDialog} className="dialog tc-dialog" aria-labelledby="missing-documents-title" onCancel={() => setPendingUploadRoles([])}>
          <h2 id="missing-documents-title">사용자 매뉴얼이 아직 없습니다</h2>
          <p>{missingCoreRoles.map((role) => roles.find((item) => item.id === role)?.title).join(', ')} 문서가 업로드되지 않았습니다.</p>
          <p>선택한 파일은 계속 업로드할 수 있습니다. 문서 검증(Jev)·메뉴트리·TC 생성은 사용자 매뉴얼이 정상 파싱된 뒤 시작합니다.
            기능리스트·시험합의서는 선택 문서이며, 없으면 사전 점검 결과에 경고로 표시됩니다.</p>
          <div className="dialog-actions">
            <button className="primary-button" onClick={continueUploadWithMissingDocuments}>선택한 문서 계속 업로드</button>
            <button className="quiet-button" onClick={() => { setPendingUploadRoles([]); missingDocumentsDialog.current?.close() }}>취소</button>
          </div>
        </dialog>
        </div>
        <div className="workflow-page" hidden={page !== 'crawl'}>
          {!submissionId && <div className="workspace-empty"><h2>등록된 문서 세트가 없습니다</h2><p>자료를 등록하거나 왼쪽에서 기존 문서 세트를 조회하세요.</p><button className="primary-button" onClick={() => navigate('documents')}>자료 등록으로 이동</button></div>}
          {submissionId && visited.has('crawl') && <PlaywrightSetupPanel active={page === 'crawl'} key={`${submissionId}:${memberId}`} submissionId={submissionId} memberId={memberId} deliveryStatus={aiDelivery.status} preflight={aiDelivery.preflight} />}
        </div>
        <div className="workflow-page" hidden={page !== 'menu'}>
          {(!validationReady || aiDelivery.preflight?.generationGate?.allowed === false) && <div className="workspace-empty"><h2>{submissionId ? '문서 검증을 먼저 완료해주세요' : '등록된 문서 세트가 없습니다'}</h2><p>등록 문서의 Jev 검증을 완료한 뒤 화면 수집 결과로 메뉴트리를 작성할 수 있습니다.</p><button className="primary-button" onClick={() => navigate('documents')}>자료 등록·검증으로 이동</button></div>}
          {submissionId && visited.has('menu') && <FunctionalMenuPanel active={page === 'menu'} key={`functional:${submissionId}:${memberId}`} submissionId={submissionId} memberId={memberId} ready={validationReady && aiDelivery.preflight?.generationGate?.allowed !== false} />}
        </div>
        <div className="workflow-page" hidden={page !== 'tc-generate'}>
          {!submissionId && <div className="workspace-empty"><h2>등록된 문서 세트가 없습니다</h2><p>자료 등록과 메뉴트리 승인을 완료한 뒤 TC를 생성하세요.</p><button className="primary-button" onClick={() => navigate('documents')}>자료 등록으로 이동</button></div>}
          {submissionId && visited.has('tc-generate') && <MenuTcPanel active={page === 'tc-generate'} key={`menu-tc:${submissionId}:${memberId}`} submissionId={submissionId} memberId={memberId} onGenerated={setId => setGeneratedTc({ context: `${submissionId}:${memberId}`, setId })} />}
        </div>
        <div className="workflow-page" hidden={page !== 'execution'}>
          {!submissionId && <div className="workspace-empty"><h2>등록된 문서 세트가 없습니다</h2><p>자료 등록과 TC 생성을 완료한 뒤 시험을 준비하세요.</p><button className="primary-button" onClick={() => navigate('documents')}>자료 등록으로 이동</button></div>}
          {submissionId && visited.has('execution') && <TestExecutionPanel active={page === 'execution'} key={`execution:${submissionId}:${memberId}`} submissionId={submissionId} memberId={memberId} preferredSetId={generatedTc?.context === `${submissionId}:${memberId}` ? generatedTc.setId : undefined} />}
        </div>
        <div className="workflow-page" hidden={page !== 'manual-review'}>
          {visited.has('manual-review') && <ManualReviewPanel key={`manual:${submissionId}:${memberId}:${[...(documents.MANUAL ?? []), ...(documents.PRODUCT_DESCRIPTION ?? [])].map((item) => item.fileId).join(',')}`} active={page === 'manual-review'} submissionId={submissionId} memberId={memberId} targets={reviewTargets} references={referenceStatuses} onDocuments={() => navigate('documents')} onCrawl={() => navigate('crawl')} />}
        </div>
        {upcomingPages.filter(item => item.id === 'defects' || item.id === 'reports').map(item => <div key={item.id} className="workflow-page" hidden={page !== item.id}>
          {!submissionId && <div className="workspace-empty"><h2>등록된 문서 세트가 없습니다</h2><p>자료 등록과 TC 시험을 먼저 진행하세요.</p></div>}
          {submissionId && visited.has(item.id) && item.id === 'reports' && <RegressionPanel active={page === 'reports'} key={`regression:${submissionId}:${memberId}`} submissionId={submissionId} memberId={memberId} />}
          {submissionId && visited.has(item.id) && <ExecutionReviewPanel active={page === item.id} key={`${item.id}:${submissionId}:${memberId}`} submissionId={submissionId} memberId={memberId} reports={item.id === 'reports'} />}
        </div>)}
        {upcomingPages.filter(item => !['tc-generate', 'execution', 'manual-review', 'defects', 'reports'].includes(item.id)).map(item => <section key={item.id} className="workflow-page workspace-empty" hidden={page !== item.id} aria-label={item.title}>
          <span className="workspace-badge">준비 중</span>
          <h2>{item.title}</h2>
          <p>{item.description}</p>
          <p>메뉴 구성 확인용 화면입니다. 기능 연결은 다음 작업에서 진행합니다.</p>
        </section>)}
      </section>
      <section className="workspace-response" aria-label="처리 결과">
        <div className="response-heading"><h2>처리 결과</h2><div className="response-metrics"><span className={`workspace-badge ${validationReady ? 'badge-success' : validating ? 'badge-pending' : ''}`}>{validationLabel}</span><span>등록 문서 <strong>{registeredCount} / 3</strong></span><span>선택 파일 <strong>{selectedCount}</strong></span></div></div>
        <Tabs defaultValue="status">
          <TabsList aria-label="처리 결과 보기"><TabsTrigger value="status">진행 상태</TabsTrigger><TabsTrigger value="diagnostics">Jev 검증·진단</TabsTrigger></TabsList>
          <TabsContent value="status">
        {submissionId && <p className="set-confirmation"><span /> 문서 세트 연결됨 <code>{submissionId}</code></p>}
        {submissionId && (
          <div className={`ai-delivery ai-delivery-${aiDelivery.status.toLowerCase()}`} role="status">
            <span>AI 전달: {aiDelivery.status === 'DELIVERED' ? '완료' : aiDelivery.status === 'BLOCKED' ? '사전 점검으로 차단됨' : aiDelivery.status === 'FAILED' ? '실패' : aiDelivery.status === 'PENDING' ? aiDelivery.retryable ? '중단됨' : '진행 중' : '문서 준비 대기'}</span>
            {aiDelivery.status === 'BLOCKED' && <span>문서 원본과 추출 텍스트는 보관됩니다. 아래 사유를 확인하고 문서를 교체하면 같은 세트가 다시 점검됩니다.</span>}
            {aiDelivery.status === 'FAILED' && <span>{aiDelivery.lastError}</span>}
            {aiDelivery.status === 'PENDING' && aiDelivery.retryable && <span>오래된 전달 시도를 복구할 수 있습니다.</span>}
            {aiDelivery.retryable && <button className="quiet-button" type="button" onClick={() => void retryAiDelivery()} disabled={busy}>{aiDelivery.status === 'PENDING' ? '전달 복구' : '전달 재시도'}</button>}
            {aiDelivery.status === 'DELIVERED' && <span>문서 업로드 완료 · AI 전달 완료</span>}
            {validating && <p className="document-progress"><span className="spinner" aria-hidden="true" /> Jev에서 문서 가독성과 동일 제품 여부를 확인하고 있습니다.</p>}
          </div>
        )}
        {submissionId && <ProductKnowledgePanel submissionId={submissionId} deliveryStatus={aiDelivery.status} />}
        {!submissionId && <p className="response-empty">문서를 등록하면 업로드 상태와 Jev 검증 결과가 여기에 표시됩니다.</p>}
          </TabsContent>
          <TabsContent value="diagnostics">
            {aiDelivery.preflight ? (
              <div className={`preflight-result preflight-${aiDelivery.preflight.decision.toLowerCase()}`}>
                <strong>LLM 사전 점검: {aiDelivery.preflight.decision === 'BLOCKED' ? '중단 권고' : aiDelivery.preflight.decision === 'READY_WITH_WARNINGS' ? '경고 후 진행' : '통과'}</strong>
                <PreflightWarningDetails warnings={aiDelivery.preflight.warnings}
                  diagnostics={aiDelivery.preflight.diagnostics} />
              </div>
            ) : <p className="response-empty">{validating ? 'Jev 검증 중입니다. 완료되면 진단을 표시합니다.' : '아직 검증 결과가 없습니다.'}</p>}
          </TabsContent>
        </Tabs>
      </section>
      <footer className="page-footer"><span>AutoTest · 시험 문서 작업</span><span>문서 등록 → 화면 수집 → 메뉴트리</span></footer>
      </main>
      </div>
    </div>
  )
}

export default App
