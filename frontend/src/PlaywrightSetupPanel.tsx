import { apiFetch as fetch } from './apiFetch'
import { browserCheckMessage } from './browserCheckMessages'
import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react'
import { PreflightWarningDetails, type PreflightDiagnostics, type PreflightWarning } from './PreflightWarningDetails'
import { RemoteCrawlPanel, type BrowserCheck, type BrowserExecutionHandle, type CheckType } from './RemoteCrawlPanel'
import { sessionSecret, withoutQuery } from './playwrightSession'

type LoginMethod = 'NONE' | 'FORM_AUTO' | 'BASIC_AUTH' | 'MANUAL' | 'SSO' | 'OTHER'
export type Automation = {
  productVersion: string; loginUrl: string; username: string
  usernameSelector: string; passwordSelector: string; submitSelector: string
  successUrl: string; successSelector: string; allowedOrigins: string[]
  includePaths: string[]; excludePaths: string[]; maxPages: number; maxDepth: number
  maxDurationSeconds: number; viewportWidth: number; viewportHeight: number; pageLoadTimeoutSeconds: number; ignoreHTTPSErrors: boolean
}
export type Setup = {
  targetUrl: string; loginMethod: LoginMethod; loginInstructions: string; testAccountLabel: string
  crawlScopeNotes: string; testDataNotes: string; testEnvironmentConfirmed: boolean
  stale: boolean; status: string; automation: Automation; passwordConfigured: boolean
}
type Preflight = {
  decision: 'BLOCKED' | 'READY_WITH_WARNINGS' | 'READY'; warnings: PreflightWarning[]
  diagnostics?: PreflightDiagnostics; generationGate?: { allowed: boolean }
}
type Props = { active?: boolean; submissionId: string; memberId: string; deliveryStatus: string; preflight: Preflight | null }
export const automationDefaults: Automation = {
  productVersion: '', loginUrl: '', username: '', usernameSelector: '', passwordSelector: '', submitSelector: '',
  successUrl: '', successSelector: '', allowedOrigins: [], includePaths: [], excludePaths: ['/logout*', '/signout*'],
  maxPages: 500, maxDepth: 10, maxDurationSeconds: 3000, viewportWidth: 1440, viewportHeight: 900, pageLoadTimeoutSeconds: 60, ignoreHTTPSErrors: false,
}
const emptySetup: Setup = {
  targetUrl: '', loginMethod: 'FORM_AUTO', loginInstructions: '', testAccountLabel: '', crawlScopeNotes: '',
  testDataNotes: '', testEnvironmentConfirmed: false, stale: false, status: 'CONFIGURED',
  automation: automationDefaults, passwordConfigured: false,
}

