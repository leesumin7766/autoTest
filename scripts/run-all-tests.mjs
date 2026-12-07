#!/usr/bin/env node
// 전체 자동 테스트를 한 번에 실행한다 (2026-11-08).
//  - Java: 전용 Docker 네트워크에 일회용 테스트 DB(autotest_test)와 JDK 컨테이너를 띄워 gradle test (호스트 포트 사용 안 함), 끝나면 지운다
//  - crawler·ai-service·manual-review: 현재 compose 이미지로 일회용 컨테이너에서 실행(운영 컨테이너·볼륨은 건드리지 않음)
//  - 허브 API 스크립트 테스트, frontend lint·build
//  - live: 지금 떠 있는 구성의 배포본이 main 보다 오래됐는지, 실행 중 상태로 갇힌 작업이 있는지(읽기 전용)
// 사용: node scripts/run-all-tests.mjs [java crawler ai manual hub frontend live]  (생략하면 전부)
import { spawnSync } from 'node:child_process'
import { existsSync, readdirSync, readFileSync, rmSync } from 'node:fs'
import { join } from 'node:path'

const ROOT = new URL('..', import.meta.url).pathname.replace(/^\/([A-Za-z]:)/, '$1')
const DB_NAME = 'autotest-testdb-runall'
const TEST_NET = 'autotest-test-net'
const JDK_IMAGE = 'eclipse-temurin:21-jdk'
const isWin = process.platform === 'win32'

/** origin/main 에서도 실패하는 기존 문제. 새 실패와 구분해서 보여 준다 */
const KNOWN_JAVA_FAILURES = {
  'MenuTcGeneratorTest.fourProductSampleSheetsProduceIndependentTraceableTcWorkbooks': '사용자 sample 통합문서가 이 PC 에 없음'
}

function run(cmd, args, opts = {}) {
  const r = spawnSync(cmd, args, { cwd: ROOT, encoding: 'utf8', shell: isWin && !cmd.includes('docker'), maxBuffer: 256 * 1024 * 1024, ...opts })
  return { code: r.status ?? 1, out: `${r.stdout ?? ''}${r.stderr ?? ''}` }
}

function pause(sec) {
  Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, sec * 1000)
}

function composeImage(service) {
  const r = run('docker', ['compose', 'config', '--format', 'json'])
  if (r.code !== 0) throw new Error(`docker compose config 실패\n${r.out.slice(-500)}`)
  const config = JSON.parse(r.out.slice(r.out.indexOf('{')))
  const svc = config.services?.[service]
  if (!svc) throw new Error(`${service} 서비스를 찾지 못함 (프로필이 꺼져 있으면 COMPOSE_PROFILES 확인)`)
  if (svc.image) return svc.image
  // 기본 docker-compose.yml 은 build 만 있고 image 이름이 없다. compose 기본 이름(<프로젝트>-<서비스>, latest)과
  // 운영 구성 이름(:prod) 중 이 PC 에 있는 가장 최근 이미지를 쓴다
  const base = `${config.name}-${service}`
  const found = [`${base}:prod`, `${base}:latest`]
    .map((name) => ({ name, created: run('docker', ['image', 'inspect', name, '--format', '{{.Created}}']) }))
    .filter((c) => c.created.code === 0)
    .sort((a, b) => b.created.out.trim().localeCompare(a.created.out.trim()))
  return found[0]?.name ?? base
}

function imageExists(img) {
  return run('docker', ['image', 'inspect', img]).code === 0
}

/** node --test 출력의 tests/pass/fail */
function nodeCounts(out) {
  const n = (k) => Number((out.match(new RegExp(`^[#ℹ] ${k} (\\d+)`, 'm')) ?? [])[1] ?? NaN)
  return { total: n('tests'), pass: n('pass'), fail: n('fail') }
}

/** pytest 마지막 줄 */
function pytestCounts(out) {
  const line = out.trim().split('\n').reverse().find((l) => /\d+ (passed|failed)/.test(l)) ?? ''
  const g = (k) => Number((line.match(new RegExp(`(\\d+) ${k}`)) ?? [])[1] ?? 0)
  return { total: g('passed') + g('failed') + g('error'), pass: g('passed'), fail: g('failed') + g('error'), skip: g('skipped') }
}

