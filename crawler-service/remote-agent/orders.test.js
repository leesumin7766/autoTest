const { test } = require('node:test');
const assert = require('node:assert/strict');
const http = require('node:http');
const { crawl } = require('./walker');

// The LLM's retry instructions, each on a product where the crawler alone gets stuck, and the crawler's own checks on them.
async function run(handler, orders, extra = {}) {
  const asked = [], pages = [], calls = [];
  const server = http.createServer((req, res) => {
    calls.push(`${req.method} ${req.url}`);
    res.setHeader('Content-Type', 'text/html; charset=utf-8'); handler(req, res, calls);
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  try {
    const result = await crawl({ targetUrl: `http://127.0.0.1:${server.address().port}/`, loginMethod: 'NONE', automation: { allowedOrigins: [], includePaths: [], excludePaths: [],
      maxPages: 12, maxDepth: 2, maxDurationSeconds: 90, pageLoadTimeoutSeconds: 8, viewportWidth: 1280, viewportHeight: 800, ...extra } }, {
      onPage: async page => pages.push(page),
      onReview: async payload => { asked.push(...payload.items); return { model: 'gemma4:test', knowledge: true, verdicts: payload.items.map(item => ({ id: item.id, verdict: 'RETRY', reason: '근거', ...orders })) }; } });
    const review = name => result.reviews.find(item => item.path.at(-1) === name);
    return { result, pages, asked, calls, review };
  } finally { server.closeAllConnections?.(); server.close(); }
}
const last = page => page.transition.menuPath.at(-1);
const bar = extra => `<div role="progressbar" style="height:30px;background:#eee"><div style="width:0%;height:30px;${extra}"></div></div>`;

test('an empty bar chart (role=progressbar, no animation) is not a loading mark; a moving one is', { timeout: 60000 }, async () => {
  const { result, pages, asked } = await run((req, res) => {
    const nav = '<nav><a href="/">처음</a><a href="/chart">접속 통계</a><a href="/load">로딩 화면</a></nav>';
    if (req.url === '/chart') return res.end(`<title>접속 통계</title>${nav}<h1>접속 통계</h1><p>0 접속수</p>${bar('')}${bar('')}`);
    if (req.url === '/load') return res.end(`<title>로딩</title><style>@keyframes m{to{margin-left:90%}}</style>${nav}<h1>로딩</h1>${bar('width:10%;animation:m 1s infinite')}`);
    res.end(`<title>시작</title>${nav}<h1>시작</h1>`);
  }, { waitSeconds: 0 }, { pageLoadTimeoutSeconds: 3 });
  assert.equal(pages.find(page => last(page) === '접속 통계').transition.outcome, 'CONFIRMED');
  assert.deepEqual(asked.map(item => item.menuPath.at(-1)), ['로딩 화면']);
  assert.deepEqual(asked[0].loadingMarks, ['progressbar']);
  assert.ok(asked[0].stableSeconds >= 1, 'the reviewer sees how long the screen has not changed');
  assert.equal(result.incompleteCount, 1);
});

for (const live of [false, true]) test(`ignoreLoading accepts a loading mark that never ends only if the screen stays the same (${live ? 'still changing' : 'unchanged'})`, { timeout: 60000 }, async () => {
  const { result, review } = await run((req, res) => {
    const nav = '<nav><a href="/">처음</a><a href="/busy">현황</a></nav>';
    if (req.url === '/busy') return res.end(`<title>현황</title>${nav}<h1>현황</h1><section aria-busy="true"><p id="n">내용 표시됨</p></section>${live ? '<script>let i=0;setInterval(()=>n.textContent="불러오는 중 "+(++i),700)</script>' : ''}`);
    res.end(`<title>시작</title>${nav}<h1>시작</h1>`);
  }, { ignoreLoading: true });
  assert.equal(review('현황').retryResult, live ? 'STILL_FAILING' : 'RESOLVED');
  assert.equal(Boolean(review('현황').loadingIgnored), !live);
  assert.equal(result.incompleteCount, live ? 1 : 0);
  assert.equal(result.reviewKnowledge, true);
});

// The side menu forgets that its group was open: the menu is seen once and is folded away on every later visit.
const folding = (req, res, calls) => {
  if (req.url === '/users') return res.end('<title>사용자 관리</title><nav><a href="/">처음</a></nav><h1>사용자 목록</h1>');
  const open = calls.filter(call => call === 'GET /').length < 3;
  res.end(`<title>시작</title><nav><div><a href="#" id="g">시스템 관리</a><div id="sub" ${open ? '' : 'hidden'}><a href="#" id="u">사용자 관리</a></div></div><button id="danger" type="button">전체 삭제</button></nav><h1>시작</h1>
    <script>g.onclick=e=>{e.preventDefault();sub.hidden=false};u.onclick=e=>{e.preventDefault();location.href='/users'};danger.onclick=()=>{location.href='/hit'}</script>`);
};
test('openFirst opens the named group and the menu screen is collected with that step recorded', { timeout: 60000 }, async () => {
  const { result, pages, asked, review } = await run(folding, { openFirst: ['없는 메뉴', '시스템 관리'] });
  const item = asked.find(item => item.menuPath.at(-1) === '사용자 관리');
  assert.equal(item.reason, 'NAVIGATION_NOT_AVAILABLE');
  assert.ok(item.openers.includes('시스템 관리') && !item.openers.includes('전체 삭제'));
  assert.equal(review('사용자 관리').retryResult, 'RESOLVED', JSON.stringify([result.reviews, result.skipped]));
  assert.deepEqual([review('사용자 관리').opened, review('사용자 관리').notOpened], [['시스템 관리'], ['없는 메뉴']]);
  const page = pages.find(page => last(page) === '사용자 관리');
  assert.equal(page.title, '사용자 관리');
  assert.deepEqual(page.transition.steps.map(step => step.label), ['시스템 관리', '사용자 관리']);
  assert.equal(result.navigationFailureCount, 0);
});
test('a dangerous name in openFirst is never clicked', { timeout: 60000 }, async () => {
  const { calls, review } = await run(folding, { openFirst: ['전체 삭제'] });
  assert.ok(!calls.includes('GET /hit'));
  assert.equal(review('사용자 관리').retryResult, 'STILL_FAILING');
  assert.deepEqual(review('사용자 관리').instructions.openFirst, []);
});

for (const redirects of [false, true]) test(`openLink opens the link with the menu's own name and refuses a redirect elsewhere (${redirects ? 'redirected' : 'opened'})`, { timeout: 60000 }, async () => {
  const { pages, asked, review } = await run((req, res) => {
    const nav = '<nav><a href="/">처음</a><button type="button">보고서</button></nav>';
    if (req.url.startsWith('/reports')) { if (redirects) { res.writeHead(302, { Location: '/other' }); return res.end(); } return res.end(`<title>보고서</title>${nav}<h1>보고서 목록</h1>`); }
    if (req.url === '/other') return res.end(`<title>다른 화면</title>${nav}<h1>다른 화면</h1>`);
    res.end(`<title>시작</title>${nav}<h1>시작</h1><div hidden><a href="/reports?id=1">보고서</a><a href="/remove-all">정리</a></div>`);
  }, { openLink: true });
  assert.equal(asked[0].sameNameLink, true);
  assert.ok(!JSON.stringify(asked).includes('id=1'), 'addresses with parameters are not sent');
  assert.equal(review('보고서').retryResult, redirects ? 'STILL_FAILING' : 'RESOLVED');
  assert.equal(pages.some(page => page.title === '다른 화면'), false, 'another screen is not stored as this menu');
  assert.equal(pages.some(page => page.title === '보고서' && last(page) === '보고서'), !redirects);
});

test('a link named 권한그룹 관리 is an ordinary menu; a button that raises privileges stays untouched', { timeout: 60000 }, async () => {
  const { pages, calls } = await run((req, res) => {
    const nav = '<nav><a href="/">처음</a><a href="/auth">권한그룹 관리</a><button type="button" onclick="location.href=\'/raise\'">관리자 권한 얻기</button><a href="/?lang=en">English</a></nav>';
    res.end(req.url === '/auth' ? `<title>권한그룹</title>${nav}<h1>권한그룹 목록</h1>` : `<title>시작</title>${nav}<h1>시작</h1>`);
  }, {});
  assert.ok(pages.some(page => last(page) === '권한그룹 관리' && page.transition.outcome === 'CONFIRMED'));
  assert.ok(!calls.includes('GET /raise') && !calls.includes('GET /?lang=en'));
});

test('the LLM calling a finished screen "expected" is checked the same way before it is accepted', { timeout: 60000 }, async () => {
  const { result, review } = await run((req, res) => {
    const nav = '<nav><a href="/">처음</a><a href="/busy">현황</a></nav>';
    res.end(req.url === '/busy' ? `<title>현황</title>${nav}<h1>현황</h1><section aria-busy="true">0 접속수</section>` : `<title>시작</title>${nav}<h1>시작</h1>`);
  }, { verdict: 'EXPECTED' });
  assert.deepEqual([review('현황').verdict, review('현황').retryResult, review('현황').loadingIgnored], ['RETRY', 'RESOLVED', true]);
  assert.equal(result.coverageStatus, 'COMPLETE');
});
