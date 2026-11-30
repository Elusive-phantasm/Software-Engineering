/**
 * 真实浏览器端冒烟测试（使用系统安装的 Edge，不下载 Chromium）。
 * 用法：
 *   node tools/e2e.mjs
 * 环境变量：
 *   EDGE_PATH   浏览器可执行文件路径（默认取系统 Edge）
 *   WEB_BASE    前端地址（默认 http://localhost:5173）
 */
import puppeteer from 'puppeteer-core';
import fs from 'node:fs';
import { demoAccounts } from './demo-accounts.mjs';

const EDGE_CANDIDATES = [
  process.env.EDGE_PATH,
  'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe',
  'C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe',
  'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe'
].filter(Boolean);

const BASE = process.env.WEB_BASE || 'http://localhost:5173';

const PNG = 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==';

let pass = 0;
const failures = [];

function check(name, cond, detail = '') {
  if (cond) {
    pass++;
    console.log(`  ✓ ${name}`);
  } else {
    failures.push(name + ' ' + detail);
    console.log(`  ✗ ${name} ${detail}`);
  }
}

function findBrowser() {
  for (const p of EDGE_CANDIDATES) {
    if (fs.existsSync(p)) return p;
  }
  throw new Error('未找到 Edge / Chrome，可用 EDGE_PATH 指定');
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function clickByText(page, selector, text) {
  const ok = await page.evaluate((sel, txt) => {
    const nodes = [...document.querySelectorAll(sel)];
    const target = nodes.find((n) => n.textContent.trim().includes(txt));
    if (target) {
      target.click();
      return true;
    }
    return false;
  }, selector, text);
  if (!ok) throw new Error(`找不到文本为「${text}」的 ${selector}`);
  await sleep(600);
}

async function login(page, email, password) {
  // 先看当前会话：同一浏览器换账号时直接换令牌。
  // 走表单会先被路由守卫从 #/login 弹回首页（已登录用户会被重定向），
  // 填进去的文字落在首页搜索框上，登录请求根本不会发。
  const current = await page.evaluate(() => localStorage.getItem('campus_token')).catch(() => null);
  if (current) {
    const token = await apiLogin(email, password);
    await page.evaluate((tk) => localStorage.setItem('campus_token', tk), token);
    await page.reload({ waitUntil: 'networkidle2' });
    await sleep(1200);
    return;
  }
  await page.goto(`${BASE}/#/login`, { waitUntil: 'networkidle2' });
  await page.waitForSelector('input', { timeout: 10000 });
  // 登录页在 fetchMe 落地时可能重渲染一次：用 fill 直接写值，避免持有已脱离的节点句柄
  // （此前用 elementHandle.type 曾在重渲染后抛 Node is detached from document）
  // 用原生 setter + input 事件写入，Vue 的 v-model 才会收到；
  // 同时避开 elementHandle.type 在重渲染后抛 Node is detached from document
  await page.evaluate((em, pw) => {
    const boxes = [...document.querySelectorAll('input')];
    const set = (el, v) => {
      const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set;
      setter.call(el, v);
      el.dispatchEvent(new Event('input', { bubbles: true }));
    };
    set(boxes[0], em);
    set(boxes[1], pw);
  }, email, password);
  await clickByText(page, 'button', '登录');
  for (let i = 0; i < 30; i++) {
    const token = await page.evaluate(() => localStorage.getItem('campus_token')).catch(() => null);
    if (token) {
      await sleep(1200);
      return;
    }
    await sleep(300);
  }
  const shown = await page.$eval('body', (el) => el.innerText).catch(() => '');
  throw new Error(`登录失败（${email}）：${shown.slice(0, 200).replace(/\s+/g, ' ')}`);
}

/** 直接调接口准备一笔「已成交、未评价」的订单：UI 走查需要它，但下单本身由冒烟覆盖 */
async function apiLogin(email, password) {
  const res = await fetch(`${BASE}/api/auth/login`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ email, password })
  });
  return (await res.json()).data.token;
}

