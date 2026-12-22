const { test } = require('node:test');
const assert = require('node:assert/strict');
const http = require('node:http');
const { crawl } = require('./walker');

// The structure of an eGov-style admin product: an accordion side menu whose closed groups are clipped
// (grid-template-rows:0fr + overflow:hidden, so the links still have a size) and menus that move by
// submitting a POST form with a CSRF token. A GET to a menu URL only redirects back to the start.
const menus = { '시스템 관리': [['사용자 관리', '/sy/user.do'], ['메뉴 관리', '/sy/menu.do']], '통계': [['접속 통계', '/sy/stats.do'], ['유형별 통계', '/sy/statsType.do']] };
function product(nav) {
  const calls = { posts: [], gets: [], api: 0 };
  const layout = (title, current) => `<!doctype html><title>${title}</title>
    <style>.cont_submenu{display:grid;grid-template-rows:0fr;transition:all .3s}.link_depth1.active+.cont_submenu{grid-template-rows:1fr}
      .gnb_depth2{overflow:hidden;margin:0;list-style:none}.link_depth2{display:block;padding:10px}</style>
    <aside class="area_side">${nav ? '<nav>' : ''}<ul class="gnb_comm">${Object.entries(menus).map(([group, items]) => `<li><a href="#" class="link_depth1${items.some(([, url]) => url === current) ? ' active' : ''}">${group}</a>
      <div class="cont_submenu"><ul class="gnb_depth2">${items.map(([label, url], index) => `<li><a href="${url}" class="link_depth2" data-menuid="${index + 1}">${label}</a></li>`).join('')}</ul></div></li>`).join('')}</ul>${nav ? '</nav>' : ''}</aside>
    <main><h1>${title}</h1><p>${title} 화면입니다.</p></main>
    <form id="pageForm" method="post"><input type="hidden" name="pageId" value="0"><input type="hidden" name="action" value=""></form>
    <script>
      document.querySelector('.gnb_comm').addEventListener('click', e => {
        const group = e.target.closest('.link_depth1');
        if (group) { e.preventDefault(); const open = group.classList.contains('active');
          document.querySelectorAll('.link_depth1').forEach(node => node.classList.remove('active')); if (!open) group.classList.add('active'); return; }
        const link = e.target.closest('.cont_submenu li a'); if (!link) return;
        e.preventDefault(); const form = document.getElementById('pageForm');
        form.innerHTML += '<input type="hidden" name="_csrf" value="3f1c2a">'; form.pageId.value = link.dataset.menuid; form.action = link.getAttribute('href'); form.submit();
      });
      fetch('/api/track', { method: 'POST', body: 'x' }).catch(() => {});
    </script>`;
  const server = http.createServer((req, res) => {
    let body = ''; req.on('data', chunk => { body += chunk; });
    req.on('end', () => {
      if (req.url.startsWith('/api/')) { calls.api++; res.writeHead(200); return res.end('{}'); }
      res.setHeader('Content-Type', 'text/html; charset=utf-8');
      const menu = Object.values(menus).flat().find(([, url]) => url === req.url);
      if (menu && req.method === 'POST') { calls.posts.push(`${req.url} ${body}`); return res.end(layout(menu[0], menu[1])); }
      calls.gets.push(req.url);
      if (menu) { res.writeHead(302, { Location: '/' }); return res.end(); }
      return res.end(layout('메인', ''));
    });
  });
  return { server, calls };
}

for (const nav of [true, false]) test(`menus that move by a POST form inside clipped accordion groups are all collected; in-page POSTs stay blocked (${nav ? 'nav marks the open group' : 'no marker'})`, { timeout: 120000 }, async () => {
  const { server, calls } = product(nav);
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const pages = [];
  try {
    const result = await crawl({ targetUrl: `http://127.0.0.1:${server.address().port}/`, loginMethod: 'NONE', automation: { allowedOrigins: [], includePaths: [], excludePaths: [],
      maxPages: 20, maxDepth: 3, maxDurationSeconds: 90, pageLoadTimeoutSeconds: 3, viewportWidth: 1280, viewportHeight: 800 } }, { onPage: async page => pages.push(page) });
    const titles = pages.map(page => page.title);
    for (const [label] of Object.values(menus).flat()) assert.ok(titles.includes(label), `${label} 화면 수집 (수집된 화면: ${titles.join(', ')}; 실패: ${JSON.stringify(result.skipped)})`);
    assert.equal(result.navigationFailureCount, 0, JSON.stringify(result.skipped));
    assert.equal(result.coverageStatus, 'COMPLETE');
    const user = pages.find(page => page.title === '사용자 관리');
    assert.deepEqual(user.transition.menuPath, ['메뉴', '시스템 관리', '사용자 관리']);
    assert.deepEqual(user.transition.steps.map(step => step.label), ['시스템 관리', '사용자 관리'], 'the closed group is opened before its menu is clicked');
    assert.ok(calls.posts.some(post => post.startsWith('/sy/user.do pageId=1')), 'the menu form was posted');
    assert.equal(calls.api, 0, 'a POST that is not a menu move (fetch) is still blocked');
  } finally { server.close(); }
});

// A menu that does nothing at first; after the LLM asks for a retry it leads to a blocked address.
// The retry fails on the browser error page, and the verdict must still appear in the result.
test('a retried menu that ends on a blocked page keeps its LLM verdict in the result', { timeout: 120000 }, async () => {
  let hits = 0;
  const server = http.createServer((req, res) => {
    if (req.url === '/api/hit') { hits++; res.writeHead(200, { 'Content-Type': 'text/plain' }); return res.end(hits >= 3 ? 'go' : 'stay'); }
    res.setHeader('Content-Type', 'text/html; charset=utf-8');
    if (req.url === '/good') return res.end('<title>정상</title><nav><a href="/">처음</a></nav><h1>정상 화면</h1>');
    res.end(`<title>시작</title><nav><a href="/good">정상 메뉴</a><button id="late" type="button">늦은 메뉴</button></nav><h1>시작 화면</h1>
      <script>late.onclick=async()=>{if(await (await fetch('/api/hit')).text()==='go')location.href='/remove-all'}</script>`);
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  try {
    const result = await crawl({ targetUrl: `http://127.0.0.1:${server.address().port}/`, loginMethod: 'NONE', automation: { allowedOrigins: [], includePaths: [], excludePaths: [],
      maxPages: 10, maxDepth: 2, maxDurationSeconds: 90, pageLoadTimeoutSeconds: 3, viewportWidth: 1280, viewportHeight: 800 } }, {
      onPage: async () => {},
      onReview: async payload => ({ model: 'gemma4:test', verdicts: payload.items.map(item => ({ id: item.id, verdict: 'RETRY', reason: '다시 눌러 볼 것', waitSeconds: 0, fromOtherScreen: false })) }) });
    assert.equal(hits, 3, 'clicked, rechecked, then retried after the review');
    const skipped = result.skipped.find(item => item.path.at(-1) === '늦은 메뉴');
    assert.ok(skipped, JSON.stringify(result.skipped));
    assert.equal(skipped.reason, 'ERR_BLOCKED_BY_CLIENT');
    const review = result.reviews.find(item => item.path.at(-1) === '늦은 메뉴');
    assert.ok(review, `the verdict is kept: ${JSON.stringify(result.reviews)}`);
    assert.deepEqual([review.by, review.model, review.verdict, review.retryResult], ['LLM', 'gemma4:test', 'RETRY', 'STILL_FAILING']);
  } finally { server.close(); }
});
