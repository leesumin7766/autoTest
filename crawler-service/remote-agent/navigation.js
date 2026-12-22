const { normalizedUrl, dangerous, logoutWord } = require('./engine');
const { visibleFrames, hash } = require('./screen');

async function navigation(page, policy) {
  const result = [];
  let contextPath = [];
  for (const frame of await visibleFrames(page, policy)) {
    try {
      const frameUrl = normalizedUrl(frame.url());
      const items = await frame.evaluate(() => {
        const selectors = 'nav,[role="navigation"],[role="menu"],[role="menubar"],[role="tablist"],aside,.sidebar,#sidebar,header,[role="banner"],.ct-topnav-content,[role="toolbar"],footer,[role="contentinfo"]';
        // A closed accordion group often only clips its links (grid-template-rows:0fr, max-height:0 + overflow:hidden):
        // they keep a size but cannot be clicked. A clipping ancestor (not a scroll container) must show part of them.
        const visible = node => {
          const r = node.getBoundingClientRect();
          if (!(r.width > 0 && r.height > 0) || getComputedStyle(node).visibility === 'hidden') return false;
          for (let ancestor = node.parentElement; ancestor && ancestor !== document.body; ancestor = ancestor.parentElement) {
            const style = getComputedStyle(ancestor);
            if (!/hidden|clip/.test(style.overflowX + ' ' + style.overflowY)) continue;
            const box = ancestor.getBoundingClientRect();
            if (Math.min(r.right, box.right) - Math.max(r.left, box.left) < 1 || Math.min(r.bottom, box.bottom) - Math.max(r.top, box.top) < 1) return false;
          }
          return true;
        };
        const label = node => (node?.getAttribute('aria-label') || node?.innerText || '').trim().replace(/\s+/g, ' ').slice(0, 160);
        const ownLabel = container => [...container.querySelectorAll('a,button,[role="menuitem"],[role="tab"],span')]
          .find(node => node.closest('li,[role="treeitem"]') === container && visible(node) && label(node));
        const selector = node => {
          const parts = [];
          for (let current = node; current && current !== document.documentElement; current = current.parentElement) {
            if (current.id) { parts.unshift('#' + CSS.escape(current.id)); break; }
            const siblings = [...current.parentElement.children].filter(other => other.tagName === current.tagName);
            parts.unshift(current.tagName.toLowerCase() + ':nth-of-type(' + (siblings.indexOf(current) + 1) + ')');
          }
          return parts.join(' > ');
        };
        const entries = [], seen = new Set();
        const finish = () => entries.sort((a,b)=>a._node===b._node?0:(a._node.compareDocumentPosition(b._node)&Node.DOCUMENT_POSITION_FOLLOWING)?-1:1)
          .map(({_node,...item},order)=>({...item,order}));
        for (const root of document.querySelectorAll(selectors)) {
          if (root.closest('.pagination,[data-slot="pagination"]') || /pagination|paging|breadcrumb|페이지\s*(이동|네이션|번호)|현재\s*위치/i.test(root.getAttribute('aria-label') || '')) continue;
          for (const node of root.querySelectorAll('a,button,[role="menuitem"],[role="tab"]')) {
            if (seen.has(node) || !visible(node) || !label(node) || node.getAttribute('aria-haspopup') === 'listbox') continue;
            if (/^(collapse sidebar|expand sidebar|사이드바\s*(접기|펼치기))$/i.test(label(node))) continue;
            if (node.closest(selectors) !== root) continue;
            seen.add(node);
            const parents = [];
            for (let ancestor = node.parentElement; ancestor && ancestor !== root; ancestor = ancestor.parentElement) {
              const heading = [...ancestor.children].find(child => child !== node && visible(child) &&
                (child.matches('h2,h3,h4,[role="heading"]') || (child.matches('button') && child.nextElementSibling?.contains(node) &&
                  (child.hasAttribute('aria-expanded') || child.nextElementSibling.matches('[role="group"],[role="menu"],ul') || Boolean(child.nextElementSibling.querySelector('a,[role="menuitem"]'))))));
              if (heading && label(heading) && !parents.includes(label(heading))) parents.unshift(label(heading));
              if (ancestor.matches('section[aria-labelledby],[role="group"][aria-labelledby]')) {
                const heading = document.getElementById(ancestor.getAttribute('aria-labelledby'));
                if (heading && label(heading) && !parents.includes(label(heading))) parents.unshift(label(heading));
              } else if (ancestor.matches('li,[role="treeitem"]') && ownLabel(ancestor) !== node) {
                const parent = ownLabel(ancestor); if (parent && !parents.includes(label(parent))) parents.unshift(label(parent));
              }
            }
            const href = node.getAttribute('href');
            const header = node.closest('header,[role="banner"],.ct-topnav-content');
            const footer = node.closest('footer,[role="contentinfo"]');
            const bar = header && !header.closest('main,article,aside,.sidebar,#sidebar') ? 'HEADER'
              : footer && !footer.closest('main,article,aside,.sidebar,#sidebar') ? 'FOOTER' : '';
            const location = bar ? bar
              : node.closest('aside,.sidebar,#sidebar') || root.matches('nav,[role="navigation"],[role="menu"],[role="menubar"]') ? 'SIDEBAR' : 'CONTENT';
            const group = node.matches('button') && node.nextElementSibling &&
              (node.nextElementSibling.matches('ul,[role="group"],[role="menu"]') || Boolean(node.nextElementSibling.querySelector('a,[role="menuitem"]')));
            const tab = node.getAttribute('role') === 'tab' || root.matches('[role="tablist"],.pf-m-subnav');
            const section = root.getAttribute('aria-label') || (tab ? '탭' : '메뉴');
            const preference = /collapse sidebar|expand sidebar|dark mode|light mode|theme|language|한국어|english|다크 모드|라이트 모드|테마|언어|사이드바/i.test(label(node));
            // "관리자 권한 얻기" buttons change the session, but a link named "권한그룹 관리" is an ordinary menu screen.
            const elevation = /administrat|elevat|superuser|권한|관리.*접근/i.test(label(node)) && !(node.matches('a') && /^https?:/.test(node.href) && href && !href.startsWith('#'));
            const plain = !node.form && !root.matches('[role="toolbar"]') && !preference && !elevation;
            entries.push({ path: [section.slice(0, 160), ...parents, label(node)].slice(0, 12),
              url: href && href !== '#' ? node.href : '',
              kind: group && !['HEADER','FOOTER'].includes(location) ? 'GROUP' : tab ? 'TAB' : href && href !== '#' ? 'LINK' : 'BUTTON',
              selected: node.getAttribute('aria-selected') === 'true' || node.getAttribute('aria-current') === 'page',
              location, barConfirmed: Boolean(bar), hierarchyVersion: 2,
              canExplore: location !== 'HEADER' && plain, openable: plain, expanded: node.getAttribute('aria-expanded') === 'true',
              selector: selector(node), order: entries.length, _node:node });
            if (entries.length >= 500) return finish();
          }
        }
        return finish();
      });
      if (frame === page.mainFrame()) contextPath = items.find(item => item.selected && item.kind === 'LINK')?.path || [];
      for (const item of items) {
        if (frame === page.mainFrame() && item.kind === 'TAB' && contextPath.length) item.path = [...contextPath,...item.path].slice(0,12);
        if (frame !== page.mainFrame() && contextPath.length) item.path = [...contextPath, ...item.path].slice(0, 12);
        // A logout menu is explorable but marked: the walker clicks it last. Other risky words still block the menu.
        item.logout = logoutWord.test(item.path.at(-1));
        if (item.path.some(part => dangerous.test(part.replace(logoutWord, '')))) item.canExplore = false;
        if (item.url) { try { if (!policy.page(item.url)) { item.canExplore = false; item.url = ''; } } catch { item.canExplore = false; item.url = ''; } }
        const key = hash({ path: item.path, kind: item.kind, control: item.selector,
          frame: frame === page.mainFrame() ? 'main' : frameUrl.split('#')[0] });
        const action = { menuKey: key, selector: item.selector, frameUrl, main: frame === page.mainFrame(), label: item.path.at(-1), kind: item.kind, path: item.path, url: item.url, logout: item.logout,
          openable: item.openable && !item.path.some(part => dangerous.test(part)) && !item.logout, expanded: item.expanded };
        delete item.selector; delete item.openable; delete item.expanded;
        result.push({ ...item, url: item.url ? normalizedUrl(item.url) : '', frameUrl, menuKey: key, _action: action });
        if (result.length >= 500) return result;
      }
    } catch { /* Detached frames are observed after the next navigation. */ }
  }
  return result;
}

