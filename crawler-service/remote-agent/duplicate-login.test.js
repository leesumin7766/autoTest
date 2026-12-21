const { test } = require('node:test');
const assert = require('node:assert/strict');
const http = require('node:http');
const { probe } = require('./probe');
const { crawl, duplicateLoginMessage } = require('./engine');

// A product that refuses a second live session of the same account until the user confirms
// ("이미 해당 아이디로 로그인되어 있습니다. 무시하고 로그인 하시겠습니까?"), like the 2026-12-21 production site.
// prompt: 'modal' draws an in-page SweetAlert-style box, 'native' uses window.confirm().
function product(prompt) {
  const state = { active: 0, posts: [], logouts: 0 };
  const page = `<title>로그인</title><form id="f" action="/login.do"><input name="userId"><input type="password" name="pswd"><button type="submit">로그인</button></form>
<script>
const form = document.getElementById('f');
const send = extra => fetch('/login.do', { method: 'POST', body: new URLSearchParams(new FormData(form)).toString() + extra,
  headers: { 'Content-Type': 'application/x-www-form-urlencoded' } }).then(r => r.json());
form.addEventListener('submit', event => {
  event.preventDefault();
  send('').then(data => {
    if (data.ok) return location.href = '/main';
    if (data.dpcnLogin !== 'Y') return;
    const message = '이미 해당 아이디로 로그인되어 있습니다. 무시하고 로그인 하시겠습니까?';
    if (${JSON.stringify(prompt)} === 'native') { if (confirm(message)) send('&dpcnLogin=Y').then(() => location.href = '/main'); return; }
    const box = document.createElement('div');
    box.className = 'swal2-popup';
    box.innerHTML = '<h2>' + message + '</h2><button class="swal2-confirm">확인</button><button class="swal2-cancel">취소</button>';
    document.body.append(box);
    box.querySelector('.swal2-confirm').onclick = () => send('&dpcnLogin=Y').then(() => location.href = '/main');
    box.querySelector('.swal2-cancel').onclick = () => box.remove();
  });
});
</script>`;
  const server = http.createServer((req, res) => {
    res.setHeader('Content-Type', 'text/html; charset=utf-8');
    if (req.url === '/login') return res.end(page);
    if (req.url === '/login.do' && req.method === 'POST') {
      let body = ''; req.on('data', chunk => { body += chunk; }); req.on('end', () => {
        const form = new URLSearchParams(body);
        state.posts.push(form.get('dpcnLogin') || '');
        res.setHeader('Content-Type', 'application/json');
        if (form.get('userId') !== 'test' || form.get('pswd') !== 'test-secret') return res.end(JSON.stringify({ error: 'Y' }));
        if (state.active > 0 && form.get('dpcnLogin') !== 'Y') return res.end(JSON.stringify({ error: 'N', dpcnLogin: 'Y' }));
        state.active = 1;
        res.setHeader('Set-Cookie', 'sid=ok; Path=/');
        res.end(JSON.stringify({ error: 'N', ok: true }));
      }); return;
    }
    if (!req.headers.cookie?.includes('sid=ok')) { res.writeHead(302, { Location: '/login' }); return res.end(); }
    if (req.url === '/logout.do') { state.logouts++; state.active = 0; res.writeHead(302, { Location: '/login', 'Set-Cookie': 'sid=; Path=/; Max-Age=0' }); return res.end(); }
    if (req.url === '/main') return res.end('<title>메인</title><nav><a href="/report">보고서</a></nav><a href="/logout.do">로그아웃</a>');
    if (req.url === '/report') return res.end('<title>보고서</title><h1>보고서 목록</h1><a href="/main">메인</a>');
    res.statusCode = 404; res.end('not found');
  });
  return { server, state };
}
async function started(prompt) {
  const site = product(prompt);
  await new Promise(resolve => site.server.listen(0, '127.0.0.1', resolve));
  const origin = `http://127.0.0.1:${site.server.address().port}`;
  site.job = { targetUrl: `${origin}/main`, loginMethod: 'FORM_AUTO', password: 'test-secret', automation: {
    username: 'test', loginUrl: `${origin}/login`, successUrl: '', successSelector: '', usernameSelector: '', passwordSelector: '',
    submitSelector: '', allowedOrigins: [], includePaths: [], excludePaths: ['/logout*'], maxPages: 10, maxDepth: 3,
    maxDurationSeconds: 30, viewportWidth: 800, viewportHeight: 600 } };
  site.close = () => new Promise(resolve => site.server.close(resolve));
  return site;
}

test('duplicate-login messages are recognised, other confirms are not', () => {
  assert.equal(duplicateLoginMessage('이미 해당 아이디로 로그인되어 있습니다. 무시하고 로그인 하시겠습니까?'), true);
  assert.equal(duplicateLoginMessage('다른 PC에서 접속 중인 계정입니다. 기존 접속을 종료할까요?'), true);
  assert.equal(duplicateLoginMessage('This account is already logged in on another device.'), true);
  assert.equal(duplicateLoginMessage('선택한 항목을 삭제하시겠습니까?'), false);
  assert.equal(duplicateLoginMessage('로그아웃 하시겠습니까?'), false);
});

test('login check continues past the duplicate-session prompt and logs out afterwards', { timeout: 60000 }, async () => {
  const site = await started('modal');
  try {
    site.state.active = 1; // the same account is signed in somewhere else
    const result = await probe({ ...site.job, purpose: 'LOGIN' });
    assert.equal(result.loginVerified, true);
    assert.deepEqual(site.state.posts, ['', 'Y']);
    assert.equal(site.state.logouts, 1);
    assert.equal(site.state.active, 0, 'the check leaves no live session behind');
    assert.ok(result.trace.steps.some(step => step.label === '로그아웃' && step.note.includes('로그아웃했습니다')));
  } finally { await site.close(); }
});

test('the crawl right after a login check logs in, even when another session is still live', { timeout: 90000 }, async () => {
  const site = await started('modal');
  try {
    await probe({ ...site.job, purpose: 'LOGIN' });
    assert.deepEqual(site.state.posts, ['']);
    site.state.active = 1; // e.g. the tester is still signed in with this account in a browser
    const pages = [];
    const result = await crawl(site.job, { onPage: async page => pages.push(page) });
    assert.deepEqual(site.state.posts, ['', '', 'Y']);
    assert.ok(result.pageCount >= 2);
    assert.ok(pages.some(page => page.title === '보고서'));
  } finally { await site.close(); }
});

test('a native confirm() asking about the other session is accepted too', { timeout: 60000 }, async () => {
  const site = await started('native');
  try {
    site.state.active = 1;
    const result = await probe({ ...site.job, purpose: 'LOGIN' });
    assert.equal(result.loginVerified, true);
    assert.deepEqual(site.state.posts, ['', 'Y']);
  } finally { await site.close(); }
});
