const { test } = require('node:test');
const assert = require('node:assert/strict');
const http = require('node:http');
const { crawl } = require('./engine');

const listen = server => new Promise(resolve => server.listen(0, '127.0.0.1', () => resolve(server.address().port)));
// A product with a menu that points at the current screen (대시보드), a menu that does nothing (고장 메뉴) and a logout button.
function product() {
  const calls = { logout: 0, order: [] };
  const layout = (title, body) => `<title>${title}</title><aside><nav>
    <a href="/dashboard">대시보드</a><a href="/reports">보고서</a>
    <button id="broken" type="button">고장 메뉴</button><button id="out" type="button">로그아웃</button></nav></aside><main><h1>${title}</h1>${body}</main>
    <script>if(!document.cookie.includes('s=1'))location.href='/login';
    out.onclick=async()=>{if(!confirm('로그아웃 하시겠습니까?'))return;await fetch('/api/logout',{method:'POST'});location.href='/login'}</script>`;
  const server = http.createServer((req, res) => {
    calls.order.push(`${req.method} ${req.url}`);
    if (req.url === '/api/login' && req.method === 'POST') {
      let body = ''; req.on('data', chunk => { body += chunk; });
      req.on('end', () => {
        const ok = body.includes('right-secret');
        res.writeHead(ok ? 200 : 401, { 'Content-Type': 'application/json', ...(ok ? { 'Set-Cookie': 's=1; Path=/' } : {}) }); res.end('{}');
      });
      return;
    }
    if (req.url === '/api/logout' && req.method === 'POST') { calls.logout++; res.writeHead(200, { 'Set-Cookie': 's=; Path=/; Max-Age=0' }); return res.end('{}'); }
    res.setHeader('Content-Type', 'text/html; charset=utf-8');
    if (req.url === '/login') return res.end(`<title>Login</title><input type="email"><input type="password"><button id="go" type="button">로그인</button>
      <script>go.onclick=async()=>{const r=await fetch('/api/login',{method:'POST',body:document.querySelector('[type=password]').value});if(r.ok)location.href='/dashboard'}</script>`);
    if (req.url === '/dashboard') return res.end(layout('대시보드', '<p>이번 달 분석 6회</p>'));
    if (req.url === '/reports') return res.end(layout('보고서', '<p>보고서 목록</p>'));
    return res.end('<title>Home</title><a href="/login">로그인</a>');
  });
  return { server, calls };
}
async function run(onReview, password = 'right-secret') {
  const { server, calls } = product();
  const port = await listen(server), app = `http://127.0.0.1:${port}`;
  const automation = { loginUrl: `${app}/login`, username: 'qa@example.test', successUrl: `${app}/dashboard`, successSelector: '', usernameSelector: '', passwordSelector: '', submitSelector: '',
    allowedOrigins: [], includePaths: [], excludePaths: ['/logout*'], maxPages: 20, maxDepth: 3, maxDurationSeconds: 120, viewportWidth: 1280, viewportHeight: 800, pageLoadTimeoutSeconds: 5 };
  const pages = [], asked = [];
  try {
    const result = await crawl({ targetUrl: `${app}/`, purpose: 'CRAWL', loginMethod: 'FORM_AUTO', password, automation }, {
      onPage: async page => { pages.push(page); },
      onReview: onReview && (async payload => { asked.push(payload); return onReview(payload); }) });
    return { result, pages, asked, calls };
  } finally { server.close(); }
}
const last = page => page.transition?.menuPath?.at(-1);
const answer = (payload, verdict, extra = {}) => ({ verdicts: payload.items.map(item => ({ id: item.id, verdict: item.menuPath.at(-1) === '고장 메뉴' ? verdict : 'UNKNOWN',
  reason: '다른 화면에서도 눌러도 아무 변화가 없다', waitSeconds: 0, fromOtherScreen: false, ...extra })), model: 'gemma4:test', usage: { input: 1200, output: 80, cacheRead: 0, cacheWrite: 0 } });