const squash = text => String(text || '').replace(/\s+/g, '');
const sameMenu = action => item => item.canExplore !== false && item.kind === action.kind
  && item._action.main === action.main && (action.main || item.frameUrl === action.frameUrl)
  && JSON.stringify(item.path) === JSON.stringify(action.path) && item.url === (action.url ? normalizedUrl(action.url) : '');
// After the LLM's instructions the menu may sit under another heading: accept the only one with the same name, kind and address.
const sameName = action => item => item.canExplore !== false && item.kind === action.kind && item._action.main === action.main
  && squash(item.path.at(-1)) === squash(action.label) && item.url === (action.url ? normalizedUrl(action.url) : '');
const findMenu = (nodes, action, loose) => {
  const exact = nodes.filter(sameMenu(action));
  return exact.length || !loose ? exact : nodes.filter(sameName(action));
};

// Opens a menu group named by the LLM. The name is only looked up among the menus on the screen; one clear match is clicked.
async function openMenu(page, name, policy, end) {
  const matches = (await navigation(page, policy)).filter(item => item._action.openable && squash(item.path.at(-1)) === squash(name));
  if (matches.length !== 1) return null;
  const action = matches[0]._action;
  if (action.expanded) return action;
  const frame = action.main ? page.mainFrame() : (await visibleFrames(page, policy)).find(frame => normalizedUrl(frame.url()) === action.frameUrl);
  if (!frame) return null;
  await frame.locator(action.selector).click({ timeout: Math.max(1, Math.min(10000, end - Date.now())) });
  return action;
}

