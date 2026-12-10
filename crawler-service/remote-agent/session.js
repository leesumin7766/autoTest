const { chromium } = require('playwright');

// Session login (login method SSO): products that cannot be logged into automatically
// (SSO, 2FA, CAPTCHA, protected previews such as Vercel) are opened with a stored session:
// request headers (Cookie, Authorization, x-vercel-protection-bypass, ...) and/or a
// Playwright storage state (cookies + localStorage). The session is never logged.

const SAME_SITE = { strict: 'Strict', lax: 'Lax', none: 'None' };

function cookieFrom(source, fallbackHost) {
  const sameSite = SAME_SITE[String(source.sameSite || '').toLowerCase()] || 'Lax';
  return {
    name: String(source.name), value: String(source.value ?? ''),
    domain: String(source.domain || fallbackHost), path: String(source.path || '/'),
    expires: Number.isFinite(source.expires) ? source.expires : -1,
    // SameSite=None cookies must be Secure or the browser drops them.
    httpOnly: source.httpOnly === true, secure: source.secure === true || sameSite === 'None',
    sameSite,
  };
}

/** Browser context options for a session job: storageState + extra headers (Cookie header becomes cookies). */
function sessionOptions(targetUrl, session) {
  if (!session || typeof session !== 'object') return {};
  const target = new URL(targetUrl);
  const headers = {};
  const cookies = (Array.isArray(session.cookies) ? session.cookies : []).map(cookie => cookieFrom(cookie, target.hostname));
  for (const [name, value] of Object.entries(session.headers || {})) {
    if (name.toLowerCase() !== 'cookie') { headers[name] = String(value); continue; }
    for (const part of String(value).split(';')) {
      const at = part.indexOf('=');
      if (at <= 0) continue;
      cookies.push(cookieFrom({ name: part.slice(0, at).trim(), value: part.slice(at + 1).trim(), domain: target.hostname }, target.hostname));
    }
  }
  const origins = Array.isArray(session.origins) ? session.origins.filter(item => item && typeof item.origin === 'string')
    .map(item => ({ origin: item.origin, localStorage: (Array.isArray(item.localStorage) ? item.localStorage : []).map(entry => ({ name: String(entry.name), value: String(entry.value ?? '') })) })) : [];
  return {
    ...(cookies.length || origins.length ? { storageState: { cookies, origins } } : {}),
    ...(Object.keys(headers).length ? { extraHTTPHeaders: headers } : {}),
  };
}

function hostAllowed(domain, origins) {
  const bare = String(domain || '').replace(/^\./, '').toLowerCase();
  return [...origins].some(origin => { const host = new URL(origin).hostname.toLowerCase(); return host === bare || host.endsWith('.' + bare); });
}

// Shown on every page of the visible browser. The tester logs in however the product
// requires (SSO, 2FA, CAPTCHA) and then presses the button; the session is captured then.
function installBanner() {
  if (window.top !== window) return;
  const add = () => {
    if (document.getElementById('autotest-login-done')) return;
    const box = document.createElement('div');
    box.id = 'autotest-login-done';
    box.setAttribute('style', 'position:fixed;right:16px;bottom:16px;z-index:2147483647;background:#111827;color:#fff;padding:12px 14px;border-radius:10px;font:14px/1.4 sans-serif;box-shadow:0 6px 24px rgba(0,0,0,.35);max-width:320px');
    box.textContent = 'AutoTest: 제품에 로그인한 뒤, 로그인된 화면에서 아래 버튼을 눌러 주세요.';
    const button = document.createElement('button');
    button.type = 'button';
    button.textContent = '로그인 완료';
    button.setAttribute('style', 'display:block;margin-top:8px;width:100%;padding:8px;border:0;border-radius:8px;background:#22c55e;color:#06210f;font-weight:700;cursor:pointer');
    button.addEventListener('click', event => { event.preventDefault(); event.stopPropagation(); button.disabled = true; button.textContent = '세션 저장 중…'; window.autotestLoginDone?.(); }, true);
    box.appendChild(button);
    (document.body || document.documentElement).appendChild(box);
  };
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', add); else add();
}

/**
 * Interactive login on the tester's PC (remote runner only): opens a visible browser, waits for the
 * "로그인 완료" button, then returns the session limited to the allowed sites.
 */
async function captureSession(job, policy, { signal, browserType = chromium, waitMs = 10 * 60 * 1000, onTrace } = {}) {
  const started = Date.now();
  const options = job.automation || {};
  const browser = await browserType.launch({ headless: false });
  const stop = () => { void browser.close().catch(() => {}); };
  signal?.addEventListener('abort', stop, { once: true });
  try {
    const context = await browser.newContext({ ignoreHTTPSErrors: options.ignoreHTTPSErrors === true, locale: 'ko-KR', viewport: null });
    let done;
    const clicked = new Promise(resolve => { done = resolve; });
    await context.exposeBinding('autotestLoginDone', ({ page }) => done(page));
    await context.addInitScript(installBanner);
    const page = await context.newPage();
    const closed = new Promise(resolve => browser.on('disconnected', () => resolve(null)));
    const timeout = new Promise(resolve => setTimeout(() => resolve(null), waitMs));
    // Protected previews (Vercel share links): open the entry link first so the access cookie is set.
    if (options.loginUrl && options.loginUrl !== job.targetUrl && new URL(job.targetUrl).search)
      await page.goto(job.targetUrl, { waitUntil: 'domcontentloaded', timeout: 30000 }).catch(() => {});
    await page.goto(options.loginUrl || job.targetUrl, { waitUntil: 'domcontentloaded', timeout: 30000 }).catch(() => {});
    const finished = await Promise.race([clicked, closed, timeout]);
    if (signal?.aborted) throw new Error('CRAWL_LEASE_LOST');
    if (!finished) throw new Error('SESSION_CAPTURE_CANCELED');
    if (!policy.origins.has(new URL(finished.url()).origin)) {
      const error = new Error('LOGIN_NOT_CONFIRMED'); error.blockedHost = new URL(finished.url()).host; throw error;
    }
    const log = require('./probe').tracer(onTrace);
    log.attach(finished);
    log.check('로그인 완료 버튼', true, '사용자가 로그인한 화면에서 눌렀습니다');
    log.check('허용 사이트 안에 머묾', true, require('./probe').plain(finished.url()));
    await log.step('로그인 완료 시점 화면');
    const state = await context.storageState();
    const session = {
      headers: {},
      cookies: state.cookies.filter(cookie => hostAllowed(cookie.domain, policy.origins)),
      origins: state.origins.filter(item => policy.origins.has(item.origin)),
    };
    if (!session.cookies.length && !session.origins.length) throw new Error('LOGIN_NOT_CONFIRMED');
    log.check('받은 로그인 정보', true, `쿠키 ${session.cookies.length}개 · 브라우저 저장소 ${session.origins.length}곳`);
    return { httpStatus: 200, elapsedMs: Date.now() - started, loginVerified: true, session, trace: log.snapshot() };
  } finally { signal?.removeEventListener('abort', stop); await browser.close().catch(() => {}); }
}

module.exports = { sessionOptions, captureSession, hostAllowed };
