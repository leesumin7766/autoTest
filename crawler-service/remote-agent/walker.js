const { chromium } = require('playwright');
const { scope, normalizedUrl, dangerous, logoutWord, login, signedOut, loginRequest, duplicateLoginMessage } = require('./engine');
const { navigation, clickNavigation, expandNavigation, openMenu, menuLink, findMenu } = require('./navigation');
const { waitForScreen, screenState, observe } = require('./screen');
const { languagePolicy, preferKorean, inspectLanguage } = require('./language');
const { retryPlan } = require('./retry');
const { sessionOptions } = require('./session');

// Items the crawler could not settle by itself go to a reviewer (an LLM, through the management server) once per run.
// It answers with a fixed set of instructions (instructionsOf); the crawler checks each one on the live screen before acting.
const REVIEW_LIMIT = 20, REVIEW_IMAGES = 10;
const instructionsOf = verdict => ({
  openFirst: (Array.isArray(verdict.openFirst) ? verdict.openFirst : []).filter(name => typeof name === 'string' && name.trim() && !dangerous.test(name)).slice(0, 3).map(name => name.trim().slice(0, 160)),
  openLink: verdict.openLink === true, ignoreLoading: verdict.ignoreLoading === true,
  waitSeconds: Math.max(0, Math.min(30, Number(verdict.waitSeconds) || 0)), fromOtherScreen: verdict.fromOtherScreen === true });
const navKey = node => `${node.kind}|${JSON.stringify(node.path)}`;

