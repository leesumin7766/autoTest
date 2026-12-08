const { test } = require('node:test');
const assert = require('node:assert/strict');
const http = require('node:http');
const { chromium } = require('playwright');
const { probe } = require('./probe');
const { sessionOptions } = require('./session');

test('session options turn a Cookie header into cookies and keep other headers', () => {
  const options = sessionOptions('https://app.example.test/?share=1', { headers: { Cookie: 'sid=abc; theme=dark', 'x-vercel-protection-bypass': 'b' } });
  assert.deepEqual(options.extraHTTPHeaders, { 'x-vercel-protection-bypass': 'b' });
  assert.deepEqual(options.storageState.cookies.map(cookie => [cookie.name, cookie.value, cookie.domain]), [['sid', 'abc', 'app.example.test'], ['theme', 'dark', 'app.example.test']]);
  assert.deepEqual(sessionOptions('https://app.example.test/', null), {});
});

// A protected preview (like Vercel): without the share cookie every page redirects to another site.
function protectedProduct() {
  let posts = 0;
  const server = http.createServer((req, res) => {
    const host = `localhost:${server.address().port}`;
    const url = new URL(req.url, 'http://127.0.0.1');
    const cookie = req.headers.cookie || '';
    res.setHeader('Content-Type', 'text/html; charset=utf-8');
    if (url.searchParams.get('_share') === 'token') { res.writeHead(307, { Location: '/', 'Set-Cookie': 'share=ok; Path=/' }); return res.end(); }
    if (!cookie.includes('share=ok') && req.headers['x-bypass'] !== 'ok') { res.writeHead(302, { Location: `http://${host}/sso-login` }); return res.end(); }
    if (url.pathname === '/login') return res.end(`<input name="email" type="email"><input type="password" name="pw"><button type="button" id="go">Sign in</button>
      <script>go.onclick=async()=>{const r=await fetch('/api/auth',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({pw:document.querySelector('[name=pw]').value})});if(r.ok)location.href='/home';}</script>`);
    if (url.pathname === '/api/auth' && req.method === 'POST') {
      posts++; let body = ''; req.on('data', chunk => { body += chunk; });
      req.on('end', () => { if (!body.includes('correct-secret')) { res.statusCode = 401; return res.end(); } res.writeHead(200, { 'Set-Cookie': 'sid=1; Path=/' }); res.end('{}'); });
      return;
    }
    if (url.pathname === '/home' && cookie.includes('sid=1')) return res.end('<title>Home</title><nav><a href="/logout">Sign out</a></nav>');
    if (url.pathname === '/' && cookie.includes('sid=1')) return res.end('<title>Home</title><nav><a href="/reports">Reports</a></nav>');
    if (url.pathname === '/') return res.end('<title>Landing</title><a href="/login">Log in</a>');
    res.writeHead(302, { Location: '/login' }); res.end();
  });
  return { server, posts: () => posts };
}

test('query entry URLs open protected previews; SPA JSON login and session login work; off-site redirects name the host', { timeout: 90000 }, async () => {
  const product = protectedProduct();
  await new Promise(resolve => product.server.listen(0, '127.0.0.1', resolve));
  const origin = `http://127.0.0.1:${product.server.address().port}`;
  const automation = { loginUrl: '', username: '', successUrl: '', successSelector: '', usernameSelector: '', passwordSelector: '', submitSelector: '', allowedOrigins: [] };
  try {
    await assert.rejects(probe({ targetUrl: `${origin}/`, purpose: 'CONNECTION', loginMethod: 'NONE', automation }),
      error => error.message === 'CONNECTION_SCOPE_BLOCKED' && error.blockedHost === `localhost:${product.server.address().port}`);
    const shared = await probe({ targetUrl: `${origin}/?_share=token`, purpose: 'CONNECTION', loginMethod: 'NONE', automation });
    assert.equal(shared.httpStatus, 200);
    // Login URL differs from the entry URL: the share link is opened first, then the SPA posts JSON to /api/auth.
    const loggedIn = await probe({ targetUrl: `${origin}/?_share=token`, purpose: 'LOGIN', loginMethod: 'FORM_AUTO', password: 'correct-secret',
      automation: { ...automation, loginUrl: `${origin}/login`, username: 'qa@example.test' } });
    assert.equal(loggedIn.loginVerified, true); assert.equal(product.posts(), 1);
    const session = await probe({ targetUrl: `${origin}/`, purpose: 'LOGIN', loginMethod: 'SSO', automation,
      session: { headers: { 'x-bypass': 'ok', Cookie: 'sid=1' } } });
    assert.equal(session.loginVerified, true);
    await assert.rejects(probe({ targetUrl: `${origin}/home`, purpose: 'LOGIN', loginMethod: 'SSO', automation, session: { headers: { 'x-bypass': 'ok' } } }), /SESSION_EXPIRED/);
    await assert.rejects(probe({ targetUrl: `${origin}/`, purpose: 'LOGIN', loginMethod: 'SSO', automation, session: { headers: { Cookie: 'sid=1' } } }),
      error => error.message === 'SESSION_EXPIRED' && error.blockedHost.startsWith('localhost:'));
  } finally { await new Promise(resolve => product.server.close(resolve)); }
});

test('interactive capture returns only the allowed site session after the tester presses the button', { timeout: 60000 }, async () => {
  const server = http.createServer((req, res) => {
    res.setHeader('Content-Type', 'text/html; charset=utf-8');
    res.setHeader('Set-Cookie', 'sid=captured; Path=/');
    res.end('<title>Signed in</title><script>localStorage.setItem("token","t1")</script>');
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const origin = `http://127.0.0.1:${server.address().port}`;
  // Stand-in for the tester: headless browser whose page presses the injected button.
  const pressing = action => ({ launch: async () => {
    const browser = await chromium.launch({ headless: true });
    const newContext = browser.newContext.bind(browser);
    browser.newContext = async options => {
      const context = await newContext(options);
      context.on('page', page => { page.waitForSelector('#autotest-login-done button').then(button => action(button, browser)).catch(() => {}); });
      return context;
    };
    return browser;
  } });
  const job = { targetUrl: `${origin}/`, purpose: 'LOGIN', loginMethod: 'SSO', captureSession: true,
    automation: { loginUrl: '', allowedOrigins: [], includePaths: [], excludePaths: [] } };
  try {
    const result = await probe(job, { browserType: pressing(button => button.click()) });
    assert.equal(result.loginVerified, true);
    assert.deepEqual(result.session.cookies.map(cookie => cookie.name), ['sid']);
    assert.equal(result.session.origins[0].localStorage[0].value, 't1');
    await assert.rejects(probe(job, { browserType: pressing((_button, browser) => browser.close()) }), /SESSION_CAPTURE_CANCELED/);
  } finally { await new Promise(resolve => server.close(resolve)); }
});
