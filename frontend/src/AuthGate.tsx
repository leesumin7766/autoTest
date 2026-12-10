import { useEffect, useState, type FormEvent } from 'react'
import App from './App'
import { Link, Navigate, useLocation, useNavigate } from 'react-router-dom'
import { ApiDirectory } from './ApiDirectory'
import { Wordmark } from './Wordmark'
import { apiFetch, ApiError } from './apiFetch'

type User = { memberId: number; username: string; displayName: string; roles: string[] }

export function AuthGate() {
  const location = useLocation()
  const navigate = useNavigate()
  const [user, setUser] = useState<User | null>(null)
  const [loading, setLoading] = useState(true)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [checkError, setCheckError] = useState('')
  const [attempt, setAttempt] = useState(0)
  useEffect(() => {
    let active = true
    void apiFetch('/api/auth/me').then(response => response.json()).then(value => { if (active) setUser(value) })
      .catch(reason => { if (active && !(reason instanceof ApiError && reason.status === 401)) setCheckError(reason.message) })
      .finally(() => { if (active) setLoading(false) })
    return () => { active = false }
  }, [attempt])
  useEffect(() => {
    if (!user) return
    const expired = () => { setUser(null); setError('세션이 만료되었습니다. 다시 로그인해 주세요.') }
    window.addEventListener('autotest:auth-required', expired)
    return () => window.removeEventListener('autotest:auth-required', expired)
  }, [user])
  async function login(event: FormEvent<HTMLFormElement>) {
    event.preventDefault(); setBusy(true); setError('')
    const form = event.currentTarget
    const data = new FormData(form)
    try {
      const response = await apiFetch('/api/auth/login', { method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ username: data.get('username'), password: data.get('password'), client: 'web' }) })
      const value = await response.json(); form.reset(); setUser(value)
      try { localStorage.removeItem('autotest:last-member:v1') } catch { /* Storage is optional. */ }
    } catch (reason) {
      if (reason instanceof ApiError && reason.status === 401) setError('사용자 이름과 비밀번호를 확인해 주세요.')
      else setError(reason instanceof Error ? reason.message : '로그인하지 못했습니다.')
    }
    finally { setBusy(false) }
  }
  async function logout() {
    setBusy(true); setError('')
    try { await apiFetch('/api/auth/logout', { method: 'POST' }); setUser(null); navigate('/login', { replace: true }) }
    catch (reason) { setError(reason instanceof Error ? reason.message : '로그아웃하지 못했습니다.') }
    finally { setBusy(false) }
  }
  const loginPage = location.pathname === '/login' || location.pathname === '/login/'
  if (!loading && !checkError) {
    if (!user && !loginPage) return <Navigate to="/login" replace state={{ from: location.pathname + location.search + location.hash }} />
    if (user && loginPage) {
      const from = location.state?.from
      const internal = typeof from === 'string' && from.startsWith('/') && !from.startsWith('//') && !from.includes('\\') && !/^\/login\/?([?#]|$)/.test(from)
      return <Navigate to={internal ? from : '/'} replace />
    }
    const admin = user?.roles.includes('ADMIN')
    const directory = location.pathname.replace(/\/$/, '') === '/admin/apis'
    if (user && directory && !admin) return <Navigate to="/" replace />
    if (user) return <><App key={user.memberId} memberId={String(user.memberId)} sessionControls={
      <div className="auth-session"><span>{user.displayName} ({user.username})</span>
        {admin && <Link className="quiet-button" to="/admin/apis">API 관리</Link>}
        <button className="quiet-button" type="button" disabled={busy} onClick={() => void logout()}>로그아웃</button>
        {error && <span role="alert">{error}</span>}</div>
    } />{directory && admin && <ApiDirectory onClose={() => navigate('/', { replace: true })} />}</>
  }
  return <div className="workspace auth-layout"><header className="topbar"><Wordmark /></header>
    <main className="auth-card">
    {loading ? <p role="status">로그인 상태를 확인하고 있습니다.</p> : checkError ? <>
      <p role="alert">{checkError}</p><button className="quiet-button" onClick={() => { setCheckError(''); setLoading(true); setAttempt(value => value + 1) }}>다시 시도</button>
    </> : <><h1>autoTest 로그인</h1><p>관리자가 발급한 계정으로 로그인하세요.</p>
    <form onSubmit={event => void login(event)}>
      <label>사용자 이름<input name="username" autoComplete="username" required maxLength={64} disabled={busy} /></label>
      <label>비밀번호<input name="password" type="password" autoComplete="current-password" required disabled={busy} /></label>
      {error && <p role="alert">{error}</p>}
      <button className="primary-button" type="submit" disabled={busy}>{busy ? '로그인 중…' : '로그인'}</button>
    </form></>}</main></div>
}
