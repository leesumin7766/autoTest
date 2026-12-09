const { chromium } = require('playwright');

const dangerous = /(?:logout|signout|logoff|delete|remove|destroy|reset|payment|purchase|checkout|execute|terminate|삭제|탈퇴|결제|초기화|실행)/i;
// Logout is not destructive: the crawler clicks it once, after every other menu (walker.js). It stays blocked as a URL during the run.
const logoutWord = /(?:log[\s_-]?out|sign[\s_-]?out|log[\s_-]?off|로그\s?아웃|로그오프)/i;
function normalizedUrl(value) {
  const url = new URL(value);
  if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password) throw new Error('CRAWL_SCOPE_INVALID');
  url.search = '';
  if (!url.hash.startsWith('#/')) url.hash = '';
  else url.hash = url.hash.split('?')[0];
  return url.href;
}
function glob(pattern, path) {
  const escaped = pattern.split('*').map(part => part.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')).join('.*');
  return new RegExp(`^${escaped}$`).test(path);
}
// Registrable domain (naive public-suffix rule): app.example.co.kr and api.example.co.kr share example.co.kr.
const SECOND_LEVEL = /^(co|or|go|ac|ne|re|pe|com|net|org|gov|edu)$/;
function site(hostname) {
  const host = String(hostname || '').toLowerCase();
  if (/^[\d.]+$/.test(host) || host.includes(':') || !host.includes('.')) return host;
  const labels = host.split('.');
  const keep = labels.length > 2 && SECOND_LEVEL.test(labels.at(-2)) && labels.at(-1).length === 2 ? 3 : 2;
  return labels.slice(-keep).join('.');
}
function scope(job) {
  const options = job.automation;
  const origins = new Set([new URL(job.targetUrl).origin, ...options.allowedOrigins.map(value => new URL(value).origin)]);
  const targetSite = site(new URL(job.targetUrl).hostname), targetProtocol = new URL(job.targetUrl).protocol;
  return {
    origins,
    // Read-only code files from CDNs (scripts, styles, fonts): the page cannot run without them. Outside images stay blocked.
    asset(request) {
      try {
        return ['GET', 'HEAD'].includes(request.method()) && !request.isNavigationRequest()
          && ['script', 'stylesheet', 'font'].includes(request.resourceType()) && ['http:', 'https:'].includes(new URL(request.url()).protocol);
      } catch { return false; }
    },
    // Data requests (fetch/XHR, scripts) to the product's own API host, e.g. app.example.com -> api.example.com.
    // Pages are still limited to the allowed origins.
    related(value) {
      try { const url = new URL(value); return origins.has(url.origin) || (url.protocol === targetProtocol && site(url.hostname) === targetSite && !/^[\d.]+$/.test(url.hostname)); }
      catch { return false; }
    },
    page(value) {
      try {
        const url = new URL(value);
        return origins.has(url.origin) && !url.username && !url.password && !dangerous.test(url.pathname + url.hash.split('?')[0])
          && !options.excludePaths.some(pattern => glob(pattern, url.pathname))
          && (!options.includePaths.length || options.includePaths.some(pattern => glob(pattern, url.pathname)));
      } catch { return false; }
    },
  };
}
async function visible(locator) {
  for (let index = 0; index < Math.min(await locator.count(), 30); index++) {
    const candidate = locator.nth(index);
    if (await candidate.isVisible()) return candidate;
  }
  return null;
}
function failure(code) { return new Error(code); }
const authPath = /\/(auth|oauth2?|login|signin|sign-in|sign_in|signon|sso|authenticate|authentication|sessions?|token)(\/|$)/i;
/**
 * A write request allowed while logging in: login form actions, auth-looking paths (SPA logins post JSON to
 * /api/auth, /oauth/token ...), or any write sent by the login page itself. Pages reached after login are not covered.
 */
function loginRequest(request, authPosts, origins, related = () => false) {
  if (!['POST', 'PUT', 'PATCH'].includes(request.method())) return false;
  const url = new URL(request.url());
  if (dangerous.test(url.pathname)) return false;
  // The product's own API host (api.example.com) may receive the login request, but only on an auth path.
  if (!origins.has(url.origin)) return related(url.href) && authPath.test(url.pathname);
  if (authPosts.has(url.pathname) || authPath.test(url.pathname)) return true;
  try { const page = new URL(request.frame().url()); return origins.has(page.origin) && authPosts.has(page.pathname); } catch { return false; }
}

/**
 * Signed out = a login form, not merely a password field: password-change screens inside the product have one too.
 * The login page itself (same path as the login URL) or a password field on a page without the signed-in menu.
 */
async function signedOut(page, options) {
  if (!await visible(page.locator(options.passwordSelector || 'input[type="password"]'))) return false;
  try { if (options.loginUrl && new URL(page.url()).pathname === new URL(options.loginUrl).pathname) return true; } catch { /* Invalid URL: decide by the page. */ }
  return page.evaluate(() => {
    const shown = node => { const box = node.getBoundingClientRect(); return box.width > 0 && box.height > 0; };
    const links = [...document.querySelectorAll('nav a[href], [role="navigation"] a[href], aside a[href]')].filter(shown).length;
    const logout = [...document.querySelectorAll('a,button')].some(node => shown(node) && /logout|sign.?out|로그아웃/i.test((node.getAttribute('href') || '') + ' ' + node.textContent));
    return links < 2 && !logout;
  }).catch(() => true);
}
/** A pasted HTML snippet (<input ...>) is not a CSS selector: name the field instead of failing deep inside Playwright. */
function selectorProblem(options) {
  return ['usernameSelector', 'passwordSelector', 'submitSelector', 'successSelector']
    .find(key => /^\s*</.test(options?.[key] || '')) || null;
}
async function login(page, job, authPosts, beforeCredentials, onAction = () => {}, beforePassword) {
  const options = job.automation;
  if (selectorProblem(options)) throw failure('LOGIN_SELECTOR_INVALID');
  // Protected previews (Vercel share links, signed entry URLs) set an access cookie on the entry URL.
  // Open it first so a separate login URL is reachable afterwards.
  if (options.loginUrl && options.loginUrl !== job.targetUrl && new URL(job.targetUrl).search)
    await page.goto(job.targetUrl, { waitUntil: 'domcontentloaded', timeout: 20000 });
  await page.goto(options.loginUrl || job.targetUrl, { waitUntil: 'domcontentloaded', timeout: 20000 });
  const loginPageUrl = page.url();
  const usernameCandidates = page.locator(options.usernameSelector
    || 'input[autocomplete="username"], input[type="email"], input[name*="user" i], input[name*="login" i], input[type="text"]');
  // Login forms may remain hidden while the product checks the current session.
  // Wait for a visible candidate instead of treating DOMContentLoaded as form readiness.
  await usernameCandidates.locator('visible=true').first().waitFor({ state: 'visible', timeout: 15000 });
  const username = await visible(usernameCandidates);
  if (!username) throw failure('LOGIN_FAILED');
  const formAction = await username.evaluate(input => input.form?.action || '');
  if (formAction) authPosts.add(new URL(formAction).pathname);
  if (beforeCredentials) await beforeCredentials(page);
  await username.fill(options.username);
  onAction('USERNAME_FILLED');
  let password = await visible(options.passwordSelector ? page.locator(options.passwordSelector) : page.locator('input[type="password"]'));
  if (!password) {
    const next = await visible(page.getByRole('button', { name: /^(다음|계속|next|continue)$/i }));
    if (!next) throw failure('LOGIN_FAILED');
    await next.click();
    await page.locator(options.passwordSelector || 'input[type="password"]').first().waitFor({ state: 'visible', timeout: 10000 });
    password = await visible(page.locator(options.passwordSelector || 'input[type="password"]'));
  }
  if (!password) throw failure('LOGIN_FAILED');
  if(beforePassword)await beforePassword(page);
  await password.fill(job.password);
  onAction('PASSWORD_FILLED');
  const submit = await visible(options.submitSelector ? page.locator(options.submitSelector)
    : page.getByRole('button', { name: /로그인|log\s?in|sign\s?in|접속/i }));
  onAction('SUBMIT_ATTEMPTED');
  if (submit) await submit.click(); else await password.press('Enter');
  onAction('SUBMITTED');
  try {
    if (options.successUrl) {
      const expected = new URL(options.successUrl);
      await page.waitForURL(url => url.origin === expected.origin && url.pathname.startsWith(expected.pathname), { timeout: 15000 });
    }
    if (options.successSelector) await page.locator(options.successSelector).first().waitFor({ state: 'visible', timeout: 15000 });
    if (!options.successUrl && !options.successSelector) {
      await page.waitForFunction(previous => {
        const visible = element => element && element.getBoundingClientRect().width > 0 && element.getBoundingClientRect().height > 0;
        const password = [...document.querySelectorAll('input[type="password"]')].some(visible);
        const logout = [...document.querySelectorAll('a,button')].some(node => visible(node) && /logout|sign.?out|로그아웃/i.test((node.getAttribute('href') || '') + ' ' + node.textContent));
        const navigation = [...document.querySelectorAll('nav,[role="navigation"]')].some(visible);
        return !password && (logout || (location.href !== previous && navigation));
      }, loginPageUrl, { timeout: 12000 }).catch(async () => {
        throw failure(await visible(page.locator(options.passwordSelector || 'input[type="password"]')) ? 'LOGIN_FAILED' : 'LOGIN_NOT_CONFIRMED');
      });
    }
    if (await visible(page.locator(options.passwordSelector || 'input[type="password"]'))) throw failure('LOGIN_FAILED');
  } catch (error) { throw failure(error.message === 'LOGIN_NOT_CONFIRMED' ? 'LOGIN_NOT_CONFIRMED' : 'LOGIN_FAILED'); }
  onAction('AUTHENTICATED');
}

async function crawl(job, dependencies) { return require('./walker').crawl(job, dependencies); }
module.exports = { crawl, scope, site, normalizedUrl, glob, login, visible, signedOut, dangerous, logoutWord, loginRequest, selectorProblem };
