const { test } = require('node:test');
const assert = require('node:assert/strict');
const http = require('node:http');
const { chromium } = require('playwright');
const { probe } = require('./probe');
const { crawl } = require('./engine');
const { site } = require('./engine');

// app.example.test and api.example.test resolve to this machine, like a product whose login API lives on its own host.
const browserType = { launch: options => chromium.launch({ ...options, args: ['--host-resolver-rules=MAP *.example.test 127.0.0.1, MAP *.other.test 127.0.0.1'] }) };
const listen = server => new Promise(resolve => server.listen(0, '127.0.0.1', () => resolve(server.address().port)));

function product(apiHost) {
  let logins = 0;
  const api = http.createServer((req, res) => {
    res.setHeader('Access-Control-Allow-Origin', req.headers.origin || '*');
    res.setHeader('Access-Control-Allow-Headers', 'Content-Type');
    if (req.method === 'OPTIONS') { res.writeHead(204); return res.end(); }
    if (req.url === '/v1/auth/login' && req.method === 'POST') {
      logins++; let body = ''; req.on('data', chunk => { body += chunk; });
      req.on('end', () => { res.writeHead(body.includes('right-secret') ? 200 : 401, { 'Content-Type': 'application/json' }); res.end('{"token":"t"}'); });
      return;
    }
    if (req.url === '/v1/menu') { res.writeHead(200, { 'Content-Type': 'application/json' }); return res.end('["reports","security"]'); }
    res.writeHead(404); res.end();
  });
  const app = http.createServer((req, res) => {
    res.setHeader('Content-Type', 'text/html; charset=utf-8');
    const apiBase = `http://${apiHost}:${api.address().port}`;
    if (req.url === '/login') return res.end(`<title>Login</title><input type="email"><input type="password"><button id="go" type="button">로그인</button>
      <script>go.onclick=async()=>{const r=await fetch('${apiBase}/v1/auth/login',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({pw:document.querySelector('[type=password]').value})});if(r.ok){localStorage.setItem('token','t');location.href='/dashboard'}}</script>`);
    if (req.url === '/dashboard') return res.end(`<title>Dashboard</title><nav id="menu"></nav><script>
      if(!localStorage.getItem('token'))location.href='/login';
      fetch('${apiBase}/v1/menu').then(r=>r.json()).then(items=>{for(const name of items){const a=document.createElement('a');a.href='/'+name;a.textContent=name;menu.appendChild(a)}})</script>`);
    if (req.url === '/reports') return res.end('<title>Reports</title><nav><a href="/dashboard">dashboard</a><a href="/security">security</a></nav><h1>Reports</h1>');
    // A password-change screen inside the product: a password field, but still signed in (menu shown).
    if (req.url === '/security') return res.end('<title>Security</title><nav><a href="/dashboard">dashboard</a><a href="/reports">reports</a></nav><h1>비밀번호 변경</h1><input type="password" placeholder="현재 비밀번호"><input type="password" placeholder="새 비밀번호">');
    return res.end('<title>Home</title><a href="/login">로그인</a>');
  });
  return { api, app, logins: () => logins };
}

test('registrable domain keeps two labels, or three under country second-level suffixes', () => {
  assert.equal(site('gs.toxfence.com'), 'toxfence.com');
  assert.equal(site('api.toxfence.com'), 'toxfence.com');
  assert.equal(site('app.example.co.kr'), 'example.co.kr');
  assert.equal(site('127.0.0.1'), '127.0.0.1');
});

