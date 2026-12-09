const errorMessages: Record<string, string> = {
  LOGIN_FAILED: '로그인에 실패했습니다. 계정과 로그인 성공 기준을 확인해 주세요.',
  LOGIN_CONFIRMATION_REQUIRED: '로그인 성공 URL 또는 확인 요소를 지정해 주세요.',
  LOGIN_METHOD_UNSUPPORTED: '현재 자동 실행은 일반 로그인·Basic 인증·로그인 없음만 지원합니다.',
  TARGET_UNREACHABLE: '실행 PC에서 대상 주소에 접속할 수 없습니다. URL·포트·네트워크를 확인해 주세요.',
  CERTIFICATE_ERROR: '대상 사이트 인증서를 신뢰할 수 없습니다. 실행 PC의 인증서 구성을 확인해 주세요.',
  PAGE_LOAD_TIMEOUT: '설정한 최대 대기 시간 안에 페이지 로딩이 끝나지 않았습니다.',
  AGENT_DISCONNECTED: '실행기 연결이 끊기거나 작업 대기 시간이 만료되었습니다.',
  AGENT_UPDATE_REQUIRED: '원격 실행기를 새 패키지로 업데이트해 주세요. 이어서 수집·세션 로그인 같은 새 기능에 필요합니다. 기존 화면은 보존되어 있습니다.',
  DOCUMENT_VERSION_MISMATCH: '문서가 변경되었습니다. 검증과 설정 저장을 다시 진행해 주세요.',
  NO_PAGES_CAPTURED: '설정한 범위에서 수집할 화면을 찾지 못했습니다.',
  CAPTURE_TOO_LARGE: '스크린샷이 화면별 저장 한도를 초과했습니다.',
  CRAWL_FAILED: '화면 수집을 완료하지 못했습니다. 로그인 설정과 실행기를 확인해 주세요.',
  CRAWL_LANGUAGE_RESTART_REQUIRED: '이전 수집과 화면 언어가 달라 이어서 수집하지 않았습니다. 기존 화면은 보존됩니다. 새 수집을 시작해 주세요.',
  LOGIN_NOT_CONFIRMED: '로그인 성공을 확실히 확인하지 못했습니다. 고급 설정에서 성공 URL 또는 확인 요소를 지정해 주세요.',
  LOCAL_RUNNER_UNAVAILABLE: '현재 서버의 Playwright 실행기에 연결할 수 없습니다.',
  CONNECTION_SCOPE_BLOCKED: '다른 사이트로 이동하거나 허용 범위를 벗어났습니다. 고급 설정의 허용 사이트를 확인해 주세요.',
  SESSION_EXPIRED: '저장된 세션으로 로그인 상태가 아닙니다. 세션이 만료됐을 수 있습니다. 원격 PC에서 직접 로그인해 세션을 다시 받거나, 요청 헤더·쿠키를 새로 넣어 주세요.',
  SESSION_CAPTURE_CANCELED: '직접 로그인이 취소됐습니다. 브라우저 창이 닫혔거나 10분 안에 "로그인 완료" 버튼을 누르지 않았습니다.',
  LOGIN_REQUEST_BLOCKED: '로그인 버튼이 다른 사이트로 로그인 요청을 보내 막았습니다. 그 사이트가 이 제품의 로그인 서버라면 허용 사이트에 추가해 주세요.',
  LOGIN_REJECTED: '제품 서버가 계정을 거절했습니다. 아이디·비밀번호를 확인해 주세요(앞뒤 공백·따옴표·백틱이 함께 복사되지 않았는지도 확인).',
  LOGIN_SESSION_LOST: '수집 도중 로그인이 풀려 로그인 화면으로 돌아갔습니다. 지금까지 모은 화면은 보존됩니다. 로그아웃·세션 만료를 일으키는 메뉴를 제외 경로에 넣고 이어서 수집해 주세요.',
  LOGIN_SELECTOR_INVALID: '고급 로그인 설정의 입력칸·버튼 칸에 HTML이 들어 있습니다. 비워 두거나 CSS 선택자(예: input[type="email"])를 넣어 주세요.',
}
export const browserCheckMessage = (code: string | null, blockedHost?: string | null) => (errorMessages[code || ''] || '테스트를 완료하지 못했습니다.')
  + (blockedHost ? ` (막힌 사이트: ${blockedHost})` : '')

