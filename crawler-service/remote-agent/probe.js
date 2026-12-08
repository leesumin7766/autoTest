const { chromium } = require('playwright');
const { login, scope, normalizedUrl, dangerous, visible, loginRequest } = require('./engine');
const { sessionOptions, captureSession } = require('./session');

const SUPPORTED = ['NONE', 'FORM_AUTO', 'BASIC_AUTH', 'SSO'];

function failure(code, blockedHost) {
  const error = new Error(code);
  if (blockedHost) error.blockedHost = blockedHost;
  return error;
}

async function probe(job, { signal, browserType = chromium } = {}) {
  const started = Date.now();
  const connection = job.purpose === 'CONNECTION';
  const options = job.automation;
  const policy = scope(job);
  if (!connection && !SUPPORTED.includes(job.loginMethod)) throw new Error('LOGIN_METHOD_UNSUPPORTED');
  // Interactive login (SSO, 2FA, CAPTCHA): the tester logs in on a visible browser, no 60s limit.
  if (!connection && job.loginMethod === 'SSO' && job.captureSession) return captureSession(job, policy, { signal, browserType });
  const browser = await browserType.launch({ headless: true });
  const stop = () => { void browser.close().catch(() => {}); };
  signal?.addEventListener('abort', stop, { once: true });
  const timeout = setTimeout(stop, 60000);
  let blockedHost = null;
  try {
    if (signal?.aborted) throw new Error('CRAWL_LEASE_LOST');
    const context = await browser.newContext({ serviceWorkers: 'block', acceptDownloads: false, ignoreHTTPSErrors: options.ignoreHTTPSErrors === true,
      locale: 'ko-KR',
      ...(job.loginMethod === 'SSO' ? sessionOptions(job.targetUrl, job.session) : {}),
      ...(!connection && job.loginMethod === 'BASIC_AUTH' ? { httpCredentials: {
        origin: new URL(job.targetUrl).origin, username: options.username, password: job.password,
      } } : {}),
    });
    let page = null;
    const authPosts = new Set([new URL(options.loginUrl || job.targetUrl).pathname]);
    await context.route('**/*', async route => {
      const request = route.request();
      const url = new URL(request.url());
      if (!policy.origins.has(url.origin)) {
        if (request.isNavigationRequest() && request.frame() === page?.mainFrame()) blockedHost = url.host;
        return route.abort('blockedbyclient');
      }
      const authPost = !connection && job.loginMethod === 'FORM_AUTO' && loginRequest(request, authPosts, policy.origins);
      if (dangerous.test(url.pathname) || (!['GET', 'HEAD', 'OPTIONS'].includes(request.method()) && !authPost)) return route.abort();
      return route.continue();
    });
    page = await context.newPage();
    // Redirects are followed by the browser without reaching route(): watch main-frame navigations too.
    page.on('request', request => {
      try { if (!blockedHost && request.isNavigationRequest() && request.frame() === page.mainFrame() && !policy.origins.has(new URL(request.url()).origin)) blockedHost = new URL(request.url()).host; } catch {}
    });
    page.setDefaultTimeout(10000);
    page.on('dialog', dialog => { void dialog.dismiss().catch(() => {}); });
    context.on('page', popup => { if (popup !== page) void popup.close().catch(() => {}); });
    let httpStatus = 0;
    page.on('response', response => { if (response.request().isNavigationRequest() && response.frame() === page.mainFrame()) httpStatus = response.status(); });
    if (!connection && job.loginMethod === 'FORM_AUTO') await login(page, job, authPosts);
    else {
      const response = await page.goto(job.targetUrl, { waitUntil: 'domcontentloaded', timeout: 15000 });
      httpStatus = response?.status() || httpStatus;
      if (!connection && job.loginMethod === 'SSO' && (httpStatus === 401 || httpStatus === 403)) throw new Error('SESSION_EXPIRED');
      if (!connection && httpStatus >= 400) throw new Error('LOGIN_FAILED');
    }
    // Client-side redirects (SPA login guards) happen after DOMContentLoaded.
    await page.waitForLoadState('networkidle', { timeout: 3000 }).catch(() => {});
    if (blockedHost || !policy.origins.has(new URL(page.url()).origin))
      throw failure(!connection && job.loginMethod === 'SSO' ? 'SESSION_EXPIRED' : 'CONNECTION_SCOPE_BLOCKED', blockedHost || new URL(page.url()).host);
    if (!connection && job.loginMethod !== 'NONE' && await visible(page.locator(options.passwordSelector || 'input[type="password"]')))
      throw new Error(job.loginMethod === 'SSO' ? 'SESSION_EXPIRED' : 'LOGIN_FAILED');
    normalizedUrl(page.url()); // Validate without returning tokens or query parameters to the caller.
    return { httpStatus, elapsedMs: Date.now() - started, loginVerified: !connection };
  } catch (error) {
    if (signal?.aborted) throw new Error('CRAWL_LEASE_LOST');
    if (error.blockedHost) throw error;
    if (/CERT_|certificate/i.test(error.message)) throw new Error('CERTIFICATE_ERROR');
    if (blockedHost || error.message.includes('ERR_BLOCKED_BY_CLIENT'))
      throw failure(!connection && job.loginMethod === 'SSO' ? 'SESSION_EXPIRED' : 'CONNECTION_SCOPE_BLOCKED', blockedHost);
    if (/net::|ECONN|ENOTFOUND|Timeout|closed/i.test(error.message)) throw new Error('TARGET_UNREACHABLE');
    throw error;
  } finally { clearTimeout(timeout); signal?.removeEventListener('abort', stop); await browser.close().catch(() => {}); }
}
module.exports = { probe };