const steps = {
  java() {
    // 테스트 DB 와 Gradle 을 모두 전용 Docker 네트워크 안에서 실행한다. 호스트 포트를 쓰지 않으므로
    // 이 PC 의 포트 바인딩 오류(EFAULT, 재시작 뒤 접속 거부)와 무관하다. 저장소는 컨테이너 안으로 복사해 빌드하고
    // 결과 XML 만 각 모듈의 build/test-results/test 로 되돌려 놓는다(Windows 빌드 산출물과 섞지 않음)
    const img = composeImage('db')
    run('docker', ['rm', '-f', DB_NAME])
    run('docker', ['network', 'rm', TEST_NET])
    const net = run('docker', ['network', 'create', '--internal', TEST_NET])
    if (net.code !== 0) return { ok: false, detail: `테스트 네트워크 생성 실패: ${net.out.slice(-200)}` }
    try {
      const db = run('docker', ['run', '-d', '--name', DB_NAME, '--network', TEST_NET, '-e', 'POSTGRES_USER=test', '-e', 'POSTGRES_PASSWORD=test', '-e', 'POSTGRES_DB=autotest_test', img, 'postgres', '-c', 'max_connections=400'])
      // 테스트마다 Spring 컨텍스트(연결 풀)가 따로 떠서 기본 100 연결을 넘는다
      if (db.code !== 0) return { ok: false, detail: `테스트 DB 시작 실패: ${db.out.slice(-300)}` }
      // postgres 이미지는 초기화용 임시 서버를 한 번 띄웠다가 다시 시작한다. '준비 완료' 로그가 두 번 나와야 본 서버다
      let ready = false
      for (let i = 0; i < 90 && !ready; i++) {
        ready = (run('docker', ['logs', DB_NAME]).out.match(/ready to accept connections/g) ?? []).length >= 2
        if (!ready) pause(1)
      }
      if (!ready) return { ok: false, detail: '테스트 DB 준비 시간 초과' }
      for (const mod of readdirSync(ROOT)) { const dir = join(ROOT, mod, 'build', 'test-results', 'test'); if (existsSync(dir)) rmSync(dir, { recursive: true, force: true }) }
      const script = [
        'set -e',
        "tar -C /src --exclude=./.git --exclude='*/node_modules' --exclude='*/build' --exclude=./.gradle --exclude=./frontend/dist -cf - . | tar -C /work -xf -",
        'cd /work',
        'set +e',
        'java -Xmx384m -cp gradle/wrapper/gradle-wrapper.jar org.gradle.wrapper.GradleWrapperMain test --continue --no-daemon -q --console=plain > /work/gradle.log 2>&1',
        'echo "gradle exit $?"',
        'tail -5 /work/gradle.log',
        "grep -m3 -E 'Compilation failed|compileJava|compileTestJava' /work/gradle.log || true",
        'for d in /work/*/build/test-results/test; do m=$(basename $(dirname $(dirname $(dirname $d)))); mkdir -p /src/$m/build/test-results/test && cp -r $d/. /src/$m/build/test-results/test/; done',
      ].join('\n')
      // Gradle 의존성은 볼륨에 보관해 두 번째부터 내려받지 않는다. 처음 한 번은 인터넷이 필요하다(내부 네트워크와 별도로 bridge 연결)
      const G = `${DB_NAME}-gradle`
      run('docker', ['rm', '-f', G])
      const created = run('docker', ['create', '--name', G, '--network', 'bridge', '-v', `${ROOT.replace(/\/$/, '')}:/src`, '-v', 'autotest-test-gradle-cache:/root/.gradle',
        '--tmpfs', '/work:exec,size=3g', '-e', 'GRADLE_OPTS=-Xmx384m', '-e', `AUTOTEST_TEST_DATABASE_URL=jdbc:postgresql://${DB_NAME}:5432/autotest_test`,
        '--entrypoint', 'sh', JDK_IMAGE, '-c', script])
      if (created.code !== 0) return { ok: false, detail: `Gradle 컨테이너 생성 실패(${JDK_IMAGE}): ${created.out.slice(-300)}` }
      try {
        run('docker', ['network', 'connect', TEST_NET, G])
        const gradle = run('docker', ['start', '-a', G])
        if (!/gradle exit \d+/.test(gradle.out)) return { ok: false, detail: `Gradle 실행 실패: ${gradle.out.slice(-500)}` }
        // 컴파일 실패 모듈은 결과 XML 이 없어 집계에서 조용히 빠진다. 통과로 보이지 않게 따로 실패 처리한다
        if (/Compilation failed|compileJava|compileTestJava/.test(gradle.out)) return { ok: false, detail: `컴파일 실패: ${gradle.out.slice(-500)}` }
      } finally { run('docker', ['rm', '-f', G]) }
    } finally {
      run('docker', ['rm', '-f', DB_NAME])
      run('docker', ['network', 'rm', TEST_NET])
    }
    // 모듈별 결과 XML 집계
    let total = 0, fail = 0, skip = 0
    const failed = []
    for (const mod of readdirSync(ROOT)) {
      const dir = join(ROOT, mod, 'build', 'test-results', 'test')
      if (!existsSync(dir)) continue
      for (const f of readdirSync(dir).filter((x) => x.endsWith('.xml'))) {
        const xml = readFileSync(join(dir, f), 'utf8')
        const head = xml.match(/<testsuite [^>]*>/)?.[0] ?? ''
        const a = (k) => Number(head.match(new RegExp(`${k}="(\\d+)"`))?.[1] ?? 0)
        total += a('tests'); fail += a('failures') + a('errors'); skip += a('skipped')
        for (const m of xml.matchAll(/<testcase name="([^"]+)" classname="([^"]+)"[^>]*>\s*<(failure|error)/g)) {
          failed.push(`${m[2].split('.').pop()}.${m[1].replace(/\(\)$/, '')}`)
        }
      }
    }
    const unknown = failed.filter((f) => !KNOWN_JAVA_FAILURES[f])
    const known = failed.filter((f) => KNOWN_JAVA_FAILURES[f]).map((f) => `${f} — ${KNOWN_JAVA_FAILURES[f]}`)
    return {
      ok: total > 0 && unknown.length === 0,
      detail: `${total}건 중 ${total - fail - skip} 통과, ${fail} 실패(기존 ${known.length}), ${skip} 건너뜀`,
      lines: [...unknown.map((f) => `새 실패: ${f}`), ...known.map((f) => `기존: ${f}`)]
    }
  },

  crawler() {
    const img = composeImage('crawler-service')
    if (!imageExists(img)) return { ok: false, detail: `이미지 없음: ${img} (docker compose build crawler-service)` }
    const r = run('docker', ['run', '--rm', '--network', 'none', '--entrypoint', 'node', img, '--test'])
    const c = nodeCounts(r.out)
    return { ok: r.code === 0 && c.fail === 0, detail: `${c.total}건 중 ${c.pass} 통과, ${c.fail} 실패`, lines: r.code === 0 ? [] : [r.out.slice(-800)] }
  },

  ai() {
    return pytestIn('ai-service', 'python -m pytest -q -p no:cacheprovider', 'ai-service')
  },

  manual() {
    // 매뉴얼 검토 서비스는 manual-review 프로필일 때만 구성·빌드한다(메모리가 작은 PC 에서는 끔). 없으면 건너뛴다
    const services = run('docker', ['compose', 'config', '--services']).out.split(/\s+/)
    if (!services.includes('manual-review-service')) return { ok: true, detail: '건너뜀 — manual-review 프로필이 꺼져 있음(COMPOSE_PROFILES=manual-review 로 켜면 실행)' }
    return pytestIn('manual-review-service', 'python -m pytest -q -p no:cacheprovider test_api.py test_claude_client.py test_summaries.py test_defect_review.py', 'manual-review-service')
  },

  hub() {
    const r = run(process.execPath, ['--test', 'scripts/verify-hub-api.test.mjs'], { shell: false })
    const c = nodeCounts(r.out)
    return { ok: r.code === 0 && c.fail === 0, detail: `${c.total}건 중 ${c.pass} 통과, ${c.fail} 실패` }
  },

  frontend() {
    const cwd = join(ROOT, 'frontend')
    const lint = run('npm', ['run', 'lint'], { cwd })
    const build = run('npm', ['run', 'build'], { cwd })
    // 서버 오류 코드 목록(TestManagementErrorCode)과 화면 안내 문구 목록이 같은지 확인
    const errors = run(process.execPath, ['--experimental-strip-types', '--no-warnings', 'scripts/verify-api-errors.mjs'], { shell: false })
    // 오류 응답의 '막고 있는 작업' 안내(apiFetch)
    const fetchTest = run(process.execPath, ['--experimental-strip-types', '--no-warnings', '--test', 'scripts/verify-api-fetch.test.mjs'], { shell: false })
    const fetchCounts = nodeCounts(fetchTest.out)
    const warnings = (lint.out.match(/^\S+:\d+:\d+: warning /gm) ?? []).length
    return { ok: lint.code === 0 && build.code === 0 && errors.code === 0 && fetchTest.code === 0, detail: `lint ${lint.code === 0 ? '통과' : '실패'}(경고 ${warnings}), build ${build.code === 0 ? '성공' : '실패'}, 오류 문구 ${errors.code === 0 ? '일치' : '불일치'}, 오류 안내 ${fetchCounts.pass}/${fetchCounts.total}`, lines: [...(build.code === 0 ? [] : [build.out.slice(-800)]), ...(errors.code === 0 ? [] : [errors.out.split('\n').filter(l => /^[+-] /.test(l)).slice(0, 10).join('\n')]), ...(fetchTest.code === 0 ? [] : [fetchTest.out.slice(-800)])] }
  },

  /**
   * 지금 떠 있는 서비스 점검(읽기 전용, 2026-11-30). 저장소 코드만 시험하면 놓치는 두 가지를 본다.
   *  1) 배포본이 main 보다 오래됨: 서비스 이미지가 그 서비스 코드의 마지막 커밋보다 먼저 만들어졌으면 수정이 배포되지 않은 것
   *  2) 갇힌 작업: '실행 중' 상태로 너무 오래 남아 다른 실행을 막는 작업(자동 정리 한도를 넘긴 것)
   * 실행 중인 구성이 없으면 건너뛴다
   */
  live() {
    const ps = run('docker', ['ps', '--format', '{{.Names}}\t{{.Label "com.docker.compose.project"}}\t{{.Label "com.docker.compose.service"}}\t{{.Image}}'])
    if (ps.code !== 0) return { ok: true, detail: '건너뜀 — docker 를 쓸 수 없음' }
    const containers = ps.out.trim().split('\n').filter(Boolean).map((l) => { const [name, project, service, image] = l.split('\t'); return { name, project, service, image } })
    const projects = [...new Set(containers.filter((c) => c.service === 'test-management-service').map((c) => c.project))]
    if (!projects.length) return { ok: true, detail: '건너뜀 — 실행 중인 구성 없음' }
    // 서비스별로 이미지에 들어가는 소스 경로
    const sources = {
      'test-management-service': ['test-management-service', 'common-lib', 'docker/java-service.Dockerfile'],
      'test-execution-service': ['test-execution-service', 'common-lib', 'docker/java-service.Dockerfile'],
      'report-service': ['report-service', 'common-lib', 'docker/java-service.Dockerfile'],
      'auth-service': ['auth-service', 'common-lib', 'docker/java-service.Dockerfile'],
      'api-gateway': ['api-gateway', 'common-lib', 'docker/java-service.Dockerfile'],
      'ai-service': ['ai-service'],
      'crawler-service': ['crawler-service'],
    }
    const problems = []
    let checked = 0
    for (const project of projects) {
      for (const c of containers.filter((x) => x.project === project && sources[x.service])) {
        const created = run('docker', ['inspect', c.name, '--format', '{{.Image}}']).out.trim()
        const built = Date.parse(run('docker', ['image', 'inspect', created, '--format', '{{.Created}}']).out.trim())
        const last = run('git', ['log', '-1', '--format=%H %cI %s', 'HEAD', '--', ...sources[c.service].filter((p) => !p.startsWith('../'))]).out.trim()
        const [sha, when, ...subject] = last.split(' ')
        checked++
        if (Number.isFinite(built) && when && Date.parse(when) > built)
          problems.push(`배포본이 오래됨: ${project}/${c.service} — 이미지 ${new Date(built).toISOString().slice(0, 16)}, 그 뒤 커밋 ${sha.slice(0, 8)} ${when.slice(0, 16)} ${subject.join(' ').slice(0, 60)}`)
      }
      const db = containers.find((x) => x.project === project && x.service === 'db')
      if (!db) continue
      // 각 잠금의 자동 정리 한도보다 넉넉히 길게 잡는다. 여기 걸리면 정리 장치가 동작하지 않은 것이다
      const sql = `
        SELECT 'manual_review_jobs', status, count(*), min(updated_at) FROM manual_review_jobs WHERE (status='RUNNING' AND updated_at<now()-interval '30 minutes') OR (status='PAUSING' AND updated_at<now()-interval '20 minutes') GROUP BY status
        UNION ALL SELECT 'tc_generation_jobs', status, count(*), min(updated_at) FROM tc_generation_jobs WHERE status='GENERATING' AND updated_at<now()-interval '5 minutes' GROUP BY status
        UNION ALL SELECT 'playwright_crawl_jobs', status, count(*), min(updated_at) FROM playwright_crawl_jobs WHERE (status='RUNNING' AND lease_expires_at<now()-interval '5 minutes') OR (status='QUEUED' AND created_at<now()-interval '20 minutes') GROUP BY status
        UNION ALL SELECT 'functional_menu_jobs', status, count(*), min(updated_at) FROM functional_menu_jobs WHERE status='GENERATING' AND updated_at<now()-interval '3 hours' GROUP BY status
        UNION ALL SELECT 'test_execution_runs', status, count(*), min(updated_at) FROM test_execution_runs WHERE status IN ('WAITING_EXECUTOR','RUNNING') AND updated_at<now()-interval '1 hour' GROUP BY status
        UNION ALL SELECT 'product_description_jobs', status, count(*), min(updated_at) FROM product_description_jobs WHERE status IN ('GENERATING_CONTENT','RENDERING') AND updated_at<now()-interval '1 hour' GROUP BY status`
      const q = run('docker', ['exec', db.name, 'sh', '-c', 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -At -F "|" -v ON_ERROR_STOP=1 -f -'], { input: sql })
      if (q.code !== 0) { problems.push(`${project}: 작업 상태를 읽지 못함 — ${q.out.trim().split('\n').pop()}`); continue }
      for (const line of q.out.trim().split('\n').filter(Boolean)) {
        const [table, status, count, since] = line.split('|')
        problems.push(`갇힌 작업: ${project} ${table} ${status} ${count}건 (가장 오래된 것 ${since.slice(0, 16)} 부터)`)
      }
    }
    return { ok: problems.length === 0, detail: `${projects.join(', ')} — 서비스 ${checked}개, ${problems.length ? `문제 ${problems.length}건` : '배포본 최신·갇힌 작업 없음'}`, lines: problems }
  }
}

/**
 * pytest 는 운영 이미지에 없으므로 일회용 컨테이너에서 설치 후 실행(인터넷 필요). 운영 컨테이너는 그대로.
 * 이미지의 의존성은 그대로 쓰고, 소스는 지금 작업 폴더를 읽기 전용으로 덮어 최신 코드를 시험한다
 */
function pytestIn(service, cmd, sourceDir) {
  const img = composeImage(service)
  if (!imageExists(img)) return { ok: false, detail: `이미지 없음: ${img} (docker compose build ${service})` }
  // 소스는 읽기 전용으로 붙이고, 테스트가 쓰는 파일(.runtime 등) 때문에 쓰기 가능한 임시 폴더로 복사해 실행한다
  const mount = sourceDir ? ['-v', `${join(ROOT, sourceDir).replace(/\\/g, '/')}:/src:ro`, '--tmpfs', '/work:exec', '-e', 'PYTHONDONTWRITEBYTECODE=1'] : []
  const prepare = sourceDir ? "cp -r /src/. /work/ && rm -rf /work/.runtime /work/__pycache__ && cd /work && " : ''
  const r = run('docker', ['run', '--rm', '--user', '0', ...mount, '--entrypoint', 'sh', '-e', 'LLM_MODE=mock', img, '-c', `pip install -q --disable-pip-version-check pytest >/dev/null 2>&1; ${prepare}${cmd}`])
  const c = pytestCounts(r.out)
  return { ok: r.code === 0 && c.total > 0, detail: `${c.total}건 중 ${c.pass} 통과, ${c.fail} 실패, ${c.skip} 건너뜀`, lines: r.code === 0 ? [] : [r.out.slice(-800)] }
}

const want = process.argv.slice(2)
const names = want.length ? want : Object.keys(steps)
const results = []
for (const name of names) {
  if (!steps[name]) { console.error(`모르는 항목: ${name} (가능: ${Object.keys(steps).join(' ')})`); process.exit(2) }
  const t0 = Date.now()
  process.stdout.write(`▶ ${name} … `)
  let r
  try { r = steps[name]() } catch (e) { r = { ok: false, detail: String(e.message ?? e) } }
  const sec = Math.round((Date.now() - t0) / 1000)
  console.log(`${r.ok ? '통과' : '실패'} — ${r.detail} (${sec}초)`)
  for (const l of r.lines ?? []) console.log(`    ${l}`)
  results.push(r.ok)
}
const ok = results.every(Boolean)
console.log(ok ? '\n전체 통과' : '\n실패 항목이 있습니다')
process.exit(ok ? 0 : 1)
