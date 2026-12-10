import { serviceErrorMessages } from './serviceErrorMessages.ts'

const statusMessages: Record<number, string> = {
  400: '입력 내용을 확인해 주세요.', 401: '인증 정보를 확인하고 다시 접속해 주세요.',
  403: '이 작업을 수행할 권한이 없습니다.', 404: '요청한 정보를 찾을 수 없습니다.',
  405: '지원하지 않는 요청입니다.', 409: '현재 작업 상태를 확인한 뒤 다시 시도해 주세요.',
  413: '파일 크기가 업로드 허용 용량을 초과했습니다. 파일 크기를 줄여 주세요.',
  415: '지원하지 않는 요청 형식입니다.', 429: '요청이 많습니다. 잠시 후 다시 시도해 주세요.',
  422: '자료의 내용이나 크기를 확인해 주세요.',
  502: '처리 서비스에 연결하지 못했습니다. 잠시 후 다시 시도해 주세요.',
  503: '현재 서비스를 이용할 수 없습니다. 잠시 후 다시 시도해 주세요.',
  504: '응답 대기 시간이 초과되었습니다. 처리 상태를 확인한 뒤 다시 시도해 주세요.',
}
/** 서버가 오류와 함께 보내는 '막고 있는 작업' 정보(ErrorResponse.details). 화면 안내에만 쓴다 */
export type ActiveJob = {
  activeJobMine?: boolean
  activeJobId?: string
  activeSubmissionId?: string
  activeFilename?: string
  activeScope?: string
  activeStatus?: string
  activeStage?: string
  activePurpose?: string
  activeCurrentPage?: number
  activeTotalPages?: number
  activeStartedAt?: string
  activeUpdatedAt?: string
  activeReleaseAt?: string
}
export class ApiError extends Error {
  code: string
  status?: number
  traceId?: string
  details?: ActiveJob
  constructor(code: string, message: string, status?: number, traceId?: string, details?: ActiveJob) { super(message); this.name = 'ApiError'; this.code = code; this.status = status; this.traceId = traceId; this.details = details }
}
/** 숫자·문자열·참거짓 값만 받는다(서버 예외 문구나 HTML 이 화면에 나가지 않도록) */
function safeDetails(value: unknown): ActiveJob | undefined {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return undefined
  const out: Record<string, string | number | boolean> = {}
  for (const [key, item] of Object.entries(value as Record<string, unknown>)) {
    if (!/^active[A-Za-z]{1,40}$/.test(key)) continue
    if (typeof item === 'boolean' || (typeof item === 'number' && Number.isFinite(item))) out[key] = item
    else if (typeof item === 'string' && item.length <= 300) out[key] = item
  }
  return Object.keys(out).length ? out as ActiveJob : undefined
}
const activeLabels: Record<string, string> = { RUNNING: '진행 중', PAUSING: '중단 확인 중', QUEUED: '실행 대기', WAITING_EXECUTOR: '실행기 대기' }
const purposeLabels: Record<string, string> = { CRAWL: '화면 수집', LOGIN: '로그인 테스트', CONNECTION: '연결 테스트' }
function clock(value?: string): string {
  const time = value ? new Date(value) : undefined
  if (!time || Number.isNaN(time.getTime())) return ''
  const sameDay = time.toDateString() === new Date().toDateString()
  return time.toLocaleString('ko-KR', sameDay ? { hour: '2-digit', minute: '2-digit' } : { month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit' })
}
/** 받침이 있으면 '이', 없으면 '가' */
function subjectParticle(word: string): string {
  const code = word.charCodeAt(word.length - 1) - 0xac00
  return code >= 0 && code <= 11171 && code % 28 !== 0 ? '이' : '가'
}
/** 막고 있는 작업을 사람이 읽을 문장으로 만든다. 누구의 무엇이, 언제부터, 언제까지(자동 정리) 막는지 */
export function describeActiveJob(job?: ActiveJob): string {
  if (!job || !job.activeStatus) return ''
  const what = job.activePurpose ? purposeLabels[job.activePurpose] || '작업' : job.activeStage ? '매뉴얼 검토' : '작업'
  const status = activeLabels[job.activeStatus] || job.activeStatus
  const pages = job.activeTotalPages ? `, ${job.activeCurrentPage ?? 0}/${job.activeTotalPages}쪽` : ''
  const started = clock(job.activeStartedAt)
  const owner = job.activeJobMine ? `내 ${job.activeFilename ? `'${job.activeFilename}' ` : ''}${what}` : `다른 사용자의 ${what}`
  const release = clock(job.activeReleaseAt)
  return `${owner}${subjectParticle(what)} ${status}입니다(${started ? `${started} 시작` : '시작 시각 미상'}${pages}).`
    + (!job.activeJobMine && job.activeScope === 'LOCAL' ? ' 이 서버의 실행기는 한 번에 하나만 실행합니다.' : '')
    + (job.activeJobMine ? ' 해당 작업을 중단하거나 끝난 뒤 다시 시작하세요.' : ' 끝나면 다시 시작할 수 있습니다.')
    + (release ? ` 응답이 없으면 ${release}에 자동으로 정리됩니다.` : '')
}
export function responseError(status: number, body: unknown): ApiError {
  const value = body && typeof body === 'object' ? body as Record<string, unknown> : {}
  const code = typeof value.code === 'string' && /^[A-Z][A-Z0-9_]{0,99}$/.test(value.code) ? value.code : `HTTP_${status}`
  const trace = typeof value.traceId === 'string' && /^[0-9a-f-]{36}$/i.test(value.traceId) ? value.traceId : undefined
  const details = safeDetails(value.details)
  // Never show arbitrary backend exception text or HTML (including proxy error pages).
  const base = serviceErrorMessages[code] || statusMessages[status] || '요청을 처리하지 못했습니다. 잠시 후 다시 시도해 주세요.'
  const blocker = describeActiveJob(details)
  return new ApiError(code, blocker ? `${base} ${blocker}` : base, status, trace, details)
}
let refreshPending: Promise<boolean> | undefined
async function refreshSession(): Promise<boolean> {
  if (!refreshPending) {
    const refresh = async () => {
      const current = await globalThis.fetch('/api/auth/me', { credentials: 'same-origin' })
      if (current.ok) return true
      if (current.status !== 401) throw responseError(current.status, undefined)
      const response = await globalThis.fetch('/api/auth/refresh', {
        method: 'POST', credentials: 'same-origin', headers: { 'Content-Type': 'application/json', 'X-AutoTest-Web': '1' }, body: '{}',
      })
      if (!response.ok && response.status !== 401) throw responseError(response.status, undefined)
      return response.ok
    }
    // Serialize refresh rotation across tabs as well as concurrent requests in this tab.
    refreshPending = (typeof navigator !== 'undefined' && navigator.locks
      ? navigator.locks.request('autotest:refresh', refresh) : refresh()).finally(() => { refreshPending = undefined })
  }
  return refreshPending
}
export async function apiFetch(input: RequestInfo | URL, init?: RequestInit): Promise<Response> {
  let response: Response
  const headers = new Headers(init?.headers ?? (input instanceof Request ? input.headers : undefined))
  headers.set('X-AutoTest-Web', '1')
  const options = { ...init, headers, credentials: 'same-origin' as const }
  const url = input instanceof Request ? input.url : String(input)
  const authAction = /\/api\/auth\/(login|refresh)(?:\?|$)/.test(url)
  const retryInput = input instanceof Request ? input.clone() : input
  try {
    response = await globalThis.fetch(input, options)
    if (response.status === 401 && !authAction && await refreshSession()) response = await globalThis.fetch(retryInput, options)
  }
  catch (error) {
    if (error instanceof ApiError) throw error
    if (error instanceof Error && error.name === 'AbortError') throw error
    if (error instanceof Error && error.name === 'TimeoutError') throw new ApiError('NETWORK_TIMEOUT', '응답 대기 시간이 초과되었습니다. 처리 상태를 확인한 뒤 다시 시도해 주세요.')
    throw new ApiError('NETWORK_UNAVAILABLE', '서버에 연결할 수 없습니다. 서버 실행 상태 또는 네트워크를 확인해 주세요.')
  }
  if (!response.ok) {
    if (response.status === 401 && !authAction && typeof window !== 'undefined') window.dispatchEvent(new Event('autotest:auth-required'))
    let body: unknown
    try { body = await response.json() } catch { body = undefined }
    throw responseError(response.status, body)
  }
  return response
}
