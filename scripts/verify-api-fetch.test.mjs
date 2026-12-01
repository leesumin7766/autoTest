// 오류 응답의 '막고 있는 작업' 정보(details)를 안전하게 읽고 사람이 읽을 안내로 바꾸는지 확인한다 (2026-11-30)
// 실행: node --experimental-strip-types --no-warnings --test scripts/verify-api-fetch.test.mjs
import test from 'node:test'
import assert from 'node:assert/strict'
import { responseError, describeActiveJob } from '../frontend/src/apiFetch.ts'

const soon = new Date(Date.now() + 10 * 60 * 1000).toISOString()

test('다른 사용자의 매뉴얼 검토는 누가·얼마나·언제 풀리는지 알려 준다', () => {
  const error = responseError(409, { code: 'MANUAL_REVIEW_BUSY', traceId: '00000000-0000-0000-0000-000000000000', details: {
    activeJobMine: false, activeStatus: 'PAUSING', activeStage: 'PAUSING', activeCurrentPage: 3, activeTotalPages: 12,
    activeStartedAt: new Date().toISOString(), activeReleaseAt: soon } })
  assert.equal(error.code, 'MANUAL_REVIEW_BUSY')
  assert.match(error.message, /^다른 매뉴얼을 분석 중입니다/)
  assert.match(error.message, /다른 사용자의 매뉴얼 검토가 중단 확인 중입니다/)
  assert.match(error.message, /3\/12쪽/)
  assert.match(error.message, /자동으로 정리됩니다/)
})

test('내 작업이면 파일 이름과 해야 할 일을 알려 준다', () => {
  const text = describeActiveJob({ activeJobMine: true, activeFilename: 'a.pdf', activeStatus: 'RUNNING', activeStage: 'EXTRACTING', activeStartedAt: new Date().toISOString() })
  assert.match(text, /내 'a.pdf' 매뉴얼 검토가 진행 중입니다/)
  assert.match(text, /중단하거나 끝난 뒤/)
})

test('로컬 실행기를 다른 사용자가 쓰면 한 번에 하나만 실행된다고 알려 준다', () => {
  const text = describeActiveJob({ activeJobMine: false, activeScope: 'LOCAL', activePurpose: 'LOGIN', activeStatus: 'RUNNING', activeStartedAt: new Date().toISOString() })
  assert.match(text, /다른 사용자의 로그인 테스트가 진행 중입니다/)
  assert.match(text, /한 번에 하나만/)
})

test('details 가 없거나 이상한 값이면 기존 문구만 보여 준다', () => {
  assert.equal(responseError(409, { code: 'MANUAL_REVIEW_BUSY' }).message, '다른 매뉴얼을 분석 중입니다. 완료 후 다시 시작해 주세요.')
  const error = responseError(409, { code: 'MANUAL_REVIEW_BUSY', details: { stack: 'java.lang.Exception', activeStatus: { nested: true }, activeFilename: 'x'.repeat(301) } })
  assert.equal(error.details, undefined)
  assert.equal(error.message, '다른 매뉴얼을 분석 중입니다. 완료 후 다시 시작해 주세요.')
})