async function apiCall(method, path, body, token) {
  const res = await fetch(`${BASE}${path}`, {
    method,
    headers: { 'Content-Type': 'application/json', ...(token ? { Authorization: `Bearer ${token}` } : {}) },
    body: body === undefined ? undefined : JSON.stringify(body)
  });
  const json = await res.json();
  if (json.code !== 0) throw new Error(`${method} ${path} -> ${res.status} ${JSON.stringify(json)}`);
  return json.data;
}

/** 在指定商品那张成交卡片里点按钮：卖家/买家都可能有别的成交单，全页匹配会点错人 */
async function clickInCard(page, title, text) {
  const ok = await page.evaluate((t, txt) => {
    const card = [...document.querySelectorAll('.order')].find((n) => n.innerText.includes(t));
    if (!card) return false;
    const btn = [...card.querySelectorAll('.ops button')].find((b) => b.innerText.trim().includes(txt));
    if (!btn) return false;
    btn.click();
    return true;
  }, title, text);
  if (!ok) throw new Error(`成交卡片「${title}」里找不到按钮「${text}」`);
  await sleep(700);
}

async function cardTextOf(page, title) {
  return page.evaluate((t) => {
    const card = [...document.querySelectorAll('.order')].find((n) => n.innerText.includes(t));
    return card ? card.innerText : '';
  }, title);
}

/** 接口侧备一笔「已审核、已成交、买家已申请撤销」的成交，供 UI 走查。ctx 由 main 传入，避免模块级引用 */
async function prepareCancelCase(ctx, title, price) {
  const p = await apiCall('POST', '/api/products', {
    title, description: '浏览器走查用商品，描述完整。', price, condition: '九成新',
    categoryId: ctx.categoryId, images: [PNG]
  }, ctx.linToken);
  await apiCall('POST', `/api/admin/products/${p.id}/approve`, {}, ctx.adminToken);
  const o = await apiCall('POST', '/api/orders', { productId: p.id }, ctx.zhaoToken);
  await apiCall('POST', `/api/orders/${o.id}/cancel`, { reason: '约不上时间' }, ctx.zhaoToken);
  return { productId: p.id, orderId: o.id };
}

