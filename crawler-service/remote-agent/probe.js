const { chromium } = require('playwright');
const { login, scope, normalizedUrl, dangerous, visible, loginRequest, logoutWord, duplicateLoginMessage, confirmPrompt } = require('./engine');
const { sessionOptions, captureSession } = require('./session');

const SUPPORTED = ['NONE', 'FORM_AUTO', 'BASIC_AUTH', 'SSO'];
const SHOT_LIMIT = 400 * 1024;

function failure(code, blockedHost) {
  const error = new Error(code);
  if (blockedHost) error.blockedHost = blockedHost;
  return error;
}
// Addresses shown to the tester never carry query strings or fragments (share tokens, session ids).
function plain(value) { try { const url = new URL(value); return url.origin + url.pathname; } catch { return ''; } }

/**
 * What the test did, step by step, so the tester can see it: screenshots (inputs masked), the main-document
 * responses, requests the runner blocked, and the rules used for the verdict.
 */
function tracer(onTrace, password) {
  const trace = { steps: [], responses: [], blocked: [], checks: [] };
  const started = Date.now();
  let page = null;
  const publish = async () => { try { await onTrace?.(snapshot()); } catch { /* A display update must not fail the test. */ } };
  const snapshot = () => JSON.parse(JSON.stringify(trace));
  return {
    trace, snapshot,
    attach(value) { page = value; },
    response(url, status) { if (trace.responses.length < 12) trace.responses.push({ url: plain(url), status, at: Date.now() - started }); },
    blocked(url, method, reason) {
      const item = { url: plain(url), method, reason };
      if (trace.blocked.length < 12 && !trace.blocked.some(old => old.url === item.url && old.method === method)) trace.blocked.push(item);
    },
    check(rule, ok, detail = '') { trace.checks.push({ rule, ok: Boolean(ok), detail: String(detail).slice(0, 300) }); },
    async step(label, note = '') {
      if (trace.steps.length >= 8) return;
      const item = { label, note, url: '', title: '', at: Date.now() - started };
      try {
        if (page && !page.isClosed()) {
          item.url = plain(page.url()); item.title = (await page.title().catch(() => '')).slice(0, 160);
          const masks = [page.locator('input,textarea,[contenteditable="true"]'), ...(password ? [page.getByText(password, { exact: false })] : [])];
          const shot = await page.screenshot({ type: 'jpeg', quality: 45, mask: masks, maskColor: '#cbd5e1', timeout: 5000 });
          if (shot.length <= SHOT_LIMIT) item.shot = shot.toString('base64');
        }
      } catch { /* The page may be navigating; the step is still recorded. */ }
      trace.steps.push(item);
      await publish();
    },
    publish,
  };
}