export function PlaywrightSetupPanel({ submissionId, memberId, deliveryStatus, preflight, active = true }: Props) {
  const [setup, setSetup] = useState<Setup>(emptySetup)
  const [password, setPassword] = useState('')
  const [sessionHeaders, setSessionHeaders] = useState('')
  const [sessionState, setSessionState] = useState('')
  const [capturing, setCapturing] = useState(false)
  const [loaded, setLoaded] = useState(false)
  const [saving, setSaving] = useState(false)
  const [saved, setSaved] = useState(false)
  const [dirty, setDirty] = useState(false)
  const [error, setError] = useState('')
  const [mode, setMode] = useState<'LOCAL' | 'REMOTE'>('LOCAL')
  const [checks, setChecks] = useState<Partial<Record<CheckType, BrowserCheck>>>({})
  const [checkErrors, setCheckErrors] = useState<Partial<Record<CheckType, string>>>({})
  const [checking, setChecking] = useState(false)
  const [tlsPolicyLoading, setTlsPolicyLoading] = useState(false)
  const [tlsPolicyError, setTlsPolicyError] = useState('')
  const execution = useRef<BrowserExecutionHandle>(null)
  const invalidate = (type: 'ALL' | 'LOGIN' = 'ALL') => {
    execution.current?.invalidate(type)
    setChecks(current => type === 'ALL' ? {} : { CONNECTION: current.CONNECTION })
    setCheckErrors(current => type === 'ALL' ? {} : { CONNECTION: current.CONNECTION })
  }
  const ready = deliveryStatus === 'DELIVERED' && ['READY', 'READY_WITH_WARNINGS'].includes(preflight?.decision ?? '')
    && preflight?.generationGate?.allowed !== false
  const automatic = setup.loginMethod === 'FORM_AUTO' || setup.loginMethod === 'BASIC_AUTH'
  const sessionLogin = setup.loginMethod === 'SSO'
  // 회사 SSO 처럼 로그인 전에는 다른 사이트로 넘어가는 제품: 세션 로그인이면 그 연결 결과로도 다음 단계를 연다
  const connectionReady = checks.CONNECTION?.status === 'COMPLETED'
    || (sessionLogin && checks.CONNECTION?.status === 'FAILED' && checks.CONNECTION.errorCode === 'CONNECTION_SCOPE_BLOCKED')
  const endpoint = `/api/submissions/${submissionId}/playwright-setup`

  const load = useCallback(async (signal?: AbortSignal) => {
    const response = await fetch(endpoint, { headers: { 'X-Member-Id': memberId, 'Cache-Control': 'no-cache' }, signal })
    const body = await response.json() as { setup?: Setup | null; message?: string }
    if (!response.ok) throw new Error(body.message || 'Playwright 준비 설정을 불러오지 못했습니다.')
    if (signal?.aborted) return
    setSetup(body.setup ? { ...emptySetup, ...body.setup, automation: { ...automationDefaults, ...body.setup.automation } } : emptySetup)
    setPassword(''); setSessionHeaders(''); setSessionState(''); setSaved(Boolean(body.setup)); setDirty(false); setLoaded(true); setError('')
  }, [endpoint, memberId])
  useEffect(() => {
    if (!ready) { setLoaded(false); setPassword(''); return }
    if (!active || dirty) return
    const controller = new AbortController()
    void load(controller.signal).catch((failure: Error) => { if (!controller.signal.aborted) { setError(failure.message); setLoaded(false) } })
    return () => controller.abort()
  }, [ready, load, active])

  useEffect(() => {
    if (!ready || !loaded) return
    try { const url=new URL(setup.targetUrl); if(!['http:','https:'].includes(url.protocol))throw Error() }
    catch { setTlsPolicyLoading(false); setTlsPolicyError(''); return }
    const controller=new AbortController();setTlsPolicyLoading(true);setTlsPolicyError('')
    const timer=window.setTimeout(()=>{
      void fetch(`${endpoint}/tls-policy?targetUrl=${encodeURIComponent(withoutQuery(setup.targetUrl))}`,{headers:{'X-Member-Id':memberId},signal:controller.signal})
        .then(async response=>{if(!response.ok)throw Error('인증서 예외 설정을 조회하지 못했습니다. 아래 인증서 설정을 직접 확인해 주세요.');return response.json()})
        .then(value=>{if(controller.signal.aborted)return;setSetup(current=>({...current,automation:{...current.automation,ignoreHTTPSErrors:value.ignoreHTTPSErrors===true}}))})
        .catch(failure=>{if(!controller.signal.aborted)setTlsPolicyError(failure.message)})
        .finally(()=>{if(!controller.signal.aborted)setTlsPolicyLoading(false)})
    },250)
    return ()=>{controller.abort();window.clearTimeout(timer)}
  },[ready,loaded,endpoint,memberId,setup.targetUrl])

  const update = <K extends keyof Setup>(key: K, value: Setup[K]) => {
    if(key==='targetUrl'&&value!==setup.targetUrl) {
      setTlsPolicyLoading(true);setTlsPolicyError('')
      let sameOrigin=false;try{sameOrigin=new URL(String(value)).origin===new URL(setup.targetUrl).origin}catch{ /* Editing URL */ }
      if(!sameOrigin)setSetup(current=>({...current,automation:{...current.automation,ignoreHTTPSErrors:false}}))
    }
    setSetup(current => ({ ...current, [key]: value })); setDirty(true); invalidate(key === 'targetUrl' || key === 'testEnvironmentConfirmed' ? 'ALL' : 'LOGIN')
  }
  const updateAutomation = <K extends keyof Automation>(key: K, value: Automation[K]) => {
    if(key==='ignoreHTTPSErrors')setTlsPolicyError('')
    setSetup(current => ({ ...current, automation: { ...current.automation, [key]: value } })); setDirty(true); invalidate(key === 'allowedOrigins' || key === 'ignoreHTTPSErrors' ? 'ALL' : 'LOGIN')
  }
  const draft = () => ({ targetUrl: setup.targetUrl, loginMethod: setup.loginMethod,
    loginInstructions: setup.loginInstructions, testAccountLabel: setup.testAccountLabel, crawlScopeNotes: setup.crawlScopeNotes,
    testDataNotes: setup.testDataNotes, testEnvironmentConfirmed: setup.testEnvironmentConfirmed,
    automation: setup.automation, password: sessionLogin ? sessionSecret(sessionHeaders, sessionState) : automatic ? password : undefined })
  const runCheck = async (type: CheckType, capture = false) => {
    if(tlsPolicyLoading||tlsPolicyError)return
    setCheckErrors(current => ({ ...current, [type]: '' })); setChecking(true)
    try {
      if (!execution.current) throw new Error('실행 준비가 완료되지 않았습니다.')
      if (type === 'LOGIN') setCapturing(capture)
      // 직접 로그인: 원격 PC에 브라우저 창을 띄워 사용자가 로그인하고, 그 세션을 받아 온다
      await execution.current.runCheck(type, capture ? { ...draft(), password: JSON.stringify({ capture: true }) } : draft())
    }
    catch (failure) { setCheckErrors(current => ({ ...current, [type]: failure instanceof Error ? failure.message : '테스트 요청 실패' })); setChecking(false) }
  }
  const report = (type: CheckType) => {
    const check = checks[type]
    if (checkErrors[type]) return <p className="error-copy" role="alert">{checkErrors[type]}</p>
    if (!check) return null
    return <p role="status" className={check.status === 'FAILED' ? 'error-copy' : 'browser-check-result'}>
      {check.agentName} · {check.status === 'QUEUED' ? '실행 대기 중…' : check.status === 'RUNNING' ? type === 'LOGIN' && capturing ? '그 PC에 열린 브라우저 창에서 로그인한 뒤, 오른쪽 아래 "로그인 완료" 버튼을 눌러 주세요(최대 10분).' : '테스트 중…'
        : check.status === 'COMPLETED' ? type === 'CONNECTION' ? `연결 확인 · HTTP ${check.result?.httpStatus} · ${check.result?.elapsedMs}ms${(check.result?.httpStatus || 0) >= 400 ? ' (사이트 응답 상태를 확인해 주세요)' : ''}`
          : check.result?.sessionCaptured ? '직접 로그인 세션을 받았습니다. 설정을 저장하면 이 세션으로 수집·시험합니다.' : '로그인 정상 확인'
        : check.status === 'CANCELED' ? '테스트 중단' : browserCheckMessage(check.errorCode, check.result?.blockedHost)}
    </p>
  }
  const save = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault()
    if (!ready || saving || tlsPolicyLoading || tlsPolicyError) return
    setSaving(true); setError('')
    try {
      const response = await fetch(endpoint, {
        method: 'PUT', headers: { 'X-Member-Id': memberId, 'Content-Type': 'application/json' },
        body: JSON.stringify(draft()),
      })
      const body = await response.json() as { setup?: Setup; message?: string }
      if (!response.ok || !body.setup) throw new Error(body.message || '준비 설정을 저장하지 못했습니다.')
      setSetup(body.setup); setPassword(''); setSessionHeaders(''); setSessionState(''); setSaved(true); setDirty(false)
    } catch (failure) { setError(failure instanceof Error ? failure.message : '준비 설정 저장 실패') }
    finally { setSaving(false) }
  }
  const config = setup.automation

  return <section className="playwright-setup" aria-label="Playwright 실행 준비">
    <h2>Playwright 접속 · 로그인 확인</h2>
    <p className="playwright-flow">주소 입력 <span>→</span> 연결 테스트 <span>→</span> 로그인 테스트 <span>→</span> 화면 수집</p>
    <p className="playwright-description">기본은 현재 서버에서 실행합니다. 제품에 다른 PC에서만 접근할 수 있을 때 원격 실행 옵션을 켜세요.</p>
    {!ready && <div className="playwright-gate" role="status"><strong>{preflight?.decision === 'BLOCKED'
      ? 'Jev 검증이 차단되었습니다. 문서를 확인하고 다시 검증해 주세요.' : 'Jev 문서 검증이 통과되면 준비 설정을 입력할 수 있습니다.'}</strong></div>}
    {ready && <>
      {preflight && <PreflightWarningDetails warnings={preflight.warnings} diagnostics={preflight.diagnostics} />}
      {!loaded && !error && <p role="status">저장된 설정을 확인하고 있습니다…</p>}
      {loaded && <form className="playwright-setup-form" onSubmit={save} onInvalidCapture={event => {
        let parent = event.target as HTMLElement | null
        while (parent) { if (parent instanceof HTMLDetailsElement) parent.open = true; parent = parent.parentElement }
      }}>
        <details className="setup-section" open><summary>접속 주소 · 연결 테스트</summary>
        <fieldset disabled={saving || checking}>
          <legend>1. URL · 연결 테스트</legend>
          <label className="playwright-confirmation"><input type="checkbox" checked={mode === 'REMOTE'}
            onChange={event => { setMode(event.target.checked ? 'REMOTE' : 'LOCAL'); invalidate() }} />원격 PC에서 실행 (선택)</label>
          <small>{mode === 'LOCAL' ? '현재 서버의 Playwright가 접속합니다.' : '아래 원격 실행 옵션에서 접속 가능한 PC를 선택하세요. 테스트도 그 PC에서 수행합니다.'}</small>
          <label>화면 수집 시작 URL <input type="url" required maxLength={2048} value={setup.targetUrl}
            placeholder="https://test.example.com/dashboard" onChange={event => update('targetUrl', event.target.value)} /></label>
          <small>제품의 실제 http/https 주소를 입력하세요. 관리 서버나 PC의 IP를 바꿀 필요는 없습니다.</small>
          <small>Vercel 공유 링크처럼 <code>?…</code>가 붙은 주소도 그대로 넣을 수 있습니다. 이 주소를 먼저 열어 접근 권한을 받은 뒤 로그인 페이지로 이동합니다.</small>
          <label className="playwright-confirmation"><input type="checkbox" checked={setup.testEnvironmentConfirmed}
            onChange={event => update('testEnvironmentConfirmed', event.target.checked)} />접속·로그인·화면 수집 권한이 있는 테스트 환경과 계정입니다.</label>
          <label className="playwright-confirmation"><input type="checkbox" checked={config.ignoreHTTPSErrors} disabled={tlsPolicyLoading} onChange={event => updateAutomation('ignoreHTTPSErrors',event.target.checked)} />이 시험 환경의 인증서 오류 허용</label>
          <small role="status">{tlsPolicyLoading?'이 주소의 인증서 예외 설정 확인 중…':config.ignoreHTTPSErrors?'인증서 예외 적용 · 연결 테스트·로그인·화면 수집에 동일하게 사용합니다.':'인증서를 검증합니다. 예외는 이 시험 환경에만 적용할 수 있습니다.'}</small>
          {tlsPolicyError&&<p className="error-copy" role="alert">{tlsPolicyError}</p>}
          <div><button type="button" className="quiet-button" disabled={tlsPolicyLoading || !!tlsPolicyError || !setup.targetUrl.trim() || !setup.testEnvironmentConfirmed}
            onClick={() => void runCheck('CONNECTION')}>연결 테스트</button></div>
          {report('CONNECTION')}
          <details className="playwright-advanced"><summary>제품·계정 정보 (선택)</summary>
          <div className="playwright-grid">
            <label>제품 버전·빌드 <input maxLength={160} value={config.productVersion} placeholder="예: PrintChaser 2.0 · QA 빌드 2026.10"
              onChange={event => updateAutomation('productVersion', event.target.value)} /></label>
            <label>계정 이름·역할 <input maxLength={160} value={setup.testAccountLabel} placeholder="예: QA 관리자 · 관리자 권한"
              onChange={event => update('testAccountLabel', event.target.value)} /></label>
          </div>
          </details>
        </fieldset>
        </details>
        <details className="setup-section"><summary>로그인 정보 · 로그인 테스트</summary>
        <fieldset disabled={saving || checking}>
          <legend>2. 로그인 정보 · 로그인 테스트</legend>
          <label>로그인 방식 <select value={setup.loginMethod} onChange={event => {
            update('loginMethod', event.target.value as LoginMethod); setPassword(''); setSessionHeaders(''); setSessionState('')
          }}>
            <option value="FORM_AUTO">아이디·비밀번호로 자동 로그인</option>
            <option value="BASIC_AUTH">HTTP Basic 인증 (브라우저 인증창)</option>
            <option value="NONE">로그인 없음</option>
            <option value="SSO">세션 로그인 (SSO · 2단계 인증 · 보안문자 · 직접 로그인)</option>
            <option value="MANUAL">사용자가 직접 로그인</option>
            <option value="OTHER">기타 로그인</option>
          </select></label>
          {automatic && <>
            {setup.loginMethod === 'FORM_AUTO' && <label>로그인 페이지 URL (선택) <input type="url" maxLength={2048} value={config.loginUrl}
              placeholder="비워두면 시작 URL에서 로그인 화면으로 이동" onChange={event => updateAutomation('loginUrl', event.target.value)} /></label>}
            <div className="playwright-grid">
              <label>로그인 아이디 <input required maxLength={320} autoComplete="off" value={config.username}
                placeholder="테스트 계정 아이디 또는 이메일" onChange={event => updateAutomation('username', event.target.value)} /></label>
              <label>비밀번호 <input type="password" required={!setup.passwordConfigured} maxLength={4096} autoComplete="new-password" value={password}
                placeholder={setup.passwordConfigured ? '저장됨 · 변경할 때만 입력' : '테스트 계정 비밀번호'}
                onChange={event => { setPassword(event.target.value); setDirty(true); invalidate('LOGIN') }} /></label>
            </div>
            <small>비밀번호는 암호화해 저장하며 조회·문서 분석 결과에는 포함하지 않습니다. 저장된 경우 빈칸이면 기존 값을 유지합니다. 계정이나 로그인 사이트를 바꾸면 다시 입력하세요.</small>
            {setup.loginMethod === 'FORM_AUTO' && <details className="playwright-advanced">
              <summary>고급 로그인 설정 · 자동 인식이 어려운 화면</summary>
              <p>입력칸·로그인 버튼·로그인 완료를 자동 확인합니다. 성공 여부가 불확실할 때만 성공 URL 또는 확인 요소를 지정하세요.</p>
              <div className="playwright-grid">{([
                ['usernameSelector', '아이디 입력칸', 'input[name="username"]'],
                ['passwordSelector', '비밀번호 입력칸', 'input[type="password"]'],
                ['submitSelector', '로그인 버튼', 'button[type="submit"]'],
                ['successSelector', '로그인 성공 확인 요소', 'nav[aria-label="메인 메뉴"]'],
                ['successUrl', '로그인 성공 후 URL', 'https://test.example.com/dashboard'],
              ] as const).map(([key, label, hint]) => <label key={key}>{label}<input type={key === 'successUrl' ? 'url' : 'text'}
                maxLength={key === 'successUrl' ? 2048 : 500} value={config[key]} placeholder={`예: ${hint}`}
                onChange={event => updateAutomation(key, event.target.value)} /></label>)}</div>
              <small>성공 URL 또는 요소를 기준으로 로그인 완료를 확인하도록 준비합니다. 여러 화면을 거치는 로그인 절차는 아래 메모에 적어 주세요.</small>
            </details>}
          </>}
          {sessionLogin && <>
            <p>자동 로그인이 안 되는 제품(SSO·2단계 인증·보안문자, Vercel 보호 미리보기 등)은 로그인된 세션으로 접속합니다. 두 가지 중 편한 방법을 쓰세요.</p>
            <ol className="playwright-session-steps">
              <li><strong>직접 로그인해 세션 받기 (권장)</strong> — 위에서 "원격 PC에서 실행"을 켜고 실행 PC를 고른 뒤 아래 버튼을 누르세요. 그 PC에 브라우저 창이 열리면 평소처럼 로그인하고, 오른쪽 아래 <b>로그인 완료</b> 버튼을 누르면 허용 사이트의 쿠키·저장소만 받아 암호화해 둡니다.</li>
              <li><strong>세션 직접 넣기</strong> — 요청 헤더(예: <code>x-vercel-protection-bypass: …</code>, <code>Authorization: Bearer …</code>, <code>Cookie: …</code>)나 브라우저 세션 JSON을 아래에 붙여 넣으세요.</li>
            </ol>
            <label>요청 헤더 (선택, 한 줄에 <code>이름: 값</code>)<textarea rows={3} maxLength={200000} autoComplete="off" spellCheck={false} value={sessionHeaders}
              placeholder={setup.passwordConfigured ? '세션 저장됨 · 바꿀 때만 입력' : 'x-vercel-protection-bypass: 토큰\nCookie: session=…'}
              onChange={event => { setSessionHeaders(event.target.value); setDirty(true); invalidate('LOGIN') }} /></label>
            <label>브라우저 세션 JSON (선택, 쿠키 배열 또는 storageState)<textarea rows={3} maxLength={1000000} autoComplete="off" spellCheck={false} value={sessionState}
              placeholder={'[{"name":"session","value":"…","domain":"test.example.com"}]'}
              onChange={event => { setSessionState(event.target.value); setDirty(true); invalidate('LOGIN') }} /></label>
            <small>세션은 비밀번호처럼 암호화해 저장하며 화면·문서 분석 결과에 나오지 않습니다. 세션이 만료되면 다시 받아 주세요.</small>
          </>}
          {setup.loginMethod !== 'NONE' && <div className="playwright-actions"><button type="button" className="quiet-button"
            disabled={tlsPolicyLoading || !!tlsPolicyError || !connectionReady || !(automatic || sessionLogin)
              || (automatic && !setup.automation.username.trim()) || (automatic && !password && !setup.passwordConfigured)
              || (sessionLogin && !sessionHeaders.trim() && !sessionState.trim() && !setup.passwordConfigured)}
            onClick={() => void runCheck('LOGIN')}>로그인 테스트</button>
            {sessionLogin && <button type="button" className="quiet-button"
              disabled={tlsPolicyLoading || !!tlsPolicyError || !connectionReady || mode !== 'REMOTE'}
              title={mode !== 'REMOTE' ? '원격 PC에서 실행을 켜야 합니다. 그 PC에 브라우저 창이 열립니다.' : undefined}
              onClick={() => void runCheck('LOGIN', true)}>원격 PC에서 직접 로그인해 세션 받기</button>}</div>}
          {sessionLogin && mode !== 'REMOTE' && <small>직접 로그인은 원격 PC 실행기에서만 할 수 있습니다(서버에는 화면이 없습니다).</small>}
          {report('LOGIN')}
          {setup.loginMethod === 'NONE' && <p>로그인 없이 접속합니다. 연결 테스트 후 설정을 저장하면 수집할 수 있습니다.</p>}
          {['MANUAL', 'OTHER'].includes(setup.loginMethod) && <p className="playwright-assisted">이 방식은 자동 수집을 지원하지 않습니다. SSO·2단계 인증·보안문자가 있는 제품은 "세션 로그인"을 고르세요. 이 방식으로 저장하면 이전 비밀번호는 삭제됩니다.</p>}
          {setup.loginMethod === 'NONE' && setup.passwordConfigured && <p>저장하면 기존 로그인 비밀번호를 삭제합니다.</p>}
          <label>추가 로그인 절차 (선택)<textarea rows={2} maxLength={2000} value={setup.loginInstructions}
            placeholder="예: 조직 선택 → 아이디 입력 → 비밀번호 입력. MFA는 담당자 확인 필요."
            onChange={event => update('loginInstructions', event.target.value)} /></label>
          <small>비밀번호는 전용 입력란에만 입력하세요. 메모에 비밀번호·쿠키·토큰을 적지 마세요.</small>
        </fieldset>
        </details>
        <details className="setup-section"><summary>접속·로딩 설정</summary>
        <fieldset disabled={saving || checking}>
          <label>페이지 로딩 최대 대기 시간 (초)<input type="number" required min={1} max={60}
            value={config.pageLoadTimeoutSeconds} onChange={event => updateAutomation('pageLoadTimeoutSeconds', Number(event.target.value))} /></label>
          <small>기본·최대 60초. 각 화면에서 로딩을 기다리는 한도이며, 로딩이 끝나면 바로 수집합니다. 전체 수집 시간 한도는 별도입니다.</small>
        </fieldset>
        </details>
        <details className="playwright-advanced"><summary>고급 설정 · 수집 범위와 테스트 데이터</summary>
        <fieldset disabled={saving || checking}>
          <legend>3. 수집할 화면 범위</legend>
          <label>추가 허용 사이트 (한 줄에 하나)<textarea rows={2} value={config.allowedOrigins.join('\n')} maxLength={40000}
            placeholder={'https://login.example.com\nhttps://admin.example.com:8443'}
            onChange={event => updateAutomation('allowedOrigins', event.target.value.split('\n'))} /></label>
          <small>시작 URL의 사이트는 기본 포함합니다. 다른 로그인 사이트·관리 사이트는 주소와 포트만 추가하세요. 여기에는 계정정보·query parameter·fragment를 넣지 마세요.</small>
          <div className="playwright-grid">
            <label>포함 경로 (선택, 한 줄에 하나)<textarea rows={3} value={config.includePaths.join('\n')} maxLength={25000}
              placeholder={'/dashboard*\n/admin/*\n비워두면 허용 사이트 전체'} onChange={event => updateAutomation('includePaths', event.target.value.split('\n'))} /></label>
            <label>제외 경로 (한 줄에 하나)<textarea rows={3} value={config.excludePaths.join('\n')} maxLength={25000}
              placeholder={'/logout*\n/signout*\n/billing/*'} onChange={event => updateAutomation('excludePaths', event.target.value.split('\n'))} /></label>
          </div>
          <label>우선 수집할 메뉴·주의할 화면<textarea rows={2} maxLength={4000} value={setup.crawlScopeNotes}
            placeholder="예: 대시보드 → 작업 관리 → 설정. 삭제·결제·실제 작업 실행은 제외."
            onChange={event => update('crawlScopeNotes', event.target.value)} /></label>
          <details className="playwright-advanced"><summary>수집 한도·화면 크기</summary>
            <div className="playwright-grid">{([
              ['maxPages', '최대 화면 수', 1, 500], ['maxDepth', '최대 탐색 깊이', 1, 10],
              ['maxDurationSeconds', '최대 시간 (초)', 30, 3600], ['viewportWidth', '화면 너비 (px)', 320, 3840],
              ['viewportHeight', '화면 높이 (px)', 320, 2160],
            ] as const).map(([key, label, min, max]) => <label key={key}>{label}<input type="number" required min={min} max={max}
              value={config[key]} onChange={event => updateAutomation(key, Number(event.target.value))} /></label>)}</div>
          </details>
        </fieldset>
        <fieldset disabled={saving || checking}>
          <legend>4. 분석에 사용할 근거</legend>
          <div className="playwright-evidence"><span>기능리스트</span><span>제품 매뉴얼</span><span>수집할 스크린샷·화면 구조·URL</span></div>
          <p>화면별 스크린샷·구조·URL·이동 링크를 수집합니다. 문서와 수집 결과를 합쳐 메뉴트리·TC를 작성하는 분석 연결은 다음 단계입니다.</p>
          <label>테스트 데이터 준비 메모<textarea rows={2} maxLength={4000} value={setup.testDataNotes}
            placeholder="예: 조회 가능한 작업 2건, 관리자 권한 계정, 오류 메시지 확인용 빈 데이터"
            onChange={event => update('testDataNotes', event.target.value)} /></label>
        </fieldset>
        </details>
        {setup.stale && <p className="playwright-stale" role="status">문서가 변경되었습니다. 현재 검증 기준으로 설정을 다시 저장해 주세요.</p>}
        {saved && !dirty && !setup.stale && <p className="playwright-ready" role="status">설정을 저장했습니다. 아래에서 실행 PC를 연결하고 화면 수집을 시작할 수 있습니다.</p>}
        {dirty && <p role="status">저장하지 않은 변경사항이 있습니다.</p>}
        {error && <p className="error-copy" role="alert">{error}</p>}
        <div className="dialog-actions"><button className="primary-button" type="submit" disabled={saving || checking || tlsPolicyLoading || !!tlsPolicyError || !setup.testEnvironmentConfirmed}>
          {saving ? '저장 중…' : '로그인·화면 수집 설정 저장'}</button>
          <span className="playwright-not-run">저장 후 아래에서 화면 수집을 시작하세요.</span></div>
      </form>}
      {loaded && <RemoteCrawlPanel ref={execution} submissionId={submissionId} memberId={memberId} mode={mode}
        onChecks={setChecks} onBusyChange={setChecking}
        canStart={saved && !dirty && !setup.stale && !tlsPolicyLoading && !tlsPolicyError && connectionReady && (setup.loginMethod === 'NONE' || checks.LOGIN?.status === 'COMPLETED')} />}
    </>}
    {error && !loaded && <p className="error-copy" role="alert">{error} <button className="quiet-button"
      onClick={() => void load().catch((failure: Error) => setError(failure.message))}>다시 조회</button></p>}
  </section>
}
