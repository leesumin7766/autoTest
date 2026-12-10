import { useEffect, useRef } from 'react'

const endpoints = [
  ['POST', '/api/auth/login', '로그인', '사용자 이름과 비밀번호'],
  ['POST', '/api/auth/refresh', '세션 갱신', '유효한 갱신 토큰'],
  ['GET', '/api/auth/me', '현재 계정 조회', '로그인'],
  ['POST', '/api/auth/logout', '로그아웃', '로그인'],
  ['POST', '/api/auth/users', '계정 생성', '관리자'],
  ['POST', '/api/auth/users/{id}/password', '비밀번호 재설정', '관리자'],
  ['POST', '/api/auth/users/{id}/disable', '계정 비활성화', '관리자'],
  ['GET', '/api/submissions/{id}', '접수 건 조회', '로그인 · 작업 소유자'],
]

export function ApiDirectory({ onClose }: { onClose: () => void }) {
  const dialog = useRef<HTMLDialogElement>(null)
  useEffect(() => {
    const element = dialog.current
    element?.showModal()
    return () => element?.close()
  }, [])
  return <dialog ref={dialog} className="api-directory" aria-labelledby="api-title"
    onCancel={event => { event.preventDefault(); onClose() }}>
    <header><h2 id="api-title">API 관리</h2><button autoFocus className="quiet-button" onClick={onClose}>닫기</button></header>
    <div className="api-table-scroll"><table>
      <caption>인증 및 주요 업무 API</caption>
      <thead><tr><th>기능</th><th>메서드 · 경로</th><th>인증 조건</th></tr></thead>
      <tbody>{endpoints.map(([method, path, label, access]) =>
        <tr key={path}><td>{label}</td><td><code>{method} {path}</code></td><td>{access}</td></tr>)}</tbody>
    </table></div>
    <h3>화면 이동</h3><p>로그인이 필요한 화면은 <code>/login</code>으로 이동합니다. 로그인하면 요청했던 화면으로 돌아가며, 로그아웃하면 로그인 화면으로 이동합니다.</p>
  </dialog>
}
