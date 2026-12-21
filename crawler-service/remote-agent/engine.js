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
// "이미 해당 아이디로 로그인되어 있습니다. 무시하고 로그인 하시겠습니까?" and the like: the product found another live
// session of the same account (often the one the login check just opened). Continuing is what a tester would do.
const duplicateLogin = /(?:이미|중복|다른\s*(?:곳|장소|기기|브라우저|PC|컴퓨터|사용자|IP)).{0,40}(?:로그인|접속|사용\s*중)|(?:로그인|접속)\s*(?:되어|중인|중)\s*(?:있|입니다|세션)|already\s+(?:logged|signed)\s+in|(?:another|other|existing|active)\s+session|concurrent\s+(?:login|session)|duplicate\s+(?:login|session)/i;
function duplicateLoginMessage(text) { return duplicateLogin.test(String(text || '').replace(/\s+/g, ' ')); }
/**
 * Presses the confirm button of a visible in-page prompt (SweetAlert, Bootstrap modal, role=dialog, <dialog open>)
 * whose text matches `pattern`. Native confirm() boxes are handled by each page's dialog listener instead.
 */
async function confirmPrompt(page, pattern) {
  for (const frame of page.frames()) {
    const pressed = await frame.evaluate(source => {
      const pattern = new RegExp(source, 'i');
      const shown = el => { const box = el.getBoundingClientRect(); const style = getComputedStyle(el);
        return box.width > 0 && box.height > 0 && style.visibility !== 'hidden' && style.display !== 'none'; };
      const layers = [...document.querySelectorAll('.swal2-popup,.swal-modal,[role="alertdialog"],[role="dialog"],dialog[open],.modal.show,.modal.in,.ui-dialog,.layer_popup,.layerPopup,.popup')].filter(shown);
      for (const layer of layers) {
        if (!pattern.test((layer.innerText || '').replace(/\s+/g, ' '))) continue;
        const buttons = [...layer.querySelectorAll('button,a,input[type="button"],input[type="submit"]')].filter(shown);
        const label = el => (el.innerText || el.value || el.getAttribute('aria-label') || '').trim();
        const no = /취소|아니|닫기|cancel|close|^no$/i;
        const button = layer.querySelector('.swal2-confirm,.swal-button--confirm')
          || buttons.find(el => !no.test(label(el)) && /확인|예|네|로그인|계속|무시|진행|접속|^ok$|yes|continue|proceed|log\s?in|sign\s?in/i.test(label(el)))
          || (buttons.filter(el => !no.test(label(el))).length === 1 ? buttons.find(el => !no.test(label(el))) : null);
        if (button && shown(button)) { button.click(); return true; }
      }
      return false;
    }, pattern.source).catch(() => false);
    if (pressed) return true;
  }
  return false;
}
/** While a login waits for its result, keeps pressing "continue" on a duplicate-session prompt (at most twice). */
function watchDuplicateLogin(page, onAction) {
  let stopped = false, pressed = 0;
  const loop = (async () => {
    while (!stopped && pressed < 2 && !page.isClosed()) {
      if (await confirmPrompt(page, duplicateLogin)) { pressed++; onAction('DUPLICATE_SESSION_CONFIRMED'); }
      await new Promise(resolve => setTimeout(resolve, 250));
    }
  })();
  return async () => { stopped = true; await loop.catch(() => {}); };
}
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
  // Started before the click: the product may ask about another live session of this account right after submit.
  const stopWatching = watchDuplicateLogin(page, onAction);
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
  finally { await stopWatching(); }
  onAction('AUTHENTICATED');
}

async function crawl(job, dependencies) { return require('./walker').crawl(job, dependencies); }
module.exports = { crawl, scope, site, normalizedUrl, glob, login, visible, signedOut, dangerous, logoutWord, loginRequest, selectorProblem, duplicateLoginMessage, confirmPrompt };