async function probe(job, { signal, browserType = chromium, onTrace } = {}) {
  const started = Date.now();
  const connection = job.purpose === 'CONNECTION';
  const options = job.automation;
  const policy = scope(job);
  if (!connection && !SUPPORTED.includes(job.loginMethod)) throw new Error('LOGIN_METHOD_UNSUPPORTED');
  // Interactive login (SSO, 2FA, CAPTCHA): the tester logs in on a visible browser, no 60s limit.
  if (!connection && job.loginMethod === 'SSO' && job.captureSession) return captureSession(job, policy, { signal, browserType, onTrace });
  const log = tracer(onTrace, job.password);
  const browser = await browserType.launch({ headless: true });
  const stop = () => { void browser.close().catch(() => {}); };
  signal?.addEventListener('abort', stop, { once: true });
  const timeout = setTimeout(stop, 60000);
  let blockedHost = null, page = null, httpStatus = 0, loggingOut = false;
  const authStatus = [];
  const finalState = async () => {
    if (!page || page.isClosed()) return {};
    const url = page.url();
    return { url, inScope: policy.origins.has(new URL(url).origin),
      password: Boolean(await visible(page.locator(options.passwordSelector || 'input[type="password"]')).catch(() => null)) };
  };
  try {
    if (signal?.aborted) throw new Error('CRAWL_LEASE_LOST');
    const context = await browser.newContext({ serviceWorkers: 'block', acceptDownloads: false, ignoreHTTPSErrors: options.ignoreHTTPSErrors === true,
      locale: 'ko-KR', viewport: { width: options.viewportWidth || 1440, height: options.viewportHeight || 900 },
      ...(job.loginMethod === 'SSO' ? sessionOptions(job.targetUrl, job.session) : {}),
      ...(!connection && job.loginMethod === 'BASIC_AUTH' ? { httpCredentials: {
        origin: new URL(job.targetUrl).origin, username: options.username, password: job.password,
      } } : {}),
    });
    const authPosts = new Set([new URL(options.loginUrl || job.targetUrl).pathname]);
    await context.route('**/*', async route => {
      const request = route.request();
      const url = new URL(request.url());
      const navigation = request.isNavigationRequest() && request.frame() === page?.mainFrame();
      const authPost = !connection && job.loginMethod === 'FORM_AUTO' && loginRequest(request, authPosts, policy.origins, policy.related);
      if (!policy.origins.has(url.origin) && (navigation || !policy.related(url.href)) && !policy.asset(request)) {
        if (navigation) blockedHost = url.host;
        log.blocked(url.href, request.method(), navigation ? 'OTHER_SITE_PAGE' : 'OTHER_SITE_REQUEST');
        return route.abort('blockedbyclient');
      }
      // Only the closing logout (signOut) may call a logout address; everything else stays read-only.
      if (loggingOut && policy.origins.has(url.origin) && logoutWord.test(url.pathname + ' ' + url.search)) return route.continue();
      if (dangerous.test(url.pathname) || (!['GET', 'HEAD', 'OPTIONS'].includes(request.method()) && !authPost)) {
        log.blocked(url.href, request.method(), 'WRITE_REQUEST');
        return route.abort();
      }
      return route.continue();
    });
    page = await context.newPage();
    log.attach(page);
    // Redirects are followed by the browser without reaching route(): watch main-frame navigations too.
    page.on('request', request => {
      try { if (!blockedHost && request.isNavigationRequest() && request.frame() === page.mainFrame() && !policy.origins.has(new URL(request.url()).origin)) blockedHost = new URL(request.url()).host; } catch {}
    });
    page.setDefaultTimeout(10000);
    page.on('dialog', dialog => {
      const accept = dialog.type() === 'confirm' && (duplicateLoginMessage(dialog.message()) || (loggingOut && logoutWord.test(dialog.message())));
      void (accept ? dialog.accept() : dialog.dismiss()).catch(() => {});
    });
    context.on('page', popup => { if (popup !== page) void popup.close().catch(() => {}); });
    page.on('response', response => {
      const request = response.request();
      if (request.isNavigationRequest() && response.frame() === page.mainFrame()) { httpStatus = response.status(); log.response(response.url(), response.status()); }
      else if (!['GET', 'HEAD', 'OPTIONS'].includes(request.method()) && authStatus.length < 5)
        authStatus.push({ url: plain(response.url()), method: request.method(), status: response.status() });
    });
    if (!connection && job.loginMethod === 'FORM_AUTO') {
      try {
        await login(page, job, authPosts, () => log.step('로그인 화면', '아이디·비밀번호 입력칸을 찾았습니다'), () => {}, null);
      } finally {
        for (const item of authStatus) log.check('로그인 요청 응답', item.status < 400, `${item.method} ${item.url} → HTTP ${item.status}`);
        if (!authStatus.length) log.check('로그인 요청 응답', false, log.trace.blocked.some(item => item.method !== 'GET')
          ? '로그인 요청이 다른 사이트로 가서 막혔습니다' : '로그인 버튼을 누른 뒤 서버로 간 로그인 요청이 없습니다');
      }
    } else {
      const response = await page.goto(job.targetUrl, { waitUntil: 'domcontentloaded', timeout: 15000 });
      httpStatus = response?.status() || httpStatus;
      if (!connection && job.loginMethod === 'SSO' && (httpStatus === 401 || httpStatus === 403)) throw new Error('SESSION_EXPIRED');
      if (!connection && httpStatus >= 400) throw new Error('LOGIN_FAILED');
    }
    // Client-side redirects (SPA login guards) happen after DOMContentLoaded.
    await page.waitForLoadState('networkidle', { timeout: 3000 }).catch(() => {});
    const state = await finalState();
    log.check('서버 응답', httpStatus > 0 && httpStatus < 400, `마지막 화면 문서 응답 HTTP ${httpStatus || '없음'}`);
    log.check('허용 사이트 안에 머묾', state.inScope && !blockedHost, blockedHost ? `${blockedHost}(으)로 이동하려다 막혔습니다` : plain(state.url));
    if (!connection && job.loginMethod !== 'NONE') {
      if (options.successUrl) log.check('로그인 후 시작 주소 도달', plain(state.url).startsWith(plain(options.successUrl)), `${plain(state.url)} (기대: ${plain(options.successUrl)})`);
      log.check('로그인 화면을 벗어남', !state.password, state.password ? '비밀번호 입력칸이 아직 보입니다' : '비밀번호 입력칸이 없습니다');
    }
    await log.step(connection ? '접속 결과 화면' : '로그인 후 화면');
    if (blockedHost || !state.inScope)
      throw failure(!connection && job.loginMethod === 'SSO' ? 'SESSION_EXPIRED' : 'CONNECTION_SCOPE_BLOCKED', blockedHost || new URL(state.url).host);
    if (!connection && job.loginMethod !== 'NONE' && state.password)
      throw new Error(job.loginMethod === 'SSO' ? 'SESSION_EXPIRED' : 'LOGIN_FAILED');
    normalizedUrl(page.url()); // Validate without returning tokens or query parameters to the caller.
    const finalUrl = plain(page.url());
    // Leave no live session behind: many products refuse or question a second login of the same account,
    // and the crawl or test run that follows logs in again.
    if (!connection && job.loginMethod === 'FORM_AUTO') {
      loggingOut = true;
      const signedOut = await signOut(page, options).catch(() => false);
      await log.step('로그아웃', signedOut ? '확인을 마치고 로그아웃했습니다' : '로그아웃 버튼을 찾지 못해 로그인 상태로 닫았습니다(다음 로그인의 중복 로그인 확인은 계속 진행합니다)');
    }
    return { httpStatus, elapsedMs: Date.now() - started, loginVerified: !connection, finalUrl, trace: log.snapshot() };
  } catch (error) {
    if (signal?.aborted) throw new Error('CRAWL_LEASE_LOST');
    if (!log.trace.steps.some(step => step.label === '실패 시점 화면' || step.label.endsWith('결과 화면') || step.label === '로그인 후 화면')) {
      if (!log.trace.checks.some(check => check.rule === '서버 응답') && httpStatus) log.check('서버 응답', httpStatus < 400, `마지막 화면 문서 응답 HTTP ${httpStatus}`);
      const state = await finalState().catch(() => ({}));
      if (!connection && job.loginMethod !== 'NONE' && state.url) {
        if (options.successUrl) log.check('로그인 후 시작 주소 도달', plain(state.url).startsWith(plain(options.successUrl)), `${plain(state.url)} (기대: ${plain(options.successUrl)})`);
        log.check('로그인 화면을 벗어남', !state.password, state.password ? '비밀번호 입력칸이 아직 보입니다' : '비밀번호 입력칸이 없습니다');
      }
      await log.step('실패 시점 화면');
    }
    const mapped = mapError(error, connection, job, blockedHost, log);
    mapped.trace = log.snapshot();
    throw mapped;
  } finally { clearTimeout(timeout); signal?.removeEventListener('abort', stop); await browser.close().catch(() => {}); }
}
/** Clicks the product's own logout control and reports whether the login form came back (or the control disappeared). */
async function signOut(page, options) {
  const control = await visible(page.locator('a,button,[role="button"],[role="menuitem"],input[type="button"],input[type="submit"]').filter({ hasText: logoutWord }))
    || await visible(page.locator('a[href*="logout" i],a[href*="signout" i],a[href*="logoff" i],[onclick*="logout" i],[title*="로그아웃"],[aria-label*="로그아웃"]'));
  if (!control) return false;
  await control.click({ timeout: 5000 });
  for (let attempt = 0; attempt < 12; attempt++) {
    await page.waitForTimeout(250);
    await confirmPrompt(page, logoutWord);
    if (await visible(page.locator(options.passwordSelector || 'input[type="password"]'))) return true;
  }
  await page.waitForLoadState('networkidle', { timeout: 3000 }).catch(() => {});
  return Boolean(await visible(page.locator(options.passwordSelector || 'input[type="password"]')))
    || !await visible(page.locator('a,button').filter({ hasText: logoutWord }));
}
function mapError(error, connection, job, blockedHost, log) {
  if (error.blockedHost) return error;
  if (/CERT_|certificate/i.test(error.message)) return new Error('CERTIFICATE_ERROR');
  if (blockedHost || error.message.includes('ERR_BLOCKED_BY_CLIENT'))
    return failure(!connection && job.loginMethod === 'SSO' ? 'SESSION_EXPIRED' : 'CONNECTION_SCOPE_BLOCKED', blockedHost);
  // The login button sent the request to a site outside the allowed ones (and not the product's own API host).
  const offSiteWrite = log.trace.blocked.find(item => item.reason === 'OTHER_SITE_REQUEST' && item.method !== 'GET');
  if (!connection && error.message === 'LOGIN_FAILED' && offSiteWrite)
    return failure('LOGIN_REQUEST_BLOCKED', new URL(offSiteWrite.url).host);
  // The product answered the login request with 4xx: the account itself was refused.
  if (!connection && error.message === 'LOGIN_FAILED' && log.trace.checks.some(check => check.rule === '로그인 요청 응답' && /HTTP 4\d\d$/.test(check.detail)))
    return new Error('LOGIN_REJECTED');
  if (/net::|ECONN|ENOTFOUND|Timeout|closed/i.test(error.message)) return new Error('TARGET_UNREACHABLE');
  return error;
}
module.exports = { probe, tracer, plain };
