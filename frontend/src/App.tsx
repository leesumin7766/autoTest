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
  { id: 'FUNCTION_LIST', title: '기능리스트', number: '03', description: '제품 기능과 요구사항', required: true },
  { id: 'MANUAL', title: '사용자 매뉴얼', number: '04', description: '사용 절차와 제품 안내', required: true },
  { id: 'PRODUCT_INFO', title: '제품 정보 기재사항', number: '05', description: '제품 정보 기재 내용', required: false },
  { id: 'PRODUCT_DESCRIPTION', title: '제품설명서', number: '06', description: '제품 기능과 사용 방법', required: false },
]

const acceptedFiles = '.pdf,.xls,.xlsx,.hwp,.hwpx,.doc,.docx,.txt'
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
  const [submissionId, setSubmissionId] = useState('')
  const [workspace,setWorkspace]=useState<SavedWorkspace|null>(null)
  const [workspaceName,setWorkspaceName]=useState('')
  const [restoring,setRestoring]=useState(false)
  // ↻: 지금 화면을 다시 들어온 것처럼 서버에서 다시 읽는다(각 화면은 active 가 꺼졌다 켜질 때 다시 읽는다)
  const [reloading,setReloading]=useState(false)
  const restoreRequest=useRef<AbortController|null>(null)
  const pendingHubLink=useRef<HubLink|null>(hubLink)
  const [generatedTc, setGeneratedTc] = useState<{ context: string; setId: string } | null>(null)
  const [fileSelectionGeneration, setFileSelectionGeneration] = useState(0)
  const [files, setFiles] = useState<Partial<Record<Role, File>>>({})
  const [states, setStates] = useState<Partial<Record<Role, UploadState>>>({})
  const [documents, setDocuments] = useState<Partial<Record<Role, DocumentResult>>>({})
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

  const updateDocument = (document: DocumentResult) => {
    setDocuments((current) => ({ ...current, [document.role]: document }))
    setStates((current) => ({ ...current, [document.role]: document.status === 'FAILED' ? 'error' : document.status === 'PARSED' ? 'success' : 'idle' }))
    setErrors((current) => ({ ...current, [document.role]: document.failureReason ?? '' }))
  }

  const sendFile = async (role: Role, file: File, activeSubmissionId: string): Promise<string> => {
    setStates((current) => ({ ...current, [role]: 'uploading' }))
    setErrors((current) => ({ ...current, [role]: '' }))

    const form = new FormData()
    form.append('file', file)
    form.append('role', role)

    let response: Response
    if (activeSubmissionId && (documents[role]?.status === 'FAILED' || (documents[role] && aiDelivery.status === 'BLOCKED'))) {
      response = await fetch(`/api/submissions/${activeSubmissionId}/files/${role}/replace`, {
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
      if (workspaceName.trim()) form.append('workspaceName',workspaceName.trim())
      response = await fetch('/api/submissions', {
        method: 'POST',
        headers: { 'X-Member-Id': memberId },
        body: form,
      })
    }

    const responseBody = await response.text()
    if (!response.ok) throw new Error(responseBody || '자료 등록에 실패했습니다.')

    const payload = JSON.parse(responseBody) as SubmissionResponse | DocumentResult
    if ('submissionId' in payload) {
      const createdSubmissionId = payload.submissionId
      setSubmissionId(createdSubmissionId)
      updateAiDelivery(payload.aiDelivery)
      const result = payload.documents.find((document) => document.role === role)
      if (result) updateDocument(result)
      try { localStorage.setItem(`autotest:active-workspace:v1:${memberId}`,createdSubmissionId) } catch { /* Server data remains available from the list. */ }
      try {
        const metadata=await fetch(`/api/submissions/${createdSubmissionId}/workspace`,{headers:{'X-Member-Id':memberId}})
        const saved=await metadata.json() as SavedWorkspace;setWorkspace(saved);setWorkspaceName(saved.name)
      } catch { setNotice('자료는 등록됐습니다. 시험 작업 불러오기에서 작업 정보를 확인하세요.') }
      return createdSubmissionId
    }

    updateDocument(payload)
    updateAiDelivery(payload.aiDelivery)
    return activeSubmissionId
  }

  const uploadRoles = async (selectedRoles: Role[]) => {
    setBusy(true)
    setNotice('')
    let activeSubmissionId = submissionId
    for (const role of selectedRoles) {
      const file = files[role]
      if (!file) continue
      try {
        activeSubmissionId = await sendFile(role, file, activeSubmissionId)
        setSubmissionId(activeSubmissionId)
        setFiles((current) => ({ ...current, [role]: undefined }))
      } catch (error) {
        const message = error instanceof Error ? error.message : '자료 등록에 실패했습니다.'
        setStates((current) => ({ ...current, [role]: 'error' }))
        setErrors((current) => ({ ...current, [role]: message }))
        setNotice('일부 문서를 등록하지 못했습니다. 오류가 있는 문서를 확인해 주세요.')
      }
    }
    setBusy(false)
  }

  const requestUpload = (selectedRoles: Role[]) => {
    const rolesToUpload = selectedRoles.filter((role) => files[role])
    if (!rolesToUpload.length) return
    const missing = (['FUNCTION_LIST', 'MANUAL'] as Role[]).filter((role) => {
      const alreadyParsed = documents[role]?.status === 'PARSED'
      return !alreadyParsed && !rolesToUpload.includes(role)
    })
    if (missing.length) {
      setMissingCoreRoles(missing)
      setPendingUploadRoles(rolesToUpload)
      missingDocumentsDialog.current?.showModal()
      return
    }
    void uploadRoles(rolesToUpload)
  }

  const continueUploadWithMissingDocuments = () => {
    const rolesToUpload = pendingUploadRoles
    setPendingUploadRoles([])
    missingDocumentsDialog.current?.close()
    void uploadRoles(rolesToUpload)
  }

  // 01 자료 등록: 등록 문서·검증 상태만 다시 읽는다. 고른 파일·입력한 이름은 그대로 둔다
  const reloadDocuments = async () => {
    if(!submissionId)return
    const response = await fetch(`/api/submissions/${submissionId}`,{headers:{'X-Member-Id':memberId}})
    if(!response.ok)throw new Error('자료 등록 상태를 다시 불러오지 못했습니다.')
    const result = await response.json() as SubmissionResponse
    const nextDocuments: Partial<Record<Role, DocumentResult>> = {}, nextStates: Partial<Record<Role, UploadState>> = {}, nextErrors: Partial<Record<Role, string>> = {}
    result.documents.forEach(document => { nextDocuments[document.role] = document; nextStates[document.role] = document.status === 'FAILED' ? 'error' : document.status === 'PARSED' ? 'success' : 'idle'; nextErrors[document.role] = document.failureReason ?? '' })
    setDocuments(nextDocuments); setStates(current => ({ ...current, ...nextStates })); setErrors(nextErrors); updateAiDelivery(result.aiDelivery)
  }
  const reloadPage = () => {
    setNotice('')
    if(page==='documents'){ setReloading(true); void reloadDocuments().catch(error => setNotice(error instanceof Error ? error.message : '다시 불러오지 못했습니다.')).finally(() => setReloading(false)); return }
    setReloading(true); window.setTimeout(() => setReloading(false), 0)
  }
  const restoreWorkspace = useCallback(async (id: string) => {
    if(!/^[a-z0-9-]{1,80}$/i.test(id))throw new Error('시험 작업을 찾을 수 없습니다.')
    restoreRequest.current?.abort()
    const controller=new AbortController();restoreRequest.current=controller
    setBusy(true);setRestoring(true);setNotice('')
    try {
      const metadata=await fetch(`/api/submissions/${id}/workspace`,{headers:{'X-Member-Id':memberId},signal:controller.signal})
      const saved=await metadata.json() as SavedWorkspace
      const response = await fetch(`/api/submissions/${id}`,{headers:{'X-Member-Id':memberId},signal:controller.signal})
      const result = await response.json() as SubmissionResponse
      if(controller.signal.aborted)return
      const nextDocuments: Partial<Record<Role, DocumentResult>> = {}
      const nextStates: Partial<Record<Role, UploadState>> = {}
      const nextErrors: Partial<Record<Role, string>> = {}
      result.documents.forEach((document) => {
        nextDocuments[document.role] = document
        nextStates[document.role] = document.status === 'FAILED' ? 'error' : document.status === 'PARSED' ? 'success' : 'idle'
        nextErrors[document.role] = document.failureReason ?? ''
      })
      setDocuments(nextDocuments)
      setStates(nextStates)
      setErrors(nextErrors)
      setFiles({});setUnresolvedFiles([]);setFileSelectionGeneration(generation=>generation+1);setGeneratedTc(null)
      setSubmissionId(result.submissionId)
      updateAiDelivery(result.aiDelivery)
      setWorkspace(saved);setWorkspaceName(saved.name)
      const linkPage=pendingHubLink.current?.workspace===id?pendingHubLink.current.page:''
      const wanted=workflowPages.some(item=>item.id===linkPage)?linkPage:saved.lastPage
      const nextPage=workflowPages.some(item=>item.id===wanted)?wanted:'documents'
      setPage(nextPage);setVisited(new Set(['documents',nextPage]))
      try{localStorage.setItem(`autotest:active-workspace:v1:${memberId}`,id)}catch{ /* List still restores server data. */ }
      if(pendingHubLink.current?.workspace===id)pendingHubLink.current=null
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
    restoreRequest.current?.abort();setSubmissionId('');setWorkspace(null);setWorkspaceName('')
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
    // 마지막 화면 위치는 다시 열 때 쓰는 편의 정보다. 저장에 실패해도 산출물과 무관하므로 알리지 않고 한 번만 다시 시도한다
    const save=()=>fetch(`/api/submissions/${submissionId}/workspace`,{method:'PATCH',headers:{'X-Member-Id':memberId,'Content-Type':'application/json'},body:JSON.stringify({lastPage:page}),signal:controller.signal})
    let retry=0
    const timer=setTimeout(()=>{void save().catch(()=>{if(!controller.signal.aborted)retry=window.setTimeout(()=>{void save().catch(()=>undefined)},5000)})},350)
    return()=>{clearTimeout(timer);clearTimeout(retry);controller.abort()}
  },[page,submissionId,memberId,workspace?.id,restoring])

  const renameWorkspace=async()=>{
    if(!workspace)return
    setBusy(true)
    try{const response=await fetch(`/api/submissions/${workspace.id}/workspace`,{method:'PATCH',headers:{'X-Member-Id':memberId,'Content-Type':'application/json'},body:JSON.stringify({name:workspaceName.trim()})});const saved=await response.json() as SavedWorkspace;setWorkspace(saved);setWorkspaceName(saved.name);setNotice('')}
    catch(error){setNotice(error instanceof Error?error.message:'시험 작업 이름을 저장하지 못했습니다.')}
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
      if (!response.ok) throw new Error('문서 검증을 다시 요청하지 못했습니다.')
      updateAiDelivery(await response.json() as AiDeliveryResult)
    } catch (error) {
      setNotice(error instanceof Error ? error.message : '문서 검증을 다시 요청하지 못했습니다.')
    } finally {
      setBusy(false)
    }
  }

  // 고르기만 하고 등록하지 않은 파일은 서버에 없으므로, 비우기 전에 한 번 묻는다
  const confirmNewSet = () => {
    const pending = roles.filter(({ id }) => files[id]).length + unresolvedFiles.length
    if (pending && !window.confirm(`등록하지 않은 파일 ${pending}개가 있습니다. 선택을 비우고 새 시험 작업을 시작할까요?`)) return
    startNewSet()
  }

  const startNewSet = () => {
    restoreRequest.current?.abort()
    try{localStorage.removeItem(`autotest:active-workspace:v1:${memberId}`)}catch{ /* Optional convenience. */ }
    setWorkspace(null);setWorkspaceName('');setGeneratedTc(null)
    setPage('documents');setVisited(new Set(['documents']))
    setSubmissionId('')
    setFileSelectionGeneration((generation) => generation + 1)
    setFiles({})
    setUnresolvedFiles([])
    setStates({})
    setDocuments({})
    setErrors({})
    setNotice('')
    setAiDelivery({ status: 'NOT_READY', attempts: 0, lastError: null, deliveredAt: null, updatedAt: null, retryable: false, preflight: null })
  }

  const selectedCount = roles.filter(({ id }) => files[id]).length
  const registeredCount = Object.keys(documents).length
  const requiredReadyCount = roles.filter(({ id, required }) => required && documents[id]?.status === 'PARSED').length
  const validating = aiDelivery.status === 'PENDING' && !aiDelivery.retryable
  // 06 검토 대상은 사용자 매뉴얼·제품설명서뿐이다. 나머지 4종(참고 자료)은 Claude 가 시험 세트를 이해하는 데만 쓴다
  const reviewTargets: DocumentResult[] = !busy && submissionId ? [documents.MANUAL, documents.PRODUCT_DESCRIPTION].filter((item): item is DocumentResult => Boolean(item)) : []
  const manualReady = Boolean(submissionId && reviewTargets.some((item) => item.status === 'PARSED'))
  const referenceStatuses = roles.flatMap(({ id }) => {
    const item = documents[id]
    return item ? [{ role: id, status: item.status }] : []
  })
  const validationReady = aiDelivery.status === 'DELIVERED' && ['READY', 'READY_WITH_WARNINGS'].includes(aiDelivery.preflight?.decision || '')
  const pageTitle = workflowPages.find(item => item.id === page)?.title || '자료 등록'
  const validationLabel = validating ? '문서 검증 중' : aiDelivery.status === 'BLOCKED' ? '문서 검증 차단' : aiDelivery.status === 'FAILED' ? '문서 검증 요청 실패' : validationReady ? aiDelivery.preflight?.decision === 'READY_WITH_WARNINGS' ? '문서 검증 완료 · 경고 있음' : '문서 검증 완료' : '필수 자료 대기'
  const isReplaceable = (document?: DocumentResult) =>
    Boolean(document && (document.status === 'FAILED' || aiDelivery.status === 'BLOCKED'))

  const canStage = (role: Role) => !(documents[role] && !isReplaceable(documents[role]))

  const assignUnresolvedFile = (index: number, role: Role) => {
    const item = unresolvedFiles[index]
    if (!item) return
    if (!canStage(role)) {
      setNotice('이미 등록된 종류입니다. 실패했거나 교체 가능한 문서의 종류만 고를 수 있습니다.')
      return
    }
    setFiles((current) => ({ ...current, [role]: item.file }))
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
    const guesses = accepted.map((file) => ({ file, role: guessRole(file.name) }))
    const counts = new Map<Role, number>()
    guesses.forEach(({ role }) => { if (role) counts.set(role, (counts.get(role) ?? 0) + 1) })
    const staged: Partial<Record<Role, File>> = {}
    const unresolved: UnresolvedFile[] = []
    guesses.forEach(({ file, role }) => {
      if (!role) unresolved.push({ file, reason: '파일명으로 종류를 알 수 없습니다' })
      else if ((counts.get(role) ?? 0) > 1) unresolved.push({ file, reason: '같은 종류로 여러 파일이 추정되었습니다' })
      else if (!canStage(role)) unresolved.push({ file, reason: '이미 등록된 종류입니다' })
      else staged[role] = file
    })
    const stagedRoles = Object.keys(staged) as Role[]
    if (stagedRoles.length) setFiles((current) => ({ ...current, ...staged }))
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
        {sessionControls}
      </header>

      <div className="app-shell">
      <aside className="workspace-sidebar" aria-label="작업 탐색">
        <nav className="workspace-nav" aria-label="작업 단계">
          {workflowPages.map(({ id: value, title: label, step }) =>
            <button key={value} type="button" aria-current={page === value ? 'page' : undefined} onClick={() => navigate(value)}>
              <span className="nav-step">{step}</span>{label}
              {value === 'documents' && <span className="nav-count">{registeredCount}/6 · 필수 {requiredReadyCount}/2</span>}
            </button>)}
        </nav>
        <SavedWorkspaces section="name" memberId={memberId} workspace={workspace} name={workspaceName} onNameChange={setWorkspaceName} onRename={renameWorkspace} onOpen={restoreWorkspace} onNew={confirmNewSet} busy={busy} />
        <SavedWorkspaces section="actions" memberId={memberId} workspace={workspace} name={workspaceName} onNameChange={setWorkspaceName} onRename={renameWorkspace} onOpen={restoreWorkspace} onNew={confirmNewSet} busy={busy} />
      </aside>
      <main className="workspace-main">
        {/* 단계 이름은 왼쪽 메뉴와 이 탭에만 둔다. 문서 검증 상태는 작업에 딸린 정보라 작업 이름 옆에 둔다 */}
        <div className="workspace-document-tab"><span className="tab-marker" /><h1 className="workspace-tab-title">{pageTitle}</h1><span className="workspace-tab-caption">{restoring?'시험 작업 불러오는 중…':workspace?workspace.name:workspaceName.trim()||'새 시험 작업'}</span>
          {submissionId && <button type="button" className="workspace-tab-reload" disabled={busy || restoring || reloading} aria-label="이 화면 다시 불러오기" title="이 화면 다시 불러오기 · 다른 탭이나 PC에서 바꾼 내용을 반영합니다" onClick={reloadPage}>↻</button>}
          <span className={`workspace-badge workspace-tab-badge ${validationReady ? 'badge-success' : validating ? 'badge-pending' : ''}`} role="status">{validating && <span className="spinner" aria-hidden="true" />}{validationLabel}</span></div>
      <section className="document-section">
      {restoring&&<p className="global-notice" role="status"><span className="spinner" /> 저장된 시험 작업과 자료를 복원하고 있습니다…</p>}
      {notice && <p className="global-notice" role="alert">{notice}</p>}
      <div hidden={page !== 'documents'}>
        <div className="section-heading">
          <div>
            <h2>문서 선택 <span>{registeredCount} / 6 · 필수 {requiredReadyCount} / 2</span></h2>
          </div>
        </div>

        <div className={`bulk-drop ${dragging ? 'is-dragging' : ''}`}
          onDragOver={(event) => { event.preventDefault(); if (!busy) setDragging(true) }}
          onDragLeave={() => setDragging(false)}
          onDrop={(event) => { event.preventDefault(); setDragging(false); if (!busy) stageBulkFiles(Array.from(event.dataTransfer.files)) }}>
          <label className="file-picker bulk-picker">
            <input type="file" multiple accept={acceptedFiles} disabled={busy} onChange={(event) => { stageBulkFiles(Array.from(event.target.files ?? [])); event.target.value = '' }} />
            <span>여러 파일 선택</span>
          </label>
          <p>여러 파일을 여기에 끌어다 놓으면 파일명으로 종류를 추정해 각 카드에 넣습니다. 추정하지 못한 파일은 아래에서 종류를 고르세요.</p>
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
          {roles.map(({ id, title, required }) => {
            const state = states[id] ?? 'idle'
            const document = documents[id]
            const selectedFile = files[id]
            return (
              <article className={`document-row state-${state} ${validating && document?.status === 'PARSED' ? 'is-validating' : ''}`} key={id}>
                <div className="document-info">
                  <div className="document-title-line">
                    <h3>{title}</h3>
                    <span className={`status-label status-${state}`}>
                      {state === 'uploading' ? '등록 중' : state === 'success' ? '완료' : state === 'error' ? '오류' : required ? '필수' : '선택'}
                    </span>
                  </div>
                  <p className="document-filename">{selectedFile?.name || document?.originalFilename || '선택한 파일 없음'}</p>
                  {document && (
                    <details className="document-result-details"><summary>문서 처리 상세</summary><div className="result-detail">
                      <span>{document.format} · {document.fileType}</span>
                      {document.status === 'FAILED' ? <span className="error-copy">{document.failureReason}</span> : <span>텍스트 {document.extractedText.length.toLocaleString()}자 추출</span>}
                    </div>
                    </details>
                  )}
                  {document?.status === 'PARSED' && (
                    <details className="document-preview">
                      <summary>추출 텍스트 및 저장 경로 보기</summary>
                      <pre>{document.extractedText || '추출된 텍스트가 없습니다.'}</pre>
                      <code>{document.storedPath}</code>
                    </details>
                  )}
                  {errors[id] && <p className="error-copy" role="alert">{errors[id]}</p>}
                </div>
                <div className="document-actions">
                  <label className={`file-picker ${document ? 'is-complete' : ''}`}>
                    <input
                      key={`${id}-${fileSelectionGeneration}`}
                      type="file"
                      accept={acceptedFiles}
                      disabled={busy || Boolean(document && !isReplaceable(document))}
                      onChange={(event) => {
                        const nextFile = event.target.files?.[0]
                        if (nextFile) {
                          setFiles((current) => ({ ...current, [id]: nextFile }))
                          setStates((current) => ({ ...current, [id]: 'idle' }))
                          setErrors((current) => ({ ...current, [id]: '' }))
                        }
                      }}
                    />
                    <span>{selectedFile ? '파일 변경' : document?.status === 'FAILED' ? '실패 문서 교체' : document && aiDelivery.status === 'BLOCKED' ? '문서 교체' : document ? '등록 완료' : '파일 선택'}</span>
                  </label>
                  {selectedFile && (!document || isReplaceable(document)) && (
                    <button className="upload-one" type="button" disabled={busy} onClick={() => requestUpload([id])}>등록</button>
                  )}
                </div>
                {state === 'uploading' && <p className="document-progress" role="status"><span className="spinner" aria-hidden="true" /> 자료 등록·글자 추출 중…</p>}
                {validating && document?.status === 'PARSED' && <p className="document-progress" role="status"><span className="spinner" aria-hidden="true" /> Jev 가독성·제품 일치 여부 검증 중…</p>}
              </article>
            )
          })}
        </div>

        <p className="reference-role-note">6종 문서는 Claude가 시험 작업을 이해하기 위한 참고 자료입니다. 결함 후보는 사용자 매뉴얼·제품설명서에만 냅니다.</p>
        <div className="upload-footer">
          <div className="format-note">
            <span className="note-mark">i</span>
            <span>PDF · Excel · HWP · Word <small>파일당 최대 100 MB</small></span>
          </div>
          <button className="primary-button" type="button" disabled={busy || selectedCount === 0} onClick={() => requestUpload(roles.map(({ id }) => id))}>
            {busy ? '등록·검증 요청 중…' : `자료 등록·검증${selectedCount ? ` · ${selectedCount}` : ''}`}
          </button>
        </div>
        {manualReady && <div className="manual-review-shortcut"><p>검토 대상 문서(사용자 매뉴얼·제품설명서)가 등록되었습니다. 오탈자·지원 종료 SW 표기 등을 검토하는 화면을 확인할 수 있습니다.</p><button type="button" className="primary-button" onClick={() => navigate('manual-review')}>매뉴얼 검토로 이동</button></div>}
        <dialog ref={missingDocumentsDialog} className="dialog tc-dialog" aria-labelledby="missing-documents-title" onCancel={() => setPendingUploadRoles([])}>
          <h2 id="missing-documents-title">필수 문서가 아직 없습니다</h2>
          <p>{missingCoreRoles.map((role) => roles.find((item) => item.id === role)?.title).join(', ')} 문서가 아직 등록되지 않았습니다.</p>
          <p>선택한 문서만 먼저 등록할 수 있습니다. 문서 검증은 기능리스트와 사용자 매뉴얼이 모두 등록된 뒤 진행합니다.
            시험합의서는 선택 문서이며, 없으면 사전 점검 결과에 경고로 표시됩니다.</p>
          <div className="dialog-actions">
            <button className="primary-button" onClick={continueUploadWithMissingDocuments}>선택한 문서만 등록</button>
            <button className="quiet-button" onClick={() => { setPendingUploadRoles([]); missingDocumentsDialog.current?.close() }}>취소</button>
          </div>
        </dialog>
        </div>
        <div className="workflow-page" hidden={page !== 'crawl'}>
          {!submissionId && <div className="workspace-empty"><h2>열린 시험 작업이 없습니다</h2><p>자료를 등록해 새 시험 작업을 만들거나 왼쪽 ‘시험 작업 불러오기’로 기존 작업을 여세요.</p><button className="primary-button" onClick={() => navigate('documents')}>자료 등록으로 이동</button></div>}
          {submissionId && visited.has('crawl') && <PlaywrightSetupPanel active={page === 'crawl' && !reloading} key={`${submissionId}:${memberId}`} submissionId={submissionId} memberId={memberId} deliveryStatus={aiDelivery.status} preflight={aiDelivery.preflight} />}
        </div>
        <div className="workflow-page" hidden={page !== 'menu'}>
          {(!validationReady || aiDelivery.preflight?.generationGate?.allowed === false) && <div className="workspace-empty"><h2>{submissionId ? '문서 검증을 먼저 완료해주세요' : '열린 시험 작업이 없습니다'}</h2><p>기능리스트·매뉴얼의 문서 검증을 완료한 뒤 화면 수집 결과로 메뉴트리를 작성할 수 있습니다.</p><button className="primary-button" onClick={() => navigate('documents')}>자료 등록·검증으로 이동</button></div>}
          {submissionId && visited.has('menu') && <FunctionalMenuPanel active={page === 'menu' && !reloading} key={`functional:${submissionId}:${memberId}`} submissionId={submissionId} memberId={memberId} ready={validationReady && aiDelivery.preflight?.generationGate?.allowed !== false} />}
        </div>
        <div className="workflow-page" hidden={page !== 'tc-generate'}>
          {!submissionId && <div className="workspace-empty"><h2>열린 시험 작업이 없습니다</h2><p>자료 등록과 메뉴트리 승인을 완료한 뒤 TC를 생성하세요.</p><button className="primary-button" onClick={() => navigate('documents')}>자료 등록으로 이동</button></div>}
          {submissionId && visited.has('tc-generate') && <MenuTcPanel active={page === 'tc-generate' && !reloading} key={`menu-tc:${submissionId}:${memberId}`} submissionId={submissionId} memberId={memberId} onGenerated={setId => setGeneratedTc({ context: `${submissionId}:${memberId}`, setId })} />}
        </div>
        <div className="workflow-page" hidden={page !== 'execution'}>
          {!submissionId && <div className="workspace-empty"><h2>열린 시험 작업이 없습니다</h2><p>자료 등록과 TC 생성을 완료한 뒤 시험을 준비하세요.</p><button className="primary-button" onClick={() => navigate('documents')}>자료 등록으로 이동</button></div>}
          {submissionId && visited.has('execution') && <TestExecutionPanel active={page === 'execution' && !reloading} key={`execution:${submissionId}:${memberId}`} submissionId={submissionId} memberId={memberId} preferredSetId={generatedTc?.context === `${submissionId}:${memberId}` ? generatedTc.setId : undefined} />}
        </div>
        <div className="workflow-page" hidden={page !== 'manual-review'}>
          {visited.has('manual-review') && <ManualReviewPanel key={`manual:${submissionId}:${memberId}:${documents.MANUAL?.fileId ?? ''}:${documents.PRODUCT_DESCRIPTION?.fileId ?? ''}`} active={page === 'manual-review' && !reloading} submissionId={submissionId} memberId={memberId} targets={reviewTargets} references={referenceStatuses} onDocuments={() => navigate('documents')} onCrawl={() => navigate('crawl')} />}
        </div>
        {upcomingPages.filter(item => item.id === 'defects' || item.id === 'reports').map(item => <div key={item.id} className="workflow-page" hidden={page !== item.id}>
          {!submissionId && <div className="workspace-empty"><h2>열린 시험 작업이 없습니다</h2><p>자료 등록과 TC 시험을 먼저 진행하세요.</p></div>}
          {submissionId && visited.has(item.id) && item.id === 'reports' && <RegressionPanel active={page === 'reports' && !reloading} key={`regression:${submissionId}:${memberId}`} submissionId={submissionId} memberId={memberId} />}
          {submissionId && visited.has(item.id) && <ExecutionReviewPanel active={page === item.id && !reloading} key={`${item.id}:${submissionId}:${memberId}`} submissionId={submissionId} memberId={memberId} reports={item.id === 'reports'} />}
        </div>)}
        {upcomingPages.filter(item => !['tc-generate', 'execution', 'manual-review', 'defects', 'reports'].includes(item.id)).map(item => <section key={item.id} className="workflow-page workspace-empty" hidden={page !== item.id} aria-label={item.title}>
          <span className="workspace-badge">준비 중</span>
          <h2>{item.title}</h2>
          <p>{item.description}</p>
          <p>메뉴 구성 확인용 화면입니다. 기능 연결은 다음 작업에서 진행합니다.</p>
        </section>)}
      </section>
      {page === 'documents' && <section className="workspace-response" aria-label="처리 결과">
        <div className="response-heading"><h2>처리 결과</h2><div className="response-metrics"><span className={`workspace-badge ${validationReady ? 'badge-success' : validating ? 'badge-pending' : ''}`}>{validationLabel}</span><span>등록 문서 <strong>{registeredCount} / 6</strong></span><span>선택 파일 <strong>{selectedCount}</strong></span></div></div>
        <Tabs defaultValue="status">
          <TabsList aria-label="처리 결과 보기"><TabsTrigger value="status">진행 상태</TabsTrigger><TabsTrigger value="diagnostics">문서 검증 결과</TabsTrigger></TabsList>
          <TabsContent value="status">
        {submissionId && (
          <div className={`ai-delivery ai-delivery-${aiDelivery.status.toLowerCase()}`} role="status">
            <span>문서 검증 요청: {aiDelivery.status === 'DELIVERED' ? '완료' : aiDelivery.status === 'BLOCKED' ? '검증에서 차단됨' : aiDelivery.status === 'FAILED' ? '실패' : aiDelivery.status === 'PENDING' ? aiDelivery.retryable ? '중단됨' : '진행 중' : '필수 자료 대기'}</span>
            {aiDelivery.status === 'BLOCKED' && <span>문서 원본과 추출 텍스트는 보관됩니다. 아래 사유를 확인하고 문서를 교체하면 같은 세트가 다시 점검됩니다.</span>}
            {aiDelivery.status === 'FAILED' && <span>{aiDelivery.lastError}</span>}
            {aiDelivery.status === 'PENDING' && aiDelivery.retryable && <span>멈춘 검증 요청을 복구할 수 있습니다.</span>}
            {aiDelivery.retryable && <button className="quiet-button" type="button" onClick={() => void retryAiDelivery()} disabled={busy}>{aiDelivery.status === 'PENDING' ? '검증 요청 복구' : '검증 다시 요청'}</button>}
            {validating && <p className="document-progress"><span className="spinner" aria-hidden="true" /> Jev에서 문서 가독성과 동일 제품 여부를 확인하고 있습니다.</p>}
          </div>
        )}
        {!submissionId && <p className="response-empty">자료를 등록하면 등록 상태와 문서 검증 결과가 여기에 표시됩니다.</p>}
          </TabsContent>
          <TabsContent value="diagnostics">
            {aiDelivery.preflight ? (
              <div className={`preflight-result preflight-${aiDelivery.preflight.decision.toLowerCase()}`}>
                <strong>문서 검증(Jev): {aiDelivery.preflight.decision === 'BLOCKED' ? '중단 권고' : aiDelivery.preflight.decision === 'READY_WITH_WARNINGS' ? '경고 후 진행' : '통과'}</strong>
                <PreflightWarningDetails warnings={aiDelivery.preflight.warnings}
                  diagnostics={aiDelivery.preflight.diagnostics} />
              </div>
            ) : <p className="response-empty">{validating ? '문서 검증 중입니다. 완료되면 결과를 표시합니다.' : '아직 검증 결과가 없습니다.'}</p>}
          </TabsContent>
        </Tabs>
      </section>}
      </main>
      </div>
    </div>
  )
}

export default App