async function main() {
  const browser = await puppeteer.launch({
    executablePath: findBrowser(),
    headless: 'new',
    args: ['--no-sandbox', '--disable-dev-shm-usage', '--window-size=1440,900']
  });
  const page = await browser.newPage();
  await page.setViewport({ width: 1440, height: 900 });

  const errors = [];
  page.on('response', (res) => {
    const url = res.url();
    if (res.status() >= 400 && !/favicon/.test(url)) {
      errors.push(`HTTP ${res.status()} ${url.replace(BASE, '')}`);
    }
  });
  page.on('pageerror', (err) => errors.push('PAGEERROR ' + err.message));

  console.log(`\n== 浏览器冒烟 ${BASE} ==`);
  console.log(`浏览器：${findBrowser()}`);

  // 先重置演示数据：冒烟测试会封禁账号、产生订单，不重置会让本轮看到脏状态
  // 开发工具已改为「默认关闭 + 管理员身份」，因此先登录管理员再重置
  const accounts = demoAccounts();
  const adminLogin = await fetch(`${BASE}/api/auth/admin/login`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ adminNo: accounts.adminNo, password: accounts.adminPassword })
  });
  const adminBody = await adminLogin.json().catch(() => ({}));
  const adminToken = adminBody?.data?.token;
  const reset = await fetch(`${BASE}/api/dev/reset`, {
    method: 'POST',
    headers: adminToken ? { Authorization: `Bearer ${adminToken}` } : {}
  });
  check('重置演示数据', reset.ok, `HTTP ${reset.status}`);

  console.log('\n-- 首页 --');
  await page.goto(BASE, { waitUntil: 'networkidle2' });
  await page.waitForSelector('.product-card', { timeout: 15000 }).catch(() => {});
  const cards = await page.$$eval('.product-card', (els) => els.length).catch(() => 0);
  check('首页渲染商品卡片', cards >= 1, `实际 ${cards}`);
  const heroText = await page.$eval('.hero h1', (el) => el.textContent).catch(() => '');
  check('首页标题正确', heroText.includes('把闲置交给'), heroText);

  console.log('\n-- 搜索与分类 --');
  const inputs = await page.$$('.search-row input');
  if (inputs.length) {
    await inputs[0].type('教材');
    await clickByText(page, 'button', '搜索');
    await sleep(1200);
    const searched = await page.$$eval('.product-card', (els) => els.length).catch(() => 0);
    // UC-07：seed 里《高等数学》的描述含「教材」且在售 → 命中必须 >= 1；
    // 且必须真的收窄（少于首页卡片数），否则搜索忽略 keyword、全量返回也会「通过」
    check('搜索结果页可用', searched >= 1 && searched < cards, `结果 ${searched} / 首页 ${cards}`);
  }
  await page.goto(BASE, { waitUntil: 'networkidle2' });
  await page.waitForSelector('.pills .pill', { timeout: 10000 }).catch(() => {});
  const catChips = await page.$$eval('.pills .pill', (els) => els.length).catch(() => 0);
  check('分类胶囊渲染', catChips >= 8, `实际 ${catChips}`);

  console.log('\n-- 商品详情 --');
  await page.click('.product-card');
  await page.waitForSelector('.detail', { timeout: 10000 }).catch(() => {});
  const title = await page.$eval('.info h2', (el) => el.textContent).catch(() => '');
  check('详情页渲染标题', !!title, title);
  const priceText = await page.$eval('.price', (el) => el.textContent).catch(() => '');
  check('详情页渲染价格', priceText.startsWith('¥'), priceText);

  console.log('\n-- 登录 --');
  await login(page, 'zhao@campus.edu', accounts.studentPassword);
  const userText = await page.$eval('.user', (el) => el.textContent).catch(() => '');
  check('登录后显示昵称', userText.includes('赵同学'), userText.trim());

  console.log('\n-- 收藏 --');
  await page.goto(BASE, { waitUntil: 'networkidle2' });
  await page.waitForSelector('.product-card', { timeout: 10000 }).catch(() => {});
  await page.click('.product-card');
  await page.waitForSelector('.actions', { timeout: 10000 }).catch(() => {});
  await clickByText(page, '.actions button', '收藏');
  await sleep(1200);
  const favText = await page.$eval('.actions', (el) => el.textContent).catch(() => '');
  check('收藏后按钮变为已收藏', favText.includes('已收藏'), favText.slice(0, 40));

  console.log('\n-- 我的订单 / 收藏 / 信用分 --');
  await page.goto(`${BASE}/#/me/orders`, { waitUntil: 'networkidle2' });
  await sleep(1200);
  const orderHeader = await page.$eval('.section-title', (el) => el.textContent).catch(() => '');
  check('我的订单页渲染', orderHeader.includes('我的订单'), orderHeader);
  const orderOps = await page.$eval('body', (el) => el.innerText).catch(() => '');
  check('订单页提供「举报该用户」入口', orderOps.includes('举报该用户'));

  await page.goto(`${BASE}/#/me/favorites`, { waitUntil: 'networkidle2' });
  await sleep(1200);
  const favCount = await page.$$eval('.fav', (els) => els.length).catch(() => 0);
  // 上一步刚收藏成功，收藏页必须至少回读 1 条
  check('我的收藏页有数据', favCount >= 1, `收藏 ${favCount}`);

  await page.goto(`${BASE}/#/me/credit`, { waitUntil: 'networkidle2' });
  await sleep(1200);
  const score = await page.$eval('.score', (el) => el.textContent).catch(() => '');
  check('信用分页渲染分数', Number(score) > 0, score);

  await page.goto(`${BASE}/#/notifications`, { waitUntil: 'networkidle2' });
  await sleep(1200);
  const noteRows = await page.$$eval('.row', (els) => els.length).catch(() => 0);
  // 演示数据只给林同学建了通知，赵同学此处应为 0 条：改为与接口对账，
  // 避免「空列表也算通过」：接口有条数则渲染须同数，接口为 0 则必须出现空态文案
  const noteEmpty = await page.evaluate(() => {
    const el = document.querySelector('.el-empty__description');
    return !!el && (el.innerText || '').includes('还没有消息');
  });
  const noteApi = await page.evaluate(async () => {
    const tk = localStorage.getItem('campus_token');
    const r = await fetch('/api/notifications?page=1&size=50', { headers: { Authorization: `Bearer ${tk}` } });
    const j = await r.json().catch(() => null);
    return j && j.data && Array.isArray(j.data.items) ? j.data.items.length : -1;
  }).catch(() => -1);
  check('通知页渲染与接口一致（有条数则列表同数；为 0 则显示空态）',
    noteApi >= 0 && (noteApi > 0 ? noteRows === Math.min(noteApi, 50) : (noteRows === 0 && noteEmpty)),
    `接口 ${noteApi} / 渲染 ${noteRows} / 空态 ${noteEmpty}`);

  console.log('\n-- 撤销流转：申请 → 卖家页面出现「同意撤销 / 拒绝」 --');
  // 数据用接口准备，浏览器只负责证明「看得见、点得到、结果落库正确」
  const adminToken2 = (await fetch(`${BASE}/api/auth/admin/login`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ adminNo: accounts.adminNo, password: accounts.adminPassword })
  }).then((r) => r.json())).data.token;
  const zhaoToken = await apiLogin('zhao@campus.edu', accounts.studentPassword);
  const linToken = await apiLogin('lin@campus.edu', accounts.studentPassword);
  const cats2 = await apiCall('GET', '/api/categories', undefined, linToken);
  const cancelProduct = await apiCall('POST', '/api/products', {
    title: 'E2E撤销流转商品', description: '浏览器走查用商品，描述完整。', price: '33.00',
    condition: '九成新', categoryId: cats2[2].id, images: [PNG]
  }, linToken);
  await apiCall('POST', `/api/admin/products/${cancelProduct.id}/approve`, {}, adminToken2);
  const e2eOrder = await apiCall('POST', '/api/orders', { productId: cancelProduct.id }, zhaoToken);
  await apiCall('POST', `/api/orders/${e2eOrder.id}/cancel`, { reason: '约不上时间' }, zhaoToken);

  const ctx = { linToken, zhaoToken, adminToken: adminToken2, categoryId: cats2[2].id };
  await login(page, 'lin@campus.edu', accounts.studentPassword);
  await page.goto(`${BASE}/#/me/orders`, { waitUntil: 'networkidle2' });
  await sleep(1500);
  const sellerText = await page.$eval('body', (el) => el.innerText).catch(() => '');
  // 卖家还有别的有效成交单，所以按本文判定不够准；只取本笔成交那张卡片
  const cardText = await page.evaluate(() => {
    const card = [...document.querySelectorAll('.order')].find((n) => n.innerText.includes('E2E撤销流转商品'));
    return card ? card.innerText : '';
  });
  check('卖家看到「对方申请撤销」与原因', sellerText.includes('对方申请撤销') && sellerText.includes('约不上时间'));
  check('卖家看到「同意撤销」按钮', cardText.includes('同意撤销'));
  check('卖家本笔不再有「申请撤销成交」', !cardText.includes('申请撤销成交'));
  check('卖家看到「拒绝」入口', cardText.includes('拒绝'));
  check('卖家看到「申请管理员审批」入口', cardText.includes('申请管理员审批'));

  await clickByText(page, '.order .ops button', '同意撤销');
  await sleep(700);
  const dialogText = await page.$eval('.el-dialog', (el) => el.innerText).catch(() => '');
  // 同意走独立对话框：不该再出现「提交撤销申请」这种申请语气
  check('同意弹窗展示对方原因与后果', dialogText.includes('对方申请撤销这笔成交') && dialogText.includes('约不上时间'));
  check('同意弹窗不是「提交申请」对话框', !dialogText.includes('提交撤销申请'));
  await clickByText(page, '.el-dialog button', '同意撤销');
  await sleep(1800);
  const afterApprove = await page.$eval('body', (el) => el.innerText).catch(() => '');
  check('同意后列表显示「已撤销」', afterApprove.includes('已撤销'));
  const orderAfter = await apiCall('GET', `/api/orders/${e2eOrder.id}`, undefined, linToken);
  // D-07：撤销即终结——落库终态为「已撤销」，且 cancel_judgement / judgement_at 两列均为空。
  check('落库终态为「已撤销」且无任何判责（cancelJudgement/judgementAt 均为空）',
    orderAfter.status === '已撤销' && orderAfter.cancelJudgement == null && orderAfter.judgementAt == null,
    `${orderAfter.status}/${orderAfter.cancelJudgement}/${orderAfter.judgementAt}`);
  check('同意后 cancelRequestStatus=APPROVED', orderAfter.cancelRequestStatus === 'APPROVED',
    String(orderAfter.cancelRequestStatus));
  check('审批人已留痕', orderAfter.cancelApproverId === orderAfter.sellerId);
  // 新增正向锚点：同意确已落库（cancelApprovedAt 非空）+ 判责两列为空
  check('同意已真正落库（cancelApprovedAt 非空）且判责两列为空',
    !!orderAfter.cancelApprovedAt && orderAfter.cancelJudgement == null && orderAfter.judgementAt == null,
    `${orderAfter.cancelApprovedAt}/${orderAfter.cancelJudgement}/${orderAfter.judgementAt}`);
  const productAfter = await apiCall('GET', `/api/products/${cancelProduct.id}`, undefined, linToken);
  check('商品回到「在售」', productAfter.status === '在售');
  await apiCall('POST', `/api/products/${cancelProduct.id}/take-down`, {}, linToken);

  console.log('\n-- 撤销流转：拒绝 → 成交仍有效 --');
  const rej = await prepareCancelCase(ctx, 'E2E拒绝撤销商品', '21.00');
  await login(page, 'lin@campus.edu', accounts.studentPassword);
  await page.goto(`${BASE}/#/me/orders`, { waitUntil: 'networkidle2' });
  await sleep(1500);
  const rejCard = await cardTextOf(page, 'E2E拒绝撤销商品');
  check('拒绝用例：卖家卡片有待审批提示与「拒绝」', rejCard.includes('对方申请撤销') && rejCard.includes('拒绝'));
  await clickInCard(page, 'E2E拒绝撤销商品', '拒绝');
  const rejDialog = await page.$eval('.el-dialog', (el) => el.innerText).catch(() => '');
  check('拒绝弹窗说明「成交仍有效、不扣分」', rejDialog.includes('成交仍为「有效」') && rejDialog.includes('不会因此扣分'));
  await page.type('.el-dialog textarea', '本周可以见面交付，不同意撤销');
  await clickByText(page, '.el-dialog button', '确认拒绝');
  await sleep(1800);
  const rejAfter = await apiCall('GET', `/api/orders/${rej.orderId}`, undefined, linToken);
  check('拒绝后成交仍「有效」、申请已清空、无判责',
    rejAfter.status === '有效' && rejAfter.cancelRequesterId == null
      && rejAfter.cancelRequestRole === 'NONE' && rejAfter.cancelJudgement == null,
    `${rejAfter.status}/${rejAfter.cancelRequestRole}/${rejAfter.cancelJudgement}`);
  const rejCardAfter = await cardTextOf(page, 'E2E拒绝撤销商品');
  check('拒绝后卡片恢复「申请撤销成交」入口',
    rejCardAfter.includes('申请撤销成交') && !rejCardAfter.includes('对方申请撤销'));

  console.log('\n-- 撤销流转：申请人撤回 → 成交仍有效 --');
  const wd = await prepareCancelCase(ctx, 'E2E撤回申请商品', '22.00');
  await login(page, 'zhao@campus.edu', accounts.studentPassword);
  await page.goto(`${BASE}/#/me/orders`, { waitUntil: 'networkidle2' });
  await sleep(1500);
  const wdCard = await cardTextOf(page, 'E2E撤回申请商品');
  check('撤回用例：申请人卡片显示「我已申请撤销」与「撤回申请」',
    wdCard.includes('我已申请撤销') && wdCard.includes('撤回申请'));
  await clickInCard(page, 'E2E撤回申请商品', '撤回申请');
  await sleep(1800);
  const wdAfter = await apiCall('GET', `/api/orders/${wd.orderId}`, undefined, zhaoToken);
  check('撤回后成交仍「有效」、申请已清空',
    wdAfter.status === '有效' && wdAfter.cancelRequestRole === 'NONE' && wdAfter.cancelRequesterId == null,
    `${wdAfter.status}/${wdAfter.cancelRequestRole}`);
  const wdCardAfter = await cardTextOf(page, 'E2E撤回申请商品');
  check('撤回后卡片恢复「申请撤销成交」', wdCardAfter.includes('申请撤销成交'));

  console.log('\n-- 撤销流转：升级管理员 → 管理端批准 --');
  const adm = await prepareCancelCase(ctx, 'E2E管理员审批商品', '23.00');
  const admNotEscalated = await apiCall('GET', '/api/admin/cancellations', undefined, adminToken2);
  check('升级前管理端待办不含该笔（OP-31-7）',
    !admNotEscalated.some((x) => x.id === adm.orderId),
    `待办 ${admNotEscalated.map((x) => x.id).join(',')}`);
  await login(page, 'lin@campus.edu', accounts.studentPassword);
  await page.goto(`${BASE}/#/me/orders`, { waitUntil: 'networkidle2' });
  await sleep(1500);
  await clickInCard(page, 'E2E管理员审批商品', '申请管理员审批');
  await sleep(1500);

  const escCard = await cardTextOf(page, 'E2E管理员审批商品');
  check('升级后卡片显示「等待管理员裁定」', escCard.includes('等待管理员裁定'), escCard.slice(0, 120));
  check('升级后卡片不再有「撤回申请」', !escCard.includes('撤回申请'), escCard.slice(0, 120));
  await login(page, 'zhao@campus.edu', accounts.studentPassword);
  await page.goto(`${BASE}/#/me/orders`, { waitUntil: 'networkidle2' });
  await sleep(1500);
  const escPeerCard = await cardTextOf(page, 'E2E管理员审批商品');
  check('升级后对方卡片无「同意撤销 / 拒绝」入口',
    !escPeerCard.includes('同意撤销') && !escPeerCard.includes('拒绝'),
    escPeerCard.slice(0, 150));
  check('升级后对方卡片显示「双方只读 / 等待管理员裁定」',
    escPeerCard.includes('已转管理员审批') || escPeerCard.includes('等待管理员裁定'),
    escPeerCard.slice(0, 150));

  const admPending = await apiCall('GET', '/api/admin/cancellations', undefined, adminToken2);
  check('管理员待办含该笔申请',
    admPending.some((x) => x.id === adm.orderId),
    `待办 ${admPending.map((x) => x.id).join(',')}`);

  console.log('\n-- 管理端 --');
  await page.goto(`${BASE}/#/admin/login`, { waitUntil: 'networkidle2' });
  await page.waitForSelector('input', { timeout: 10000 });
  const adminInputs = await page.$$('input');
  await adminInputs[0].click({ clickCount: 3 });
  await adminInputs[0].type(accounts.adminNo);
  await adminInputs[1].click({ clickCount: 3 });
  await adminInputs[1].type(accounts.adminPassword);
  await clickByText(page, 'button', '登录');
  await sleep(1800);
  const kpi = await page.$$eval('.kpi', (els) => els.length).catch(() => 0);
  check('管理端看板渲染 KPI', kpi === 4, `KPI ${kpi}`);

  for (const [path, title] of [
    ['/admin/certs', '学生证审核'],
    ['/admin/products', '商品审核'],
    ['/admin/reports', '举报处置'],
    ['/admin/cancellations', '撤销审批'],
    ['/admin/disputes', '处置异议会话'],
    ['/admin/students', '学生与账号'],
    ['/admin/audit', '审计日志']
  ]) {
    await page.goto(`${BASE}/#${path}`, { waitUntil: 'networkidle2' });
    await sleep(1000);
    const head = await page.$eval('.header .title', (el) => el.textContent).catch(() => '');
    check(`管理端「${title}」页可打开`, head.includes(title), head);
  }

  console.log('\n-- 管理端撤销审批：批准 --');
  await page.goto(`${BASE}/#/admin/cancellations`, { waitUntil: 'networkidle2' });
  await sleep(1500);
  const cancelRows = await page.$eval('body', (el) => el.innerText).catch(() => '');
  check('撤销审批页列出该笔申请与原因',
    cancelRows.includes('E2E管理员审批商品') && cancelRows.includes('约不上时间'));
  await clickByText(page, '.el-table button', '批准撤销');
  const admDialog = await page.$eval('.el-dialog', (el) => el.innerText).catch(() => '');
  check('批准弹窗说明后果（已撤销 + 回到在售 + 不扣分）',
    admDialog.includes('已撤销') && admDialog.includes('不扣任何一方信用分'));
  check('审批意见标注为必填', admDialog.includes('必填'), admDialog.slice(0, 160));
  // 空意见必须被前端拦住：不发请求、弹窗仍在
  await clickByText(page, '.el-dialog button', '批准撤销');
  await sleep(900);
  const dialogStillOpen = await page.$eval('.el-dialog', (el) => el.innerText).catch(() => '');
  check('审批意见留空 → 前端阻止提交', dialogStillOpen.includes('审批意见'), dialogStillOpen.slice(0, 120));
  const admStillPending = await apiCall('GET', `/api/orders/${adm.orderId}`, undefined, linToken);
  check('空意见被拦后申请仍「待管理员审批」', admStillPending.cancelRequestStatus === 'PENDING_ADMIN',
    String(admStillPending.cancelRequestStatus));

  await page.type('.el-dialog textarea', '双方均确认未能交付，批准撤销');
  await clickByText(page, '.el-dialog button', '批准撤销');
  await sleep(1800);
  const admAfter = await apiCall('GET', `/api/orders/${adm.orderId}`, undefined, linToken);
  // 管理员表与学号表的主键各自自增、数字可以重合，所以不能用「审批人 id 不等于买卖双方 id」判定，
  // 要看审计里到底是谁批的（actorType=admin + 该订单的 adminApprove 记录）。
  const adminMe = await apiCall('GET', '/api/auth/me', undefined, adminToken2);
  const audit = await apiCall('GET', '/api/admin/audit?limit=200', undefined, adminToken2);
  const adminApprove = audit.find((x) => x.action === 'order.cancel.adminApprove'
    && String(x.targetId) === String(adm.orderId) && x.actorType === 'admin');
  // D-07：管理员批准同样只终结成交；旧实现会在此写入判定时间，本断言对旧实现必红。
  check('管理员批准后成交「已撤销」且无任何判责（cancelJudgement/judgementAt 均为空）',
    admAfter.status === '已撤销' && admAfter.cancelJudgement == null && admAfter.judgementAt == null,
    `${admAfter.status}/${admAfter.cancelJudgement}/${admAfter.judgementAt}`);
  check('审批人留痕为管理员账号（审计 actorType=admin 且 approverId 与管理员一致）',
    !!adminApprove && String(admAfter.cancelApproverId) === String(adminMe.profile.id),
    `approver=${admAfter.cancelApproverId} admin=${adminMe.profile.id} audit=${!!adminApprove}`);
  const admProduct = await apiCall('GET', `/api/products/${adm.productId}`, undefined, linToken);
  check('管理员批准后商品回到「在售」', admProduct.status === '在售');
  await apiCall('POST', `/api/products/${adm.productId}/take-down`, {}, linToken);
  await page.goto(`${BASE}/#/admin/cancellations`, { waitUntil: 'networkidle2' });
  await sleep(1000);
  const admListAfter = await page.$eval('body', (el) => el.innerText).catch(() => '');
  check('批准后待办里不再出现该笔', !admListAfter.includes('E2E管理员审批商品'));

  console.log('\n-- 控制台错误 --');
  const realErrors = errors.filter((e) => !/favicon|Failed to load resource.*404/i.test(e));
  check('浏览器控制台无报错', realErrors.length === 0, realErrors.slice(0, 3).join(' | '));

  await browser.close();

  console.log(`\n结果：通过 ${pass} 项，失败 ${failures.length} 项`);
  if (failures.length) {
    failures.forEach((f) => console.log('  ✗ ' + f));
    process.exitCode = 1;
  }
}

main().catch((e) => {
  console.error('\n执行失败：', e.message);
  process.exitCode = 1;
});
