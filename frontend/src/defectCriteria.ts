// 결함 기준 이름과 묶음·표시 이름. 원본: manual-review-service/defect-criteria.md 4.1~4.3(+ 4.6 업체 요청, 기준 외 후보).
// 기준 파일의 번호나 이름을 바꾸면 이 파일도 함께 고친다.

export const criterionNames: Record<string, string> = {
  'D-DOC-01': '사용자취급설명서 미제공',
  'D-DOC-02': '제품설명서 미제공 또는 필수 항목 누락',
  'D-DOC-03': '목차 미제공',
  'D-DOC-04': '잘못된 목차 정보',
  'D-DOC-05': '제품 용도·업무 정보 미제공',
  'D-DOC-06': '인도 항목 정보 미제공',
  'D-DOC-07': '공급자 정보 미제공',
  'D-DOC-08': '지원 정보 미제공',
  'D-DOC-09': '유지보수 정보 미제공',
  'D-DOC-10': '장비 사양 정보 미제공',
  'D-DOC-11': '설치 수행자 정보 미제공',
  'D-DOC-12': '문제해결 정보 미제공',
  'D-DOC-13': '용어 정보 미제공',
  'D-DOC-14': '유지보수성 정보 미제공',
  'D-DOC-15': '보안 운영 정보 미제공',
  'D-DOC-16': '용어·띄어쓰기·오탈자',
  'D-DOC-17': '기능 정보 미제공',
  'D-DOC-18': '입력·업로드 제약 정보 미제공',
  'D-DOC-19': '지원 종료 SW 표기',
  'D-CON-01': '설명서와 프로그램 화면 불일치',
  'D-CON-02': '비일관적인 기능명',
  'D-CON-03': '용어 일관성 미흡',
  'D-CON-04': '언어 일관성 미흡',
  'D-CON-05': '검토 대상과 참고 자료 불일치',
  'D-CON-07': '매뉴얼 간 불일치',
  'D-CON-06': '제품 식별 정보 미제공·오표시',
  'D-UI-01': '도움말 미제공',
  'D-UI-02': '안내메시지 미제공',
  'D-UI-03': '잘못되거나 불명확한 안내메시지',
  'D-UI-04': '오조작 방지 미제공',
  'D-UI-05': '인터페이스 표시 미흡',
  'D-UI-06': '잘못된 마우스 포인터',
  'D-UI-07': '기능 정보 제공 미흡',
  'D-UI-08': '오류 페이지 미흡',
  'D-UI-09': '입력 제한 기능 오류',
  'D-FN-01': '기능 동작 오류',
  OTHER: '기준 외 후보',
  CHECKLIST: '문서 체크리스트',
  REQUEST: '업체 요청',
}

export type CriterionGroup = 'CHECKLIST' | 'TYPO' | 'CONTENT' | 'MENU' | 'EXECUTION' | 'REFERENCE_DIFF' | 'REQUEST' | 'EOL' | 'OTHER'

export const criterionGroupLabels: Record<CriterionGroup, string> = {
  CHECKLIST: '문서 체크리스트', TYPO: '오탈자·표기', CONTENT: '설명서 내용', MENU: '화면 불일치', EXECUTION: '실행 불일치',
  REFERENCE_DIFF: '참고 자료와 다름', REQUEST: '업체 요청', EOL: '지원 종료', OTHER: '기타',
}

const typoIds = new Set(['D-DOC-16', 'D-CON-02', 'D-CON-03', 'D-CON-04'])
const menuIds = new Set(['D-CON-01', 'D-CON-06', 'D-DOC-17', 'D-DOC-18'])

/** 기준 번호로 묶음을 정한다(겹치는 번호는 없다). 예전 형식 후보는 종류(type)로 정한다 */
export function criterionGroup(item: { type?: string; criterionId?: string }): CriterionGroup {
  const id = item.criterionId
  if (!id) return item.type === 'TYPO' ? 'TYPO' : item.type === 'EOL_SOFTWARE' ? 'EOL' : 'OTHER'
  if (id === 'REQUEST') return 'REQUEST'
  if (id === 'D-DOC-19') return 'EOL'
  if (id === 'CHECKLIST') return 'CHECKLIST'
  if (typoIds.has(id)) return 'TYPO'
  if (id === 'D-CON-05' || id === 'D-CON-07') return 'REFERENCE_DIFF'
  if (id === 'D-FN-01') return 'EXECUTION'
  if (menuIds.has(id) || /^D-UI-\d\d$/.test(id)) return 'MENU'
  if (/^D-DOC-(0[1-9]|1[0-5])$/.test(id)) return 'CONTENT'
  return 'OTHER'
}

export const qualityLabels: Record<string, string> = {
  FUNCTIONAL_SUITABILITY: '기능적합성', PERFORMANCE_EFFICIENCY: '성능효율성', COMPATIBILITY: '호환성',
  USABILITY: '사용성', RELIABILITY: '신뢰성', SECURITY: '보안성', MAINTAINABILITY: '유지보수성',
  PORTABILITY: '이식성', GENERAL_REQUIREMENTS: '일반적 요구사항',
}

export const severityLabels: Record<string, string> = { H: '높음(H)', M: '보통(M)', L: '낮음(L)' }

// SUMMARY 는 예전 시험 세트 요약 기반 후보를 보여 주기 위한 이름이다(새 후보에는 나오지 않는다)
export const sourceLabels: Record<string, string> = { CLAUDE: 'Claude', CODE: '코드', SUMMARY: '예전 시험 세트 요약' }

export const roleLabels: Record<string, string> = {
  AGREEMENT: '시험합의서', FUNCTION_LIST: '기능리스트', MANUAL: '사용자 매뉴얼', CONSULTATION: '상담서',
  PRODUCT_INFO: '제품 정보 기재사항', PRODUCT_DESCRIPTION: '제품설명서',
}

export const unverifiedReasonLabels: Record<string, string> = {
  NO_VERIFIED_EVIDENCE: '근거 인용을 원문에서 확인하지 못함',
  NO_DOCUMENT_EVIDENCE: '설명서 근거 없음',
  PROGRAM_EVIDENCE_REQUIRED: '프로그램 근거 필요',
  TYPO_NOT_IN_QUOTE: '오탈자 원문이 인용에 없음',
  OUT_OF_SCOPE: '선택하지 않은 검사 범위',
}