test('login whose API lives on the product\'s own host works; the trace shows steps, the login response and the verdict rules', { timeout: 90000 }, async () => {
  const servers = product('api.example.test');
  const apiPort = await listen(servers.api), appPort = await listen(servers.app);
  const app = `http://app.example.test:${appPort}`;
  const automation = { loginUrl: `${app}/login`, username: 'qa@example.test', successUrl: `${app}/dashboard`, successSelector: '', usernameSelector: '', passwordSelector: '', submitSelector: '',
    allowedOrigins: [], includePaths: [], excludePaths: [], maxPages: 4, maxDepth: 2, maxDurationSeconds: 60, viewportWidth: 1280, viewportHeight: 800, pageLoadTimeoutSeconds: 10 };
  try {
    const traces = [];
    const ok = await probe({ targetUrl: `${app}/`, purpose: 'LOGIN', loginMethod: 'FORM_AUTO', password: 'right-secret', automation }, { browserType, onTrace: trace => { traces.push(trace); } });
    assert.equal(ok.loginVerified, true);
    assert.equal(ok.finalUrl, `${app}/dashboard`);
    // 확인을 마치면 로그아웃해 세션을 남기지 않는다(다음 화면 수집의 중복 로그인 방지)
    assert.deepEqual(ok.trace.steps.map(step => step.label), ['로그인 화면', '로그인 후 화면', '로그아웃']);
    assert.ok(ok.trace.steps.every(step => step.shot && step.url.startsWith(app)));
    assert.ok(ok.trace.checks.some(check => check.rule === '로그인 요청 응답' && check.ok && check.detail.includes(`api.example.test:${apiPort}/v1/auth/login → HTTP 200`)));
    assert.ok(ok.trace.checks.some(check => check.rule === '로그인 후 시작 주소 도달' && check.ok));
    assert.ok(traces.length >= 2, 'each step is published while the test runs');
    assert.ok(!JSON.stringify(ok.trace).includes('right-secret'));

    await assert.rejects(probe({ targetUrl: `${app}/`, purpose: 'LOGIN', loginMethod: 'FORM_AUTO', password: 'wrong', automation }, { browserType }), error => {
      assert.equal(error.message, 'LOGIN_REJECTED');
      assert.ok(error.trace.checks.some(check => check.rule === '로그인 요청 응답' && !check.ok && check.detail.endsWith('HTTP 401')));
      assert.equal(error.trace.steps.at(-1).label, '실패 시점 화면');
      return true;
    });
    assert.equal(servers.logins(), 2);

    // After login the crawl starts at the signed-in page, and the menu loaded from the API host is followed.
    const pages = [];
    const result = await crawl({ targetUrl: `${app}/`, purpose: 'CRAWL', loginMethod: 'FORM_AUTO', password: 'right-secret', automation },
      { browserType, onPage: async page => { pages.push(page); } });
    const urls = pages.filter(page => page.transition?.scope !== 'PRE_AUTH').map(page => page.url);
    assert.equal(urls[0], `${app}/dashboard`);
    assert.ok(urls.includes(`${app}/reports`), `reports reached: ${urls.join(', ')} · ${result.stopReason}`);
    assert.ok(urls.includes(`${app}/security`), 'a password-change screen is captured, not treated as a lost login');
  } finally { servers.app.close(); servers.api.close(); }
});

test('a login request sent to an unrelated site is named instead of a bare login failure', { timeout: 60000 }, async () => {
  const servers = product('auth.other.test');
  await listen(servers.api); const appPort = await listen(servers.app);
  const app = `http://app.example.test:${appPort}`;
  const automation = { loginUrl: `${app}/login`, username: 'qa@example.test', successUrl: '', successSelector: '', usernameSelector: '', passwordSelector: '', submitSelector: '',
    allowedOrigins: [], includePaths: [], excludePaths: [] };
  try {
    await assert.rejects(probe({ targetUrl: `${app}/`, purpose: 'LOGIN', loginMethod: 'FORM_AUTO', password: 'right-secret', automation }, { browserType }), error => {
      assert.equal(error.message, 'LOGIN_REQUEST_BLOCKED');
      assert.equal(error.blockedHost.split(':')[0], 'auth.other.test');
      return true;
    });
    assert.equal(servers.logins(), 0);
    await assert.rejects(probe({ targetUrl: `${app}/`, purpose: 'LOGIN', loginMethod: 'FORM_AUTO', password: 'x',
      automation: { ...automation, usernameSelector: '<input id="_r_0_" type="email">' } }, { browserType }), /LOGIN_SELECTOR_INVALID/);
  } finally { servers.app.close(); servers.api.close(); }
});
