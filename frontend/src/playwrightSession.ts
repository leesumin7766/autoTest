/**
 * 세션 로그인(SSO·2단계 인증·보안문자)의 비밀값. 요청 헤더(`이름: 값` 줄)와 브라우저 세션 JSON
 * (Playwright storageState 또는 쿠키 배열)을 서버 형식 {headers, cookies, origins} 로 바꾼다. 둘 다 비면 ''
 */
export function sessionSecret(headerText: string, stateText: string): string {
  const headers: Record<string, string> = {}
  for (const line of headerText.split(/\r?\n/)) {
    if (!line.trim()) continue
    const at = line.indexOf(':')
    if (at <= 0) throw new Error(`요청 헤더는 "이름: 값" 형식으로 한 줄에 하나씩 넣어 주세요: ${line.slice(0, 40)}`)
    headers[line.slice(0, at).trim()] = line.slice(at + 1).trim()
  }
  let cookies: unknown[] = [], origins: unknown[] = []
  if (stateText.trim()) {
    let state: unknown
    try { state = JSON.parse(stateText) } catch { throw new Error('브라우저 세션은 JSON(쿠키 배열 또는 storageState)으로 넣어 주세요.') }
    if (Array.isArray(state)) cookies = state
    else if (state && typeof state === 'object') {
      const value = state as { cookies?: unknown[]; origins?: unknown[] }
      cookies = Array.isArray(value.cookies) ? value.cookies : []; origins = Array.isArray(value.origins) ? value.origins : []
    }
  }
  if (!Object.keys(headers).length && !cookies.length && !origins.length) return ''
  return JSON.stringify({ headers, cookies, origins })
}
/** 인증서 정책 조회처럼 주소를 다른 요청의 query 로 보낼 때는 토큰이 남지 않게 query 를 뺀다 */
export const withoutQuery = (value: string) => { try { const url = new URL(value.trim()); url.search = ''; url.hash = ''; return url.href } catch { return value.trim() } }