async function crawl(job, { signal, onPage, onProgress = async () => {}, onReview = null, browserType = chromium } = {}) {
  if (!['NONE', 'FORM_AUTO', 'BASIC_AUTH', 'SSO'].includes(job.loginMethod)) throw new Error('LOGIN_METHOD_UNSUPPORTED');
  const options = job.automation, policy = scope(job);
  const seconds = options.pageLoadTimeoutSeconds ?? 60;
  if (!Number.isInteger(seconds) || seconds < 1 || seconds > 60) throw new Error('CRAWL_SCOPE_INVALID');
  const deadline = Date.now() + options.maxDurationSeconds * 1000;
  const browser = await browserType.launch({ headless: true });
  const stop = () => { void browser.close().catch(() => {}); };
  const timer = setTimeout(stop, options.maxDurationSeconds * 1000);
  signal?.addEventListener('abort', stop, { once: true });
  let count = job.resume?.pageCount || 0, bytes = job.resume?.bytes || 0, depthLimited = false, incomplete = 0, failed = 0, noChange = 0;
  const prior = new Map();
  for (const page of job.resume?.pages || []) prior.set(page.transition?.menuKey || '', page);
  const settled = page => ['EXPECTED', 'NO_RESPONSE'].includes(page.transition?.review?.verdict);
  const pendingPrior = new Set([...prior].filter(([,page]) => (page.screenState?.readiness !== 'READY' || page.transition?.outcome !== 'CONFIRMED') && !settled(page)).map(([key]) => key));
  const uniqueScreens = new Set();
  for (const page of prior.values()) if(page.screenState?.readiness === 'READY' && page.transition?.outcome === 'CONFIRMED')uniqueScreens.add(page.screenState.screenKey);
  const retry=retryPlan(job.retrySelection), recovered=new Set();
  const skipped = retry?(job.resume?.skipped||[]).filter(item=>!retry.covers(item)):[];
  failed=skipped.length;
  if(retry)for(const item of skipped)pendingPrior.add(item.menuKey||'');
  if(retry)for(const target of retry.targets)pendingPrior.add(target.menuKey);
  const languageSetup=languagePolicy(job.resume);
  let collectionLanguage={requested:'ko',browserLocale:languageSetup.browserLocale || 'default',status:'UNCONFIRMED',detected:'unknown',switched:false};
  let authenticating = job.loginMethod === 'FORM_AUTO', blockedHost = null, authStatus = 0;
  // Logout is a product function too: it is clicked once, after every other menu, and ends the run.
  let logoutItem = null, loggingOut = false;
  // Menus of many admin products move by submitting a POST form (pageId + CSRF token). Right after a menu
  // click, one same-site page navigation by POST is let through; every other non-GET request stays blocked.
  let menuPosts = 0;
  const postText = request => { try { const text = request.postData() || ''; try { return decodeURIComponent(text.replace(/\+/g, ' ')); } catch { return text; } } catch { return ''; } };
  // Menus that did not change the screen are tried again later from another screen before anything is concluded.
  const recheckLater = [], sources = new Map();
  // Anomalies for review; pages of anomalies wait (held) so the review can be stored with them.
  const anomalies = [], held = [], reviews = [];
  let reviewDone = false, reviewUsage = null, reviewError = null, unreviewed = 0, reviewKnowledge = false;
  const authPosts = new Set([new URL(options.loginUrl || job.targetUrl).pathname]);
  // After logging in, collection starts at the page the product shows signed-in users (for example /dashboard),
  // not at the public entry link used to reach the product.
  const entryUrl = job.loginMethod !== 'NONE' && options.successUrl && policy.page(options.successUrl) ? options.successUrl : job.targetUrl;
  const redact = value => typeof value === 'string' ? (job.password ? value.replaceAll(job.password, '[REDACTED]') : value)
    : Array.isArray(value) ? value.map(redact) : value && typeof value === 'object'
      ? Object.fromEntries(Object.entries(value).map(([key, item]) => [key, redact(item)])) : value;
  const sessionExpired = () => { const error = new Error('SESSION_EXPIRED'); if (blockedHost) error.blockedHost = blockedHost; return error; };
  const summary = stopReason => {
    const remaining=[...skipped];
    if(retry)for(const target of retry.targets)if(!recovered.has(target.menuKey)&&!remaining.some(item=>item.menuKey===target.menuKey))remaining.push({...target,stage:'RETRY',reason:'RETRY_PENDING'});
    return { pageCount: count, stopReason, incompleteCount: incomplete, unresolvedCount: pendingPrior.size, navigationFailureCount: failed,
      noChangeCount: noChange, uniqueScreenCount: uniqueScreens.size, skipped:remaining, collectionLanguage,
      reviews: reviews.slice(0, 50), ...(reviewUsage ? { reviewUsage } : {}), ...(reviewError ? { reviewError } : {}), ...(reviewKnowledge ? { reviewKnowledge } : {}),
      // Sent for review (or waiting for it) without an LLM answer: shown as "LLM 미검증". Not reviewed when time ran out.
      ...((reviewDone ? unreviewed : anomalies.length) ? { unreviewedCount: reviewDone ? unreviewed : anomalies.length } : {}),
      coverageStatus: failed || incomplete || noChange || pendingPrior.size || stopReason !== 'DONE' ? 'INCOMPLETE' : 'COMPLETE' };
  };
  const used = () => count + held.length;
  const flush = async () => {
    for (const page of held.splice(0)) {
      await onPage({ ...page, pageIndex: count });
      count++;
    }
  };
  const finish = async stopReason => { await flush(); return summary(stopReason); };
  try {
    await onProgress({stage:'CONNECTING',current:'브라우저 접속 준비',remaining:0});
    const context = await browser.newContext({ viewport: { width: options.viewportWidth, height: options.viewportHeight },
      ...(languageSetup.browserLocale?{locale:languageSetup.browserLocale}:{}),
      ignoreHTTPSErrors: options.ignoreHTTPSErrors === true, serviceWorkers: 'block', acceptDownloads: false,
      ...(job.loginMethod === 'SSO' ? sessionOptions(job.targetUrl, job.session) : {}),
      ...(job.loginMethod === 'BASIC_AUTH' ? { httpCredentials: { origin: new URL(job.targetUrl).origin, username: options.username, password: job.password } } : {}) });
    await context.route('**/*', async route => {
      try {
        const request = route.request(), url = new URL(request.url());
        const post = authenticating && loginRequest(request, authPosts, policy.origins, policy.related);
        if (!policy.origins.has(url.origin) && request.isNavigationRequest() && !request.frame().parentFrame() && !count && !blockedHost) blockedHost = url.host;
        // The product's own API host (api.example.com for app.example.com) serves data; pages stay on the allowed sites.
        const offSite = !policy.origins.has(url.origin) && (request.isNavigationRequest() || !policy.related(url.href)) && !policy.asset(request);
        const logoutCall = loggingOut && !offSite && logoutWord.test(url.pathname + ' ' + url.search) && !dangerous.test(url.pathname.replace(logoutWord, ''));
        const menuMove = menuPosts > 0 && request.method() === 'POST' && request.isNavigationRequest() && policy.page(url.href) && !dangerous.test(postText(request));
        if (menuMove) menuPosts--;
        if (!logoutCall && (offSite || dangerous.test(url.pathname) || (!['GET', 'HEAD', 'OPTIONS'].includes(request.method()) && !post && !menuMove))) return route.abort('blockedbyclient');
        return route.continue();
      } catch { return route.abort('blockedbyclient'); }
    });
    const page = await context.newPage();
    // Redirects are followed by the browser without reaching route(): watch main-frame navigations too.
    page.on('request', request => {
      try { if (!count && !blockedHost && request.isNavigationRequest() && request.frame() === page.mainFrame() && !policy.origins.has(new URL(request.url()).origin)) blockedHost = new URL(request.url()).host; } catch {}
    });
    let navigationFailureCode = null;
    page.on('requestfailed', request => {
      if(request.isNavigationRequest() && request.frame()===page.mainFrame()) {
        const code=request.failure()?.errorText?.match(/^net::(ERR_[A-Z_]+)$/)?.[1];
        if(code)navigationFailureCode=code;
      }
    });
    page.setDefaultTimeout(10000);
    page.on('dialog', dialog => {
      // Leaving a terminal/editor may ask whether to navigate away. Dismissing it
      // cancels all subsequent replay attempts; accept only this browser event.
      // The final logout click may ask "로그아웃 하시겠습니까?": accept only then.
      // While logging in, a "this account is already signed in elsewhere, continue?" confirm is accepted (engine.js duplicateLogin).
      void (dialog.type() === 'beforeunload' || (loggingOut && dialog.type() === 'confirm')
        || (authenticating && dialog.type() === 'confirm' && duplicateLoginMessage(dialog.message())) ? dialog.accept() : dialog.dismiss()).catch(() => {});
    });
    context.on('page', popup => { if (popup !== page) void popup.close().catch(() => {}); });
    if (authenticating) {
      await onProgress({stage:'LOGIN',current:'로그인 전 화면 수집·인증 확인',remaining:0});
      // The login request's answer tells a rejected account (4xx) from a slow or unconfirmed login.
      page.on('response', response => {
        try { if (authenticating && loginRequest(response.request(), authPosts, policy.origins, policy.related)) authStatus = response.status(); } catch { /* Ignore. */ }
      });
      const loginStarted = Date.now();
      await login(page, job, authPosts, async () => {
        const key=require('node:crypto').createHash('sha256').update('PRE_AUTH:'+normalizedUrl(page.url())).digest('hex');
        if(prior.has(key)||count>=options.maxPages)return;
        const frames=await observe(page,policy);
        const state=screenState({frames,readiness:'READY',waitedMs:0});
        const screenshot=await page.screenshot({type:'jpeg',quality:70,mask:frames.map(frame=>frame.frame.locator('input,textarea,[contenteditable="true"]')),timeout:10000});
        if(screenshot.length>2*1024*1024||bytes+screenshot.length>64*1024*1024)throw new Error('CAPTURE_TOO_LARGE');
        await onPage({...redact({title:frames[0]?.title||'로그인',bodyText:frames.map(frame=>frame.bodyText).join('\n\n').slice(0,32000),
          elements:frames.flatMap(frame=>frame.elements.map(item=>({...item,frameUrl:frame.url}))).slice(0,500),
          links:[],navigation:[],screenState:state,transition:{menuKey:key,menuPath:[],scope:'PRE_AUTH',outcome:'CONFIRMED',steps:[],finalUrl:normalizedUrl(page.url())}}),
          url:normalizedUrl(page.url()),pageIndex:count,screenshot:screenshot.toString('base64')});
        count++;bytes+=screenshot.length;uniqueScreens.add(state.screenKey);
      }).catch(async error => {
        if (!['LOGIN_FAILED', 'LOGIN_NOT_CONFIRMED'].includes(error.message)) throw error;
        let path = '', passwordShown = false;
        try { path = new URL(page.url()).pathname.slice(0, 200); passwordShown = await signedOut(page, options); } catch { /* Closed page. */ }
        const failure = new Error(authStatus >= 400 && authStatus < 500 ? 'LOGIN_REJECTED' : error.message);
        failure.login = { authStatus, outcome: authStatus >= 400 && authStatus < 500 ? 'REJECTED' : !authStatus ? 'NO_LOGIN_RESPONSE' : passwordShown ? 'STILL_LOGIN_PAGE' : 'NOT_CONFIRMED',
          path, elapsedMs: Date.now() - loginStarted };
        throw failure;
      });
      authenticating = false;
    }
    if (page.url() === 'about:blank') await page.goto(job.targetUrl, { waitUntil: 'domcontentloaded', timeout: seconds * 1000 })
      .catch(error => { throw job.loginMethod === 'SSO' && blockedHost ? sessionExpired() : error; });
    if (job.loginMethod === 'SSO') {
      // A stored session that no longer works sends the browser to a login page or another site.
      await page.waitForLoadState('networkidle', { timeout: 3000 }).catch(() => {});
      if (blockedHost || !policy.origins.has(new URL(page.url()).origin) || await signedOut(page, options)) throw sessionExpired();
    }
    await onProgress({stage:'LANGUAGE',current:'한국어 우선 설정 확인',remaining:0});
    await waitForScreen(page,policy,Math.min(deadline,Date.now()+seconds*1000));
    collectionLanguage=await preferKorean(page,languageSetup,{timeout:Math.max(1,Math.min(5000,deadline-Date.now()))});
    if(languageSetup.prior && ['ko','en'].includes(languageSetup.prior.detected) && collectionLanguage.detected!==languageSetup.prior.detected)
      throw new Error('CRAWL_LANGUAGE_RESTART_REQUIRED');
    // Replay starts with the same browser preferences as the authenticated entry.
    const entryStorage = await page.evaluate(() => ({ origin: location.origin, local: Object.entries(localStorage), session: Object.entries(sessionStorage) }));
    await context.addInitScript(state => {
      if (location.origin !== state.origin) return;
      localStorage.clear();for (const [key,value] of state.local) localStorage.setItem(key,value);
      sessionStorage.clear();for (const [key,value] of state.session) sessionStorage.setItem(key,value);
    }, entryStorage);
    const queue = [{ steps: [], via: null, depth: 0 }];
    const visited = new Set(), captured = new Set();
    let reviewImages = 0;
    // What the reviewer sees: menu path, where it started and ended, a text excerpt, visible menus and a masked screenshot.
    const snapshot = async (item, seen) => {
      const info = { menuPath: item.via?.path || [], recheck: item.recheck || '', sourceUrl: item.sourceUrl || '', sourceMenuPath: item.sourcePath || [],
        resultUrl: '', menuSelected: false, bodyExcerpt: '', visibleMenus: [], openers: [], sameNameLink: false,
        loadingMarks: [], stableSeconds: 0, image: '' };
      if (seen) { info.loadingMarks = seen.frames.flatMap(frame => frame.blockers || []).slice(0, 10); info.stableSeconds = Math.round((seen.stableMs || 0) / 1000); }
      try {
        info.resultUrl = normalizedUrl(page.url());
        info.bodyExcerpt = String(await page.evaluate(() => document.body?.innerText || '')).replace(/\s+\n/g, '\n').slice(0, 1500);
        const menu = await navigation(page, policy);
        info.visibleMenus = [...new Set(menu.map(node => node.path.at(-1)))].slice(0, 60);
        info.openers = [...new Set(menu.filter(node => node._action.openable && ['GROUP', 'BUTTON'].includes(node.kind)).map(node => node.path.at(-1)))].slice(0, 30);
        info.sameNameLink = Boolean(item.via && await menuLink(page, { label: item.via.path.at(-1) }, policy));
        info.menuSelected = menu.some(node => node.menuKey === item.via?.menuKey && node.selected);
        if (reviewImages < REVIEW_IMAGES) {
          const shot = await page.screenshot({ type: 'jpeg', quality: 35, mask: [page.locator('input,textarea,[contenteditable="true"]')], timeout: 8000 });
          if (shot.length <= 500000) { info.image = shot.toString('base64'); reviewImages++; }
        }
      } catch { /* Partial evidence is still reviewed. */ }
      return redact(info);
    };
    const settle = anomaly => {
      if (anomaly.counter === 'failed') { failed--; const index = skipped.indexOf(anomaly.entry); if (index >= 0) skipped.splice(index, 1); }
      else if (anomaly.counter === 'incomplete') incomplete--; else noChange--;
      pendingPrior.delete(anomaly.item.via?.menuKey || '');
    };
    const otherSource = item => {
      const key = navKey(item.via);
      return [...sources.values()].find(source => source.screenKey !== item.sourceScreenKey && source.actions.has(key));
    };
    const fromSource = (source, item) => ({ steps: [...source.steps, source.actions.get(navKey(item.via))], via: item.via, depth: item.depth,
      sourcePageIndex: source.pageIndex, sourceScreenKey: source.screenKey, sourceUrl: source.url, sourcePath: source.path });
    // A menu that did not change the screen is clicked again from another screen (or, with none, once more in place).
    const moveRechecks = () => {
      for (const item of recheckLater.splice(0)) {
        const source = otherSource(item);
        visited.delete(item.via.menuKey);
        queue.push(source ? { ...fromSource(source, item), recheck: 'OTHER_SCREEN' } : { ...item, recheck: 'SAME_SCREEN' });
      }
    };
    const noteFailure = async (item, entry) => {
      if (item.reviewRetry) {
        entry.review = { ...item.review, retryResult: 'STILL_FAILING' };
        reviews.push({ path: entry.path, kind: item.reviewKind, ...entry.review });
        return;
      }
      if (!item.via || !onReview || reviewDone || anomalies.length >= REVIEW_LIMIT
        || !['CLICK_TIMEOUT', 'NAVIGATION_NOT_AVAILABLE', 'SOURCE_LOAD_TIMEOUT', 'NAVIGATION_FAILED'].includes(entry.reason)) return;
      anomalies.push({ id: `a${anomalies.length + 1}`, item, counter: 'failed', entry,
        payload: { kind: 'NAVIGATION_FAILED', reason: entry.reason, stage: entry.stage, ...await snapshot(item) } });
    };
    // One review per run. The LLM answers per item; the crawler only executes the fixed instructions.
    const review = async () => {
      reviewDone = true;
      await onProgress(redact({ stage: 'LOADING', current: `스스로 판단하지 못한 ${anomalies.length}건을 LLM이 검토 중`, remaining: queue.length }));
      let answer = null;
      try { answer = await onReview({ product: new URL(job.targetUrl).origin, items: anomalies.map(anomaly => ({ id: anomaly.id, ...anomaly.payload })) }); }
      catch (error) { if (error.status === 409 || error.message === 'CRAWL_LEASE_LOST') throw error; reviewError = 'REVIEW_UNAVAILABLE'; }
      if (answer?.error) reviewError = String(answer.error).replace(/[^A-Z0-9_]/g, '').slice(0, 60) || 'REVIEW_UNAVAILABLE';
      if (answer?.usage) reviewUsage = answer.usage;
      if (answer?.knowledge === true) reviewKnowledge = true;
      const reviewModel = String(answer?.model || '').replace(/[^\w:./-]/g, '').slice(0, 80);
      if (reviewError) unreviewed = anomalies.length;
      const byId = new Map((Array.isArray(answer?.verdicts) ? answer.verdicts : []).map(verdict => [verdict.id, verdict]));
      for (const anomaly of anomalies) {
        const verdict = byId.get(anomaly.id);
        if (!verdict || !['EXPECTED', 'RETRY', 'NO_RESPONSE', 'UNKNOWN'].includes(verdict.verdict)) continue;
        let decided = verdict.verdict, reason = String(verdict.reason || '');
        const orders = instructionsOf(verdict);
        // "정상 동작" hides an item from the incomplete list, so it is accepted only when the crawler can check it:
        // the clicked menu links to the screen being shown. Otherwise a loading item is retried and the rest stay open.
        if (decided === 'EXPECTED' && !anomaly.provable) {
          if (anomaly.payload.kind === 'LOAD_TIMEOUT') {
            decided = 'RETRY'; orders.ignoreLoading = true; orders.waitSeconds = 0; orders.fromOtherScreen = false;
            reason = `LLM은 정상 화면으로 봤습니다. 화면이 더 바뀌지 않는지 수집기가 다시 확인했습니다. (LLM: ${reason})`;
          } else {
            decided = 'UNKNOWN';
            reason = `LLM은 정상 동작으로 봤지만 메뉴가 지금 화면을 가리킨다는 근거가 없어 판단 불가로 남깁니다. (LLM: ${reason})`;
          }
        }
        const note = { by: 'LLM', ...(reviewModel ? { model: reviewModel } : {}), verdict: decided, reason: reason.slice(0, 400) };
        if (decided === 'RETRY') {
          settle(anomaly);
          if (anomaly.page) held.splice(held.indexOf(anomaly.page), 1);
          const source = orders.fromOtherScreen ? otherSource(anomaly.item) : null;
          visited.delete(anomaly.item.via.menuKey);
          note.instructions = orders;
          const base = source ? fromSource(source, anomaly.item) : anomaly.item;
          // The orders travel with the steps, so screens found below this one replay the same way.
          const steps = base.steps.map((step, index) => ({ ...step, ...(orders.ignoreLoading ? { ignoreLoading: true } : {}),
            ...(index === base.steps.length - 1 ? { loose: true, openFirst: orders.openFirst, openLink: orders.openLink } : {}) }));
          queue.push({ ...base, steps, recheck: undefined, reviewRetry: true,
            reviewKind: anomaly.payload.kind, review: note, extraWait: orders.waitSeconds * 1000 });
          continue;
        }
        if (anomaly.page) anomaly.page.transition = { ...anomaly.page.transition, review: note };
        if (anomaly.entry) anomaly.entry.review = note;
        reviews.push({ path: anomaly.item.via?.path || [], kind: anomaly.payload.kind, ...note });
        if (decided !== 'UNKNOWN') settle(anomaly);
      }
    };
    for (;;) {
    while (queue.length && used() < options.maxPages && Date.now() < deadline) {
      if (signal?.aborted) throw new Error('CRAWL_LEASE_LOST');
      const item = queue.shift(), visitKey = item.via?.menuKey || 'entry';
      if (visited.has(visitKey)) continue;
      visited.add(visitKey);
      let result, stage = 'LOAD_SOURCE';
      const waiting = { ignoreLoading: item.steps.some(step => step.ignoreLoading) }, clicked = [];
      navigationFailureCode=null;
      try {
        await onProgress(redact({stage:'NAVIGATING',current:item.via?.path?.join(' → ') || '시작 화면',remaining:queue.length+1}));
        const initialEnd = Math.min(deadline, Date.now() + seconds * 1000);
        let response;
        for(let attempt=0;attempt<2;attempt++) {
          try {response=await page.goto(entryUrl,{waitUntil:'domcontentloaded',timeout:Math.max(1,initialEnd-Date.now())});break;}
          catch(error) {
            if(attempt || page.isClosed() || Date.now()>=initialEnd || !/ERR_ABORTED|interrupted by another navigation|context.*destroy/i.test(error.message))throw error;
            await page.waitForLoadState('domcontentloaded',{timeout:Math.max(1,Math.min(3000,initialEnd-Date.now()))}).catch(()=>{});
            await new Promise(resolve=>setTimeout(resolve,Math.min(250,Math.max(0,initialEnd-Date.now()))));
          }
        }
        if (response?.status() >= 400) throw new Error('TARGET_UNREACHABLE');
        await onProgress(redact({stage:'LOADING',current:item.via?.path?.join(' → ') || '시작 화면',remaining:queue.length+1}));
        result = await waitForScreen(page, policy, initialEnd, waiting);
        if(collectionLanguage.status==='KOREAN_CONFIRMED'&&(await page.evaluate(inspectLanguage)).detected==='en') {
          const restored=await preferKorean(page,languageSetup,{timeout:Math.max(1,Math.min(5000,deadline-Date.now()))});
          if(restored.detected!=='ko')throw new Error('CRAWL_LANGUAGE_CHANGED');
          result=await waitForScreen(page,policy,Math.min(deadline,Date.now()+seconds*1000),waiting);
        }
        for (const step of item.steps) {
          if (result.readiness !== 'READY') throw new Error('SOURCE_LOAD_TIMEOUT');
          stage = 'EXPAND_SOURCE';
          await expandNavigation(page, policy);
          const end = Math.min(deadline, Date.now() + seconds * 1000);
          stage = 'CLICK_MENU';
          await onProgress(redact({stage:'NAVIGATING',current:item.via?.path?.join(' → ') || '시작 화면',remaining:queue.length+1}));
          try {
            const opened = [], notOpened = [];
            for (const name of step.openFirst || []) {
              if (findMenu(await navigation(page, policy), step, true).length) break;
              menuPosts = 1;
              const action = await openMenu(page, name, policy, end);
              if (!action) { notOpened.push(name); continue; }
              opened.push(action.label); clicked.push(action);
              result = await waitForScreen(page, policy, end, waiting);
            }
            if (item.review && step === item.steps.at(-1)) Object.assign(item.review, { opened, notOpened });
            const link = step.openLink && step.main ? await menuLink(page, step, policy) : null;
            if (link) {
              await page.goto(link, { waitUntil: 'domcontentloaded', timeout: Math.max(1, end - Date.now()) });
              // A product that sends the address elsewhere (session check, main page) did not show this menu's screen.
              if (page.url().startsWith('http') && normalizedUrl(page.url()) !== normalizedUrl(link)) throw new Error('NAVIGATION_NOT_AVAILABLE');
              if (item.review && step === item.steps.at(-1)) item.review.linkOpened = true;
            } else { menuPosts = 1; await clickNavigation(page, step, policy, end); }
            clicked.push(step);
            stage = 'WAIT_SCREEN';
            await onProgress(redact({stage:'LOADING',current:item.via?.path?.join(' → ') || '시작 화면',remaining:queue.length+1}));
            result = await waitForScreen(page, policy, end, waiting);
          } finally { menuPosts = 0; }
        }
        if (item.extraWait) {
          // The LLM asked for a longer wait: the screen may finish loading late.
          stage = 'WAIT_SCREEN';
          await page.waitForTimeout(Math.max(0, Math.min(item.extraWait, deadline - Date.now() - 1000)));
          result = await waitForScreen(page, policy, Math.min(deadline, Date.now() + seconds * 1000), waiting);
        }
        if (item.review && result.loadingIgnored) item.review.loadingIgnored = true;
      } catch (error) {
        if (signal?.aborted) throw new Error('CRAWL_LEASE_LOST');
        if (!count && !item.via) throw error;
        failed++;
        pendingPrior.add(item.via?.menuKey || '');
        const entry = { menuKey: item.via?.menuKey || '', path: item.via?.path || [], stage,
          reason: error.message === 'CRAWL_LANGUAGE_CHANGED' ? 'CRAWL_LANGUAGE_CHANGED' : error.message === 'SOURCE_LOAD_TIMEOUT' ? 'SOURCE_LOAD_TIMEOUT' : error.message === 'NAVIGATION_NOT_AVAILABLE' ? 'NAVIGATION_NOT_AVAILABLE' : error.message.match(/net::(ERR_[A-Z_]+)/)?.[1] || (page.isClosed()?'BROWSER_PAGE_CLOSED':error.name === 'TimeoutError' ? 'CLICK_TIMEOUT' : 'NAVIGATION_FAILED') };
        if (skipped.length < 500) skipped.push(entry);
        await noteFailure(item, entry);
        continue;
      }
      // Chromium may replace a failed navigation with chrome-error://chromewebdata/.
      // This is a failed menu, not an invalid crawl configuration or a fatal runner error.
      const rawUrl=page.url();
      if(!policy.page(rawUrl)) {
        failed++;pendingPrior.add(item.via?.menuKey || '');
        const reason=rawUrl.startsWith('chrome-error:') ? navigationFailureCode || 'BROWSER_ERROR_PAGE' : 'CONNECTION_SCOPE_BLOCKED';
        {const entry={menuKey:item.via?.menuKey || '',path:item.via?.path || [],stage:'WAIT_SCREEN',reason};if(skipped.length<500)skipped.push(entry);await noteFailure(item,entry);}
        continue;
      }
      const current = normalizedUrl(rawUrl);
      if (!item.final && ['FORM_AUTO', 'SSO'].includes(job.loginMethod) && await signedOut(page, options))
        throw job.loginMethod === 'SSO' ? sessionExpired() : new Error('LOGIN_SESSION_LOST');
      let capturedLanguage;
      try {
        capturedLanguage=await page.evaluate(inspectLanguage);
        if(page.url()!==rawUrl)throw new Error('SCREEN_CONTEXT_CHANGED');
      } catch(error) {
        if(signal?.aborted)throw new Error('CRAWL_LEASE_LOST');
        const transient=/context.*destroy|cannot find context|frame.*detach|while navigating|SCREEN_CONTEXT_CHANGED/i.test(error.message||'');
        if(!transient||page.isClosed())throw error;
        // Replay the observed menu once, rather than reading a different screen as this menu.
        if(!item.languageRetry){
          visited.delete(visitKey);queue.unshift({...item,languageRetry:1});
          await onProgress(redact({stage:'LOADING',current:`${item.via?.path?.join(' → ')||'시작 화면'} · 화면 전환 감지, 다시 확인 중`,remaining:queue.length}));
          continue;
        }
        failed++;pendingPrior.add(item.via?.menuKey||'');
        {const entry={menuKey:item.via?.menuKey||'',path:item.via?.path||[],stage:'LANGUAGE',reason:'SCREEN_CONTEXT_CHANGED'};if(skipped.length<500)skipped.push(entry);await noteFailure(item,entry);}
        continue;
      }
      if(collectionLanguage.status==='KOREAN_CONFIRMED'&&capturedLanguage.detected==='en') {
        failed++;pendingPrior.add(item.via?.menuKey || '');
        {const entry={menuKey:item.via?.menuKey || '',path:item.via?.path || [],stage:'LANGUAGE',reason:'CRAWL_LANGUAGE_CHANGED'};if(skipped.length<500)skipped.push(entry);await noteFailure(item,entry);}
        continue;
      }
      await expandNavigation(page, policy);
      // Observe again so expanded navigation and captured evidence describe the same state.
      result.frames = await observe(page, policy);
      const state = screenState(result), captureKey = visitKey + ':' + state.screenKey;
      if (captured.has(captureKey) && !item.recheck && !item.reviewRetry) continue;
      const menu = await navigation(page, policy);
      const confirmed = !item.via || state.screenKey !== item.sourceScreenKey || menu.some(node => node.menuKey === item.via.menuKey && node.selected);
      const outcome = state.readiness !== 'READY' ? 'LOAD_TIMEOUT' : confirmed ? 'CONFIRMED' : 'NO_STATE_CHANGE';
      if (outcome === 'NO_STATE_CHANGE' && !item.recheck && !item.reviewRetry && !item.final) {
        // A click that only opened a closed menu group: the screen stays the same but new menus appear.
        // Those menus are explored with this click replayed first, instead of treating the group as a dead menu.
        const before = sources.get(item.sourceScreenKey)?.actions;
        const revealed = before && item.depth < options.maxDepth ? menu.filter(node => node.kind !== 'GROUP' && node.canExplore !== false
          && !before.has(navKey(node)) && !visited.has(node.menuKey) && (!retry || retry.visits(node))) : [];
        if (revealed.length) {
          for (const node of revealed) {
            const next = { steps: [...item.steps, node._action], via: node, depth: item.depth + 1, sourcePageIndex: item.sourcePageIndex,
              sourceScreenKey: item.sourceScreenKey, sourceUrl: item.sourceUrl, sourcePath: item.sourcePath };
            if (node.logout) { logoutItem ||= { ...next, final: true }; continue; }
            if (queue.length < 5000) queue.push(next);
          }
          continue;
        }
        recheckLater.push(item); continue;
      }
      const previous=prior.get(item.via?.menuKey || '');
      const shouldCapture=!retry||retry.captures(item.via);
      const retained=!shouldCapture||(!retry&&previous?.screenState?.readiness==='READY'&&previous?.transition?.outcome==='CONFIRMED'&&previous?.screenState?.screenKey===state.screenKey);
      if(shouldCapture){
        if(state.readiness==='READY'&&confirmed)pendingPrior.delete(item.via?.menuKey || '');
        else pendingPrior.add(item.via?.menuKey || '');
      }
      const frames = result.frames;
      const main = frames.find(frame => frame.frame === page.mainFrame());
      const evidence = { title: main?.title || '', bodyText: frames.map(frame => `[${frame.url}]\n${frame.bodyText}`).join('\n\n').slice(0, 32000),
        elements: frames.flatMap(frame => frame.elements.map(item => ({ ...item, frameUrl: frame.url }))).slice(0, 500),
        links: frames.flatMap(frame => frame.links).flatMap(link => {
          try { return policy.page(link.href) && !dangerous.test(link.text) ? [{ ...link, href: normalizedUrl(link.href) }] : []; } catch { return []; }
        }).slice(0, 500), navigation: menu.map(({ _action, ...node }) => node),
        screenState: state, transition: { menuKey: item.via?.menuKey || '', menuPath: item.via?.path || [],
          sourcePageIndex: item.sourcePageIndex ?? -1, sourceScreenKey: item.sourceScreenKey || '', finalUrl: current, outcome,
          collectionLanguage:{...collectionLanguage,detected:capturedLanguage.detected,status:capturedLanguage.detected==='unknown'?'UNCONFIRMED':collectionLanguage.status},
          steps: clicked.map(step => ({ menuKey: step.menuKey, label: step.label, frameUrl: step.frameUrl })) } };
      const settledNow = state.readiness === 'READY' && confirmed;
      if (item.review) evidence.transition.review = { ...item.review, retryResult: settledNow ? 'RESOLVED' : 'STILL_FAILING' };
      const anomalyKind = !item.reviewRetry && !item.final && item.via && onReview && !reviewDone && anomalies.length < REVIEW_LIMIT
        ? (outcome === 'LOAD_TIMEOUT' ? 'LOAD_TIMEOUT' : outcome === 'NO_STATE_CHANGE' ? 'NO_STATE_CHANGE' : null) : null;
      let sourcePageIndex = previous?.pageIndex;
      if(!retained){
      await onProgress(redact({stage:'CAPTURING',current:item.via?.path?.join(' → ') || '시작 화면',remaining:queue.length}));
      const masks = frames.flatMap(frame => [frame.frame.locator('input,textarea,[contenteditable="true"]'), ...(job.password ? [frame.frame.getByText(job.password, { exact: false })] : [])]);
      let screenshot;
      try {
        screenshot = await page.screenshot({ type: 'jpeg', quality: 70, mask: masks, timeout: 10000 });
      } catch(error) {
        const changed=/context.*destroy|frame.*detach|while navigating/i.test(error.message);
        if(!changed && error.name!=='TimeoutError')throw error;
        failed++;pendingPrior.add(item.via?.menuKey || '');
        {const entry={menuKey:item.via?.menuKey || '',path:item.via?.path || [],stage:'CAPTURING',reason:changed?'CAPTURE_CONTEXT_CHANGED':'CAPTURE_TIMEOUT'};if(skipped.length<500)skipped.push(entry);await noteFailure(item,entry);}
        continue;
      }
      if (screenshot.length > 2 * 1024 * 1024) throw new Error('CAPTURE_TOO_LARGE');
      if (bytes + screenshot.length > 64 * 1024 * 1024) return await finish('STORAGE_LIMIT');
      const pagePayload = { ...redact(evidence), url: current, screenshot: screenshot.toString('base64') };
      if (anomalyKind) {
        // Held until the review so the verdict is stored with the page.
        held.push(pagePayload);
        // Proof for "정상 동작": the clicked menu itself links to the screen being shown.
        const provable = anomalyKind === 'NO_STATE_CHANGE' && menu.some(node => node.menuKey === item.via.menuKey && node.url && node.url === current);
        anomalies.push({ id: `a${anomalies.length + 1}`, item, provable, counter: anomalyKind === 'LOAD_TIMEOUT' ? 'incomplete' : 'noChange', page: pagePayload,
          payload: { kind: anomalyKind, reason: outcome, stage: 'WAIT_SCREEN', ...await snapshot(item, result) } });
      } else {
        await onPage({ ...pagePayload, pageIndex: count });
        sourcePageIndex = count++;
      }
      bytes += screenshot.length;
      }
      captured.add(captureKey);
      if(shouldCapture&&state.readiness==='READY'&&confirmed)recovered.add(item.via?.menuKey||'');
      if (item.reviewRetry) reviews.push({ path: item.via?.path || [], kind: item.reviewKind, ...item.review, retryResult: settledNow ? 'RESOLVED' : 'STILL_FAILING' });
      if (item.recheck && settledNow) reviews.push({ path: item.via?.path || [], kind: 'NO_STATE_CHANGE', by: 'RECHECK', verdict: 'EXPECTED', retryResult: 'RESOLVED',
        reason: item.recheck === 'OTHER_SCREEN' ? `다른 화면(${(item.sourcePath || []).join(' → ') || '시작 화면'})에서 누르니 이 화면으로 이동했습니다. 처음에는 이미 이 화면에 있어서 바뀌지 않았습니다.` : '같은 자리에서 다시 누르니 화면이 바뀌었습니다.' });
      // The logout click ends the run: the session is gone.
      if (item.final) { queue.length = 0; continue; }
      if (state.readiness !== 'READY') { incomplete++; continue; }
      if (!confirmed) { noChange++; continue; }
      if(shouldCapture)uniqueScreens.add(state.screenKey);
      if (sources.size < 300 && !sources.has(state.screenKey)) sources.set(state.screenKey, { steps: item.steps, screenKey: state.screenKey, pageIndex: sourcePageIndex,
        url: current, path: item.via?.path || [], actions: new Map(menu.filter(node => node.kind !== 'GROUP' && node.canExplore !== false).map(node => [navKey(node), node._action])) });
      const candidates = menu.filter(node => node.kind !== 'GROUP' && node.canExplore !== false && !visited.has(node.menuKey)&&(!retry||retry.visits(node)));
      if (item.depth < options.maxDepth) {
        for (const node of candidates) {
          const next = { steps: [...item.steps, node._action], via: node, depth: item.depth + 1, sourcePageIndex, sourceScreenKey: state.screenKey,
            sourceUrl: current, sourcePath: item.via?.path || [] };
          if (node.logout) { logoutItem ||= { ...next, final: true }; continue; }
          if (queue.length < 5000) queue.push(next);
        }
      } else if (candidates.length) depthLimited = true;
    }
    if (signal?.aborted) throw new Error('CRAWL_LEASE_LOST');
    if (Date.now() >= deadline || used() >= options.maxPages) break;
    if (recheckLater.length) { moveRechecks(); continue; }
    if (!reviewDone && anomalies.length && onReview && deadline - Date.now() > 60000) { await review(); await flush(); if (queue.length) continue; }
    if (logoutItem && !loggingOut && !retry) { loggingOut = true; queue.push(logoutItem); continue; }
    break;
    }
    await flush();
    if(retry&&!queue.length&&!depthLimited&&Date.now()<deadline&&count<options.maxPages)for(const target of retry.targets)if(!recovered.has(target.menuKey)&&!skipped.some(item=>item.menuKey===target.menuKey)){
      failed++;pendingPrior.add(target.menuKey);skipped.push({...target,stage:'RETRY',reason:'NAVIGATION_NOT_AVAILABLE'});
    }
    return await finish(Date.now() >= deadline ? 'TIME_LIMIT' : count >= options.maxPages ? 'PAGE_LIMIT' : depthLimited ? 'DEPTH_LIMIT' : 'DONE');
  } catch (error) {
    if (signal?.aborted) throw new Error('CRAWL_LEASE_LOST');
    if (Date.now() >= deadline && used()) return await finish('TIME_LIMIT');
    if (error.blockedHost) throw error;
    if (/CERT_|certificate/i.test(error.message)) throw new Error('CERTIFICATE_ERROR');
    if (blockedHost && !count) {
      // The product sent the browser to another site (external SSO, hosting login): name it.
      const scoped = new Error(/net::|ECONN|ENOTFOUND|Timeout/i.test(error.message) ? 'CONNECTION_SCOPE_BLOCKED' : error.message);
      scoped.blockedHost = blockedHost; throw scoped;
    }
    if (/net::|ECONN|ENOTFOUND|Timeout/i.test(error.message)) throw new Error('TARGET_UNREACHABLE');
    throw error;
  } finally { clearTimeout(timer); signal?.removeEventListener('abort', stop); await browser.close().catch(() => {}); }
}

module.exports = { crawl };