test('a menu pointing at the current screen is settled by clicking it from another screen; a dead menu goes to Claude and is recorded as no response; logout is clicked last', { timeout: 120000 }, async () => {
  const { result, pages, asked, calls } = await run(payload => answer(payload, 'NO_RESPONSE'));
  assert.equal(asked.length, 1, 'one review per run');
  assert.deepEqual(asked[0].items.map(item => item.menuPath.at(-1)), ['고장 메뉴'], 'only what the crawler could not settle is sent');
  const item = asked[0].items[0];
  assert.equal(item.kind, 'NO_STATE_CHANGE'); assert.equal(item.recheck, 'OTHER_SCREEN');
  assert.ok(Buffer.from(item.image, 'base64').subarray(0, 2).equals(Buffer.from([0xff, 0xd8])), 'a masked JPEG screenshot is attached');
  assert.ok(!JSON.stringify(asked).includes('right-secret'));
  assert.ok(result.reviews.some(review => review.by === 'RECHECK' && review.path.at(-1) === '대시보드' && review.verdict === 'EXPECTED'));
  assert.ok(result.reviews.some(review => review.by === 'LLM' && review.model === 'gemma4:test' && review.path.at(-1) === '고장 메뉴' && review.verdict === 'NO_RESPONSE'));
  assert.equal(pages.find(page => last(page) === '고장 메뉴').transition.review.verdict, 'NO_RESPONSE');
  assert.equal(result.noChangeCount, 0); assert.equal(result.coverageStatus, 'COMPLETE');
  assert.equal(result.reviewUsage.input, 1200);
  // Logout: exactly once, as the very last screen, after every other menu.
  assert.equal(calls.logout, 1);
  assert.equal(last(pages.at(-1)), '로그아웃');
  assert.equal(pages.filter(page => last(page) === '로그아웃').length, 1);
  assert.deepEqual(pages.map(page => page.pageIndex), pages.map((_, index) => index), 'held pages keep the page order consistent');
});

test('Claude asks for a retry: the crawler tries once more and reports that it still fails', { timeout: 120000 }, async () => {
  const { result, pages, asked } = await run(payload => answer(payload, 'RETRY', { waitSeconds: 1, fromOtherScreen: true }));
  assert.equal(asked.length, 1);
  assert.ok(result.reviews.some(review => review.path.at(-1) === '고장 메뉴' && review.verdict === 'RETRY' && review.retryResult === 'STILL_FAILING'));
  assert.equal(result.noChangeCount, 1); assert.equal(result.coverageStatus, 'INCOMPLETE');
  const dead = pages.filter(page => last(page) === '고장 메뉴');
  assert.equal(dead.length, 1, 'the first attempt is replaced by the retry');
  assert.equal(dead[0].transition.review.retryResult, 'STILL_FAILING');
});

test('when the review is unavailable the item stays incomplete with its screen kept', { timeout: 120000 }, async () => {
  const { result, pages } = await run(() => { throw new Error('AGENT_REQUEST_FAILED'); });
  assert.equal(result.reviewError, 'REVIEW_UNAVAILABLE');
  assert.equal(result.noChangeCount, 1);
  assert.ok(pages.some(page => last(page) === '고장 메뉴' && !page.transition.review));
});

test('a rejected login during collection carries the login response as evidence', { timeout: 60000 }, async () => {
  await assert.rejects(run(null, 'wrong'), error => {
    assert.equal(error.message, 'LOGIN_REJECTED');
    assert.equal(error.login.authStatus, 401);
    assert.equal(error.login.outcome, 'REJECTED');
    assert.equal(error.login.path, '/login');
    return true;
  });
});

test('Claude calling a dead menu "expected" is not accepted without proof: it stays open as unknown', { timeout: 120000 }, async () => {
  const { result, pages } = await run(payload => answer(payload, 'EXPECTED'));
  const review = result.reviews.find(item => item.path.at(-1) === '고장 메뉴');
  assert.equal(review.verdict, 'UNKNOWN');
  assert.match(review.reason, /근거가 없어 판단 불가/);
  assert.equal(result.noChangeCount, 1); assert.equal(result.coverageStatus, 'INCOMPLETE');
  assert.equal(pages.find(page => last(page) === '고장 메뉴').transition.review.verdict, 'UNKNOWN');
});

test('the review model is not ready: the crawl goes on and the dead menu is saved as LLM 미검증', { timeout: 120000 }, async () => {
  const { result, pages, asked } = await run(() => ({ error: 'REVIEW_MODEL_NOT_LOADED' }));
  assert.equal(asked.length, 1);
  assert.equal(result.reviewError, 'REVIEW_MODEL_NOT_LOADED');
  assert.equal(result.unreviewedCount, 1, 'the one item sent for review stays unreviewed');
  assert.ok(pages.some(page => last(page) === '고장 메뉴' && !page.transition.review), 'its capture is still saved, without a verdict');
  assert.equal(last(pages.at(-1)), '로그아웃', 'collection continued to the end');
});
