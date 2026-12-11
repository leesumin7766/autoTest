import { apiFetch as fetch } from './apiFetch'
import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react'
import type { PreflightDiagnostics, PreflightWarning } from './PreflightWarningDetails'
import { RemoteCrawlPanel, type BrowserCheck, type BrowserExecutionHandle, type CheckType } from './RemoteCrawlPanel'
import { sessionSecret, withoutQuery } from './playwrightSession'
import { BrowserCheckDialog } from './BrowserCheckDialog'
import { HelpTip } from './HelpTip'
import { selectorFromHtml } from './loginSelector'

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
  const [dialogOpen, setDialogOpen] = useState(false)
  const [advancedOpen, setAdvancedOpen] = useState(false)
  const [selectorNote, setSelectorNote] = useState('')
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
  const needLogin = setup.loginMethod !== 'NONE'
  // 수집 시작을 막는 첫 번째 이유. 비어 있으면 시작할 수 있다
  const startBlock = !saved || setup.stale ? '설정을 저장하면 시작할 수 있습니다.' : dirty ? '바뀐 설정을 저장하세요.'
    : tlsPolicyLoading ? '인증서 정책을 확인하고 있습니다.' : tlsPolicyError ? '인증서 정책 오류를 먼저 해결하세요.'
    : !connectionReady ? '접속 테스트를 통과하면 시작할 수 있습니다.'
    : setup.loginMethod !== 'NONE' && checks.LOGIN?.status !== 'COMPLETED' ? '로그인까지 접속 테스트를 통과하면 시작할 수 있습니다.' : ''
  const hasSession = Boolean(sessionHeaders.trim() || sessionState.trim() || setup.passwordConfigured)
  const loginInputsReady = !needLogin || (automatic ? Boolean(setup.automation.username.trim() && (password || setup.passwordConfigured)) : sessionLogin ? hasSession || mode === 'REMOTE' : false)
  const runCheck = async (type: CheckType, capture = false) => {
    if(tlsPolicyLoading||tlsPolicyError)return false
    setCheckErrors(current => ({ ...current, [type]: '' })); setChecking(true)
    try {
      if (!execution.current) throw new Error('실행 준비가 완료되지 않았습니다.')
      if (type === 'LOGIN') setCapturing(capture)
      // 직접 로그인: 원격 PC에 브라우저 창을 띄워 사용자가 로그인하고, 그 세션을 받아 온다
      await execution.current.runCheck(type, capture ? { ...draft(), password: JSON.stringify({ capture: true }) } : draft())
      return true
    }
    catch (failure) { setCheckErrors(current => ({ ...current, [type]: failure instanceof Error ? failure.message : '테스트 요청 실패' })); setChecking(false); return false }
  }
  // 접속 테스트 하나로 접속 → (필요하면) 로그인까지 이어서 확인한다. 진행 과정은 팝업으로 보여 준다
  const chain = useRef<null | { capture: boolean; connectionJob?: string }>(null)
  const runTest = async (forceCapture = false) => {
    invalidate(); setDialogOpen(true)
    chain.current = needLogin ? { capture: sessionLogin && (forceCapture || !hasSession) } : null
    if (!await runCheck('CONNECTION')) chain.current = null
  }
  useEffect(() => {
    const next = chain.current, connection = checks.CONNECTION
    if (!next || !connection || ['QUEUED', 'RUNNING'].includes(connection.status) || next.connectionJob === connection.jobId) return
    next.connectionJob = connection.jobId
    chain.current = null
    if (connectionReady) void runCheck('LOGIN', next.capture)
  })
  const allowHost = (host: string) => {
    let protocol = 'https:'; try { protocol = new URL(setup.targetUrl).protocol } catch { /* default */ }
    const origin = `${protocol}//${host}`
    if (!config.allowedOrigins.includes(origin)) updateAutomation('allowedOrigins', [...config.allowedOrigins.filter(Boolean), origin])
    setDialogOpen(false); setAdvancedOpen(true)
  }
  const stageLabel = (type: CheckType) => {
    const check = checks[type]
    if (checkErrors[type]) return '오류'
    if (!check) return '안 함'
    return check.status === 'COMPLETED' ? '성공' : check.status === 'FAILED' ? '실패' : check.status === 'CANCELED' ? '중단' : '진행 중'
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
  const setSelector = (key: 'usernameSelector' | 'passwordSelector' | 'submitSelector' | 'successSelector', value: string) => {
    const { selector, converted } = selectorFromHtml(value)
    setSelectorNote(converted ? (selector ? `붙여 넣은 HTML을 선택자 ${selector}(으)로 바꿨습니다.` : '붙여 넣은 HTML에서 선택자를 만들지 못했습니다. 비워 두면 자동으로 찾습니다.') : '')
    updateAutomation(key, selector)
  }
  const lines = (value: string) => value.split('\n')
  const testBlocked = tlsPolicyLoading || !!tlsPolicyError || !setup.targetUrl.trim() || !setup.testEnvironmentConfirmed || !loginInputsReady

  return <section className="playwright-setup" aria-label="Playwright 실행 준비">
    <h2>1. 접속 설정</h2>
    {!ready && <div className="playwright-gate" role="status"><strong>{preflight?.decision === 'BLOCKED'
      ? '문서 검증이 차단되었습니다. 01 자료 등록에서 문서를 확인하고 다시 검증해 주세요.' : '01 자료 등록의 문서 검증이 끝나면 접속 설정을 입력할 수 있습니다.'}</strong></div>}
    {ready && <>
      {!loaded && !error && <p role="status">저장된 설정을 확인하고 있습니다…</p>}
      {loaded && <form className="playwright-setup-form" onSubmit={save} onInvalidCapture={event => {
        let parent = event.target as HTMLElement | null
        while (parent) { if (parent instanceof HTMLDetailsElement) parent.open = true; parent = parent.parentElement }
      }}>
        <fieldset disabled={saving || checking}>
          <label><span className="label-row">접속 주소 <HelpTip>제품을 처음 여는 주소입니다. Vercel 공유 링크처럼 <code>?…</code>가 붙은 주소도 그대로 넣으세요. 이 주소를 먼저 열어 접근 권한을 받은 뒤 로그인합니다.</HelpTip></span>
            <input type="url" required maxLength={2048} value={setup.targetUrl}
            placeholder="https://test.example.com/" onChange={event => update('targetUrl', event.target.value)} /></label>
          <label className="playwright-confirmation"><input type="checkbox" checked={needLogin} onChange={event => {
            update('loginMethod', event.target.checked ? 'FORM_AUTO' : 'NONE'); setPassword(''); setSessionHeaders(''); setSessionState('')
          }} />로그인이 필요한 제품</label>
          {needLogin && <div className="playwright-login-box">
            <label><span className="label-row">로그인 방법 <HelpTip>
              <b>아이디·비밀번호 자동 입력</b>: 로그인 화면에 계정을 넣고 로그인 버튼을 누릅니다.<br />
              <b>직접 로그인해 저장</b>: SSO·2단계 인증·보안문자처럼 자동 입력이 어려운 제품. 실행 PC에 브라우저 창이 열리면 직접 로그인하고, 그 로그인 상태를 저장해 수집·시험에 씁니다(원격 PC 실행 필요). 만료되면 다시 받습니다.<br />
              <b>브라우저 인증창</b>: 주소를 열 때 뜨는 아이디·비밀번호 창(HTTP Basic).</HelpTip></span>
              <select value={setup.loginMethod} onChange={event => {
                update('loginMethod', event.target.value as LoginMethod); setPassword(''); setSessionHeaders(''); setSessionState('')
              }}>
                <option value="FORM_AUTO">아이디·비밀번호 자동 입력</option>
                <option value="SSO">직접 로그인해 저장 (SSO · 2단계 인증 · 보안문자)</option>
                <option value="BASIC_AUTH">브라우저 인증창 (HTTP Basic)</option>
                {['MANUAL', 'OTHER'].includes(setup.loginMethod) && <option value={setup.loginMethod}>기타 (자동 수집 안 됨)</option>}
              </select></label>
            {setup.loginMethod !== 'BASIC_AUTH' && <div className="playwright-grid">
              <label><span className="label-row">로그인 화면 주소 <HelpTip>비워 두면 접속 주소에서 로그인 화면을 찾습니다.</HelpTip></span>
                <input type="url" maxLength={2048} value={config.loginUrl} placeholder="https://test.example.com/login" onChange={event => updateAutomation('loginUrl', event.target.value)} /></label>
              <label><span className="label-row">로그인 후 시작 주소 <HelpTip>로그인에 성공하면 도착하는 화면(예: 대시보드). 로그인 성공 판단에 쓰고, 화면 수집도 여기서 시작합니다. 접속 주소가 공개 홈페이지인 제품은 꼭 넣으세요.</HelpTip></span>
                <input type="url" maxLength={2048} value={config.successUrl} placeholder="https://test.example.com/dashboard" onChange={event => updateAutomation('successUrl', event.target.value)} /></label>
            </div>}
            {automatic && <div className="playwright-grid">
              <label>아이디 <input required maxLength={320} autoComplete="off" value={config.username}
                placeholder="테스트 계정 아이디 또는 이메일" onChange={event => updateAutomation('username', event.target.value)} /></label>
              <label><span className="label-row">비밀번호 <HelpTip>암호화해 저장하며 화면·분석 결과에 나오지 않습니다. 저장된 뒤에는 바꿀 때만 입력하세요.</HelpTip></span>
                <input type="password" required={!setup.passwordConfigured} maxLength={4096} autoComplete="new-password" value={password}
                placeholder={setup.passwordConfigured ? '저장됨 · 바꿀 때만 입력' : '테스트 계정 비밀번호'}
                onChange={event => { setPassword(event.target.value); setDirty(true); invalidate('LOGIN') }} /></label>
            </div>}
            {sessionLogin && <div className="playwright-session">
              <p>{setup.passwordConfigured ? '저장된 로그인 상태가 있습니다.' : '아직 저장된 로그인 상태가 없습니다.'} 접속 테스트를 누르면 실행 PC에 브라우저 창이 열립니다. 로그인한 뒤 오른쪽 아래 <b>로그인 완료</b>를 누르세요.</p>
              {mode !== 'REMOTE' && <p className="playwright-assisted">직접 로그인은 원격 PC 실행에서만 됩니다(서버에는 화면이 없습니다). 아래 "원격 PC에서 실행"을 켜세요.</p>}
              {setup.passwordConfigured && <button type="button" className="quiet-button" disabled={testBlocked || mode !== 'REMOTE' || checking}
                onClick={() => void runTest(true)}>다시 로그인해 저장</button>}
              <details className="playwright-advanced"><summary>로그인 정보 직접 넣기 (헤더·쿠키)</summary>
                <label>요청 헤더 (한 줄에 <code>이름: 값</code>)<textarea rows={3} maxLength={200000} autoComplete="off" spellCheck={false} value={sessionHeaders}
                  placeholder={setup.passwordConfigured ? '저장됨 · 바꿀 때만 입력' : 'x-vercel-protection-bypass: 토큰\nCookie: session=…'}
                  onChange={event => { setSessionHeaders(event.target.value); setDirty(true); invalidate('LOGIN') }} /></label>
                <label>브라우저 세션 JSON (쿠키 배열 또는 storageState)<textarea rows={3} maxLength={1000000} autoComplete="off" spellCheck={false} value={sessionState}
                  placeholder={'[{"name":"session","value":"…","domain":"test.example.com"}]'}
                  onChange={event => { setSessionState(event.target.value); setDirty(true); invalidate('LOGIN') }} /></label>
              </details>
            </div>}
            {['MANUAL', 'OTHER'].includes(setup.loginMethod) && <p className="playwright-assisted">이 방식은 자동 수집을 지원하지 않습니다. 위 목록에서 다른 방법을 고르세요.</p>}
            {setup.loginMethod === 'FORM_AUTO' && <details className="playwright-advanced"><summary>로그인 화면을 자동으로 못 찾을 때</summary>
              <div className="playwright-grid">{([
                ['usernameSelector', '아이디 입력칸', 'input[type="email"]'],
                ['passwordSelector', '비밀번호 입력칸', 'input[type="password"]'],
                ['submitSelector', '로그인 버튼', 'button[type="submit"]'],
                ['successSelector', '로그인 성공 표시 요소', 'nav a[href="/dashboard"]'],
              ] as const).map(([key, label, hint]) => <label key={key}>{label}<input maxLength={500} value={config[key]} placeholder={`예: ${hint}`}
                onChange={event => setSelector(key, event.target.value)} /></label>)}</div>
              {selectorNote && <small role="status">{selectorNote}</small>}
              <small>CSS 선택자를 넣습니다. 화면 요소 HTML을 붙여 넣으면 자동으로 선택자로 바꿉니다.</small>
              <label>로그인 절차 메모<textarea rows={2} maxLength={2000} value={setup.loginInstructions}
                placeholder="예: 조직 선택 → 아이디 → 비밀번호. (비밀번호·토큰은 적지 마세요)" onChange={event => update('loginInstructions', event.target.value)} /></label>
            </details>}
          </div>}
          <div className="playwright-options">
            <label className="playwright-confirmation"><input type="checkbox" checked={mode === 'REMOTE'}
              onChange={event => { setMode(event.target.checked ? 'REMOTE' : 'LOCAL'); invalidate() }} />원격 PC에서 실행
              <HelpTip>제품이 특정 PC(사내망 등)에서만 열리거나, 직접 로그인해 저장할 때 켭니다. 실행 PC는 아래에서 고릅니다. 끄면 현재 서버가 접속합니다.</HelpTip></label>
            <label className="playwright-confirmation"><input type="checkbox" checked={config.ignoreHTTPSErrors} disabled={tlsPolicyLoading} onChange={event => updateAutomation('ignoreHTTPSErrors', event.target.checked)} />인증서 오류 허용
              <HelpTip>사설 인증서를 쓰는 시험 환경에서만 켜세요. 접속·로그인·수집에 똑같이 적용됩니다.</HelpTip></label>
            <label className="playwright-confirmation"><input type="checkbox" checked={setup.testEnvironmentConfirmed} required
              onChange={event => update('testEnvironmentConfirmed', event.target.checked)} />접속·수집 권한이 있는 시험 환경과 계정입니다</label>
          </div>
          {tlsPolicyError && <p className="error-copy" role="alert">{tlsPolicyError}</p>}
          <div className="playwright-actions">
            <button type="button" className="primary-button" disabled={testBlocked || checking} onClick={() => void runTest()}>접속 테스트</button>
            {(checks.CONNECTION || checkErrors.CONNECTION) && <>
              <span className={`check-chip chip-${stageLabel('CONNECTION')}`}>접속 {stageLabel('CONNECTION')}</span>
              {needLogin && <span className={`check-chip chip-${stageLabel('LOGIN')}`}>로그인 {stageLabel('LOGIN')}</span>}
              <button type="button" className="quiet-button" onClick={() => setDialogOpen(true)}>과정 보기</button>
            </>}
          </div>
        </fieldset>
        <details className="playwright-advanced" open={advancedOpen} onToggle={event => setAdvancedOpen((event.target as HTMLDetailsElement).open)}>
          <summary>수집 범위·한도 (선택)</summary>
        <fieldset disabled={saving || checking}>
          <label><span className="label-row">추가 허용 사이트 (한 줄에 하나) <HelpTip>접속 주소의 사이트와 같은 회사 주소(예: app.example.com ↔ api.example.com)의 데이터 요청은 자동으로 허용합니다. 로그인 서버가 완전히 다른 사이트일 때만 주소와 포트를 넣으세요.</HelpTip></span>
            <textarea rows={2} value={config.allowedOrigins.join('\n')} maxLength={40000}
            placeholder={'https://login.example.com'} onChange={event => updateAutomation('allowedOrigins', lines(event.target.value))} /></label>
          <div className="playwright-grid">
            <label>포함 경로 (선택)<textarea rows={2} value={config.includePaths.join('\n')} maxLength={25000}
              placeholder={'/dashboard*'} onChange={event => updateAutomation('includePaths', lines(event.target.value))} /></label>
            <label>제외 경로<textarea rows={2} value={config.excludePaths.join('\n')} maxLength={25000}
              placeholder={'/logout*'} onChange={event => updateAutomation('excludePaths', lines(event.target.value))} /></label>
          </div>
          <div className="playwright-grid">{([
            ['maxPages', '최대 화면 수', 1, 500], ['maxDepth', '최대 탐색 깊이', 1, 10],
            ['maxDurationSeconds', '최대 시간 (초)', 30, 3600], ['pageLoadTimeoutSeconds', '화면 로딩 대기 (초)', 1, 60],
            ['viewportWidth', '화면 너비 (px)', 320, 3840], ['viewportHeight', '화면 높이 (px)', 320, 2160],
          ] as const).map(([key, label, min, max]) => <label key={key}>{label}<input type="number" required min={min} max={max}
            value={config[key]} onChange={event => updateAutomation(key, Number(event.target.value))} /></label>)}</div>
          <div className="playwright-grid">
            <label>제품 버전·빌드<input maxLength={160} value={config.productVersion} placeholder="예: 2.0 · QA 빌드 2026.10"
              onChange={event => updateAutomation('productVersion', event.target.value)} /></label>
            <label>계정 이름·역할<input maxLength={160} value={setup.testAccountLabel} placeholder="예: QA 관리자"
              onChange={event => update('testAccountLabel', event.target.value)} /></label>
          </div>
          <label>우선 수집할 메뉴·주의할 화면<textarea rows={2} maxLength={4000} value={setup.crawlScopeNotes}
            placeholder="예: 대시보드 → 작업 관리. 삭제·결제는 제외." onChange={event => update('crawlScopeNotes', event.target.value)} /></label>
          <label>테스트 데이터 메모<textarea rows={2} maxLength={4000} value={setup.testDataNotes}
            placeholder="예: 조회 가능한 작업 2건" onChange={event => update('testDataNotes', event.target.value)} /></label>
        </fieldset>
        </details>
        {setup.stale && <p className="playwright-stale" role="status">문서가 바뀌었습니다. 설정을 다시 저장해 주세요.</p>}
        {!needLogin && setup.passwordConfigured && <small>저장하면 기존 로그인 정보를 지웁니다.</small>}
        {error && <p className="error-copy" role="alert">{error}</p>}
        <div className="dialog-actions"><button className="primary-button" type="submit" disabled={saving || checking || tlsPolicyLoading || !!tlsPolicyError || !setup.testEnvironmentConfirmed}>
          {saving ? '저장 중…' : '설정 저장'}</button>
          <span className="playwright-not-run" role="status">{dirty ? '저장하지 않은 변경이 있습니다.' : saved && !setup.stale ? '저장됨' : ''}</span></div>
      </form>}
      <BrowserCheckDialog open={dialogOpen} onClose={() => setDialogOpen(false)} submissionId={submissionId} memberId={memberId}
        needLogin={needLogin} capturing={capturing} checks={checks} errors={checkErrors} onAllowHost={allowHost} />
      {loaded && <RemoteCrawlPanel ref={execution} submissionId={submissionId} memberId={memberId} mode={mode}
        onChecks={setChecks} onBusyChange={setChecking}
        blockReason={startBlock} />}
    </>}
    {error && !loaded && <p className="error-copy" role="alert">{error} <button className="quiet-button"
      onClick={() => void load().catch((failure: Error) => setError(failure.message))}>다시 조회</button></p>}
  </section>
}