// The address of the only link on the page (shown or folded away) with the menu's own name. The address itself never comes from the LLM.
const riskyAddress = href => { try { return dangerous.test(decodeURIComponent(href)); } catch { return true; } };
async function menuLink(page, action, policy) {
  const links = await page.evaluate(() => [...document.querySelectorAll('a[href]')].filter(node => !(node.getAttribute('href') || '').startsWith('#'))
    .map(node => ({ text: node.getAttribute('aria-label') || node.textContent || '', href: node.href })));
  const found = new Set(links.filter(link => squash(link.text) === squash(action.label) && policy.page(link.href)
    && !dangerous.test(link.text) && !riskyAddress(link.href)).map(link => link.href));
  return found.size === 1 ? [...found][0] : null;
}

async function clickNavigation(page, action, policy, end) {
  if (action.kind === 'GROUP' || dangerous.test(action.label.replace(logoutWord, ''))) throw new Error('NAVIGATION_NOT_AVAILABLE');
  const frames = await visibleFrames(page, policy);
  const frame = action.main ? page.mainFrame() : frames.find(frame => normalizedUrl(frame.url()).split('#')[0] === action.frameUrl.split('#')[0]);
  if (!frame) throw new Error('NAVIGATION_NOT_AVAILABLE');
  // Re-observe semantic paths after replay: DOM positions may shift as menus expand.
  const matches = findMenu(await navigation(page, policy), action, action.loose);
  if (matches.length !== 1) throw new Error('NAVIGATION_NOT_AVAILABLE');
  const node = frame.locator(matches[0]._action.selector);
  const valid = await node.evaluate((node, label) => {
    const text = (node.getAttribute('aria-label') || node.innerText || '').trim().replace(/\s+/g, ' ').slice(0, 160);
    return text === label && !node.form && Boolean(node.closest('nav,[role="navigation"],[role="menu"],[role="menubar"],[role="tablist"],aside,.sidebar,#sidebar'));
  }, action.label);
  if (!valid) throw new Error('NAVIGATION_NOT_AVAILABLE');
  await node.click({ timeout: Math.max(1, Math.min(10000, end - Date.now())) });
}

async function expandNavigation(page, policy) {
  for (const frame of await visibleFrames(page, policy)) {
    const groups = frame.locator('nav button[aria-expanded="false"], [role="navigation"] button[aria-expanded="false"], aside button[aria-expanded="false"]');
    for (let index = 0; index < Math.min(await groups.count(), 20); index++) {
      const group = groups.nth(index);
      const safe = await group.evaluate(node => !node.form && !node.hasAttribute('aria-haspopup') &&
        (node.nextElementSibling?.matches('ul,[role="group"],[role="menu"]') || Boolean(node.nextElementSibling?.querySelector('a,[role="menuitem"]')) || document.getElementById(node.getAttribute('aria-controls'))?.matches('ul,[role="group"],[role="menu"]'))).catch(() => false);
      if (safe && await group.isVisible() && !dangerous.test(await group.innerText())) await group.click({ timeout: 1500 }).catch(() => {});
    }
  }
}

module.exports = { navigation, clickNavigation, expandNavigation, openMenu, menuLink, findMenu };
