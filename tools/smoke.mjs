/**
 * 后端冒烟测试：认证 / 商品 / 交易 / 收藏 / 信用分。
 * 用法：node tools/smoke.mjs [baseUrl]
 */
const BASE = process.argv[2] || 'http://127.0.0.1:8080';

// 演示口令不再写死：从环境变量或首次启动生成的凭据文件读取（见 tools/demo-accounts.mjs）
import { demoAccounts } from './demo-accounts.mjs';
const PNG = 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==';

let pass = 0;
const failures = [];

function check(name, cond, detail = '') {
  if (cond) {
    pass++;
    console.log(`  ✓ ${name}`);
  } else {
    failures.push(`${name} ${detail}`);
    console.log(`  ✗ ${name} ${detail}`);
  }
}

async function req(method, path, body, token) {
  const headers = { 'Content-Type': 'application/json' };
  if (token) headers.Authorization = `Bearer ${token}`;
  const res = await fetch(BASE + path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
  const text = await res.text();
  let json;
  try {
    json = JSON.parse(text);
  } catch {
    json = { raw: text.slice(0, 200) };
  }
  return { status: res.status, body: json };
}

const ok = async (method, path, body, token) => {
  const r = await req(method, path, body, token);
  if (r.body?.code !== 0) throw new Error(`${method} ${path} 期望成功，实际 ${r.status} ${JSON.stringify(r.body)}`);
  return r.body.data;
};

const fail = async (method, path, body, token) => {
  const r = await req(method, path, body, token);
  if (r.body?.code === 0) throw new Error(`${method} ${path} 期望被拒，实际成功`);
  return r.body;
};

const accounts = () => demoAccounts();

const login = async (email) =>
  (await ok('POST', '/api/auth/login', { email, password: accounts().studentPassword })).token;

async function publishAndApprove(token, adminToken, title, price = '35.00', categoryId = 3) {
  const cats = await ok('GET', '/api/categories');
  const created = await ok('POST', '/api/products', {
    title, description: '冒烟测试用商品，描述完整。', price, condition: '九成新',
    categoryId: cats[categoryId - 1].id, images: [PNG]
  }, token);
  await ok('POST', `/api/admin/products/${created.id}/approve`, {}, adminToken);
  return created.id;
}

async function main() {
  console.log(`\n== 冒烟测试 ${BASE} ==`);
  // 开发工具现在要求管理员身份，且开关默认关闭；先登录管理员再重置
  const adminBootstrap = await ok('POST', '/api/auth/admin/login',
    { adminNo: accounts().adminNo, password: accounts().adminPassword });
  const reset = await req('POST', '/api/dev/reset', {}, adminBootstrap.token);
  if (reset.body?.code !== 0) {
    throw new Error(
      '重置演示数据失败（' + reset.status + ' ' + JSON.stringify(reset.body) + '）：\n' +
      '冒烟测试需要后端以 APP_ENABLE_DEV_TOOLS=true 启动（同时仍需管理员登录）。'
    );
  }
  // 重置会清空 sessions 表，之前拿到的令牌一律失效，因此重置后重新登录
  console.log('  （已重置演示数据，保证测试可重复）');

  console.log('\n-- 认证 --');
  const token = await login('lin@campus.edu');
  check('学生登录拿到令牌', typeof token === 'string' && token.length === 64);
  const admin = await ok('POST', '/api/auth/admin/login',
    { adminNo: accounts().adminNo, password: accounts().adminPassword });
  check('管理员登录成功', !!admin.token);
  const bad = await req('POST', '/api/auth/login', { email: 'lin@campus.edu', password: 'wrong' });
  check('错误密码被拒（401）', bad.status === 401 && bad.body.code === 1001);
  const me = await ok('GET', '/api/auth/me', undefined, token);
  check('当前用户是学生', me.kind === 'student' && me.profile.nickname === '林同学');
  const linId = me.profile.id;

  console.log('\n-- 分类与列表 --');
  const cats = await ok('GET', '/api/categories');
  check('8 个分类', cats.length === 8);
  const list0 = await ok('GET', '/api/products?pageSize=50');
  check('公开列表只含在售', list0.items.every((p) => p.status === '在售'));

  console.log('\n-- 发布与审核（ST-01/02/03/08）--');
  const created = await ok('POST', '/api/products', {
    title: '冒烟测试台灯', description: '宿舍用台灯，功能正常，无划痕。', price: '35.00',
    condition: '九成新', categoryId: cats[2].id, images: [PNG]
  }, token);
  check('发布后状态为待审核', created.status === '待审核');
  check('发布不对外展示', (await ok('GET', '/api/products?pageSize=50')).items.every((p) => p.id !== created.id));

  const queue = await ok('GET', '/api/admin/products?status=' + encodeURIComponent('待审核'), undefined, admin.token);
  check('审核队列含该商品', queue.some((p) => p.id === created.id));

  // 空原因必须被拒（2001），此请求不改变商品状态
  const noReason = await fail('POST', `/api/admin/products/${created.id}/reject`, { reason: '', categoryCode: '' }, admin.token);
  check('驳回不填原因被拒', noReason.code === 2001, JSON.stringify(noReason));

  // 普通驳回（未命中 §4.3 清单）允许不填类目编号：SRS UC-06 仅辅流 A 对命中清单要求引用编号，辅流 F 允许清单外驳回待裁定
  await ok('POST', `/api/admin/products/${created.id}/reject`, { reason: '疑似违规', categoryCode: '' }, admin.token);
  let detail = await ok('GET', `/api/products/${created.id}`, undefined, token);
  check('普通驳回允许不填类目编号', detail.status === '已下架' && detail.offShelfReason === '审核不通过'
    && String(detail.reviewNote).indexOf('A1') === -1, JSON.stringify(detail.reviewNote));

  await ok('POST', `/api/products/${created.id}/resubmit`, {}, token);
  detail = await ok('GET', `/api/products/${created.id}`, undefined, token);
  check('重新提交回到待审核', detail.status === '待审核');
  check('重新提交保留商品编号', detail.id === created.id);

  // 命中清单类目时必须引用编号（辅流 A）
  await ok('POST', `/api/admin/products/${created.id}/reject`, { reason: '疑似管制刀具', categoryCode: 'A1' }, admin.token);
  detail = await ok('GET', `/api/products/${created.id}`, undefined, token);
  check('驳回后已下架（审核不通过）', detail.status === '已下架' && detail.offShelfReason === '审核不通过');
  check('命中清单驳回必须带类目编号', String(detail.reviewNote).includes('A1'));

  await ok('POST', `/api/products/${created.id}/resubmit`, {}, token);
  detail = await ok('GET', `/api/products/${created.id}`, undefined, token);
  check('二次重提回到待审核', detail.status === '待审核');

  await ok('POST', `/api/admin/products/${created.id}/approve`, {}, admin.token);
  check('审核通过后在售且可见', (await ok('GET', '/api/products?pageSize=50')).items.some((p) => p.id === created.id));

  console.log('\n-- 编辑重审（ST-12）--');
  const edited = await ok('PATCH', `/api/products/${created.id}`, {
    title: '冒烟测试台灯（改价）', description: '改过描述，价格下调。', price: '30.00',
    condition: '九成新', categoryId: cats[2].id
  }, token);
  check('在售编辑后回到待审核', edited.status === '待审核');
  check('编辑后编号不变', edited.id === created.id);
  check('编辑后从公开列表消失', !(await ok('GET', '/api/products?pageSize=50')).items.some((p) => p.id === created.id));
  await ok('POST', `/api/admin/products/${created.id}/approve`, {}, admin.token);

  console.log('\n-- 下架与重提（ST-06 / ST-08 口径）--');
  const off = await ok('POST', `/api/products/${created.id}/take-down`, {}, token);
  check('下架原因＝卖家主动下架', off.status === '已下架' && off.offShelfReason === '卖家主动下架');
  const resubmitAfterTakeDown = await req('POST', `/api/products/${created.id}/resubmit`, {}, token);
  check('「卖家主动下架」不可直接重提（与 ST-08 封闭集一致）', resubmitAfterTakeDown.body.code === 3001,
    JSON.stringify(resubmitAfterTakeDown.body));

  console.log('\n-- 收藏（UC-09 / BR-11）--');
  const zhao = await login('zhao@campus.edu');
  const zhaoMe = await ok('GET', '/api/auth/me', undefined, zhao);
  const zhaoId = zhaoMe.profile.id;
  const favTarget = await publishAndApprove(token, admin.token, '冒烟测试收藏商品', '12.00', 1);
  await ok('POST', '/api/favorites', { productId: favTarget }, zhao);
  const favs = await ok('GET', '/api/me/favorites', undefined, zhao);
  check('收藏成功并出现在我的收藏', favs.some((f) => f.productId === favTarget) && favs.every((f) => !f.invalid));
  const dupFav = await fail('POST', '/api/favorites', { productId: favTarget }, zhao);
  check('重复收藏被拒（组合唯一）', dupFav.code === 3001, JSON.stringify(dupFav));
  await ok('POST', `/api/products/${favTarget}/take-down`, {}, token);
  const favsAfter = await ok('GET', '/api/me/favorites', undefined, zhao);
  const invalidFav = favsAfter.find((f) => f.productId === favTarget);
  check('商品下架后收藏标记「已失效」且记录保留', !!invalidFav && invalidFav.invalid && invalidFav.invalidLabel === '已失效');

  console.log('\n-- 下单成交（UC-10 / BR-06 / ST-05）--');
  const target = await publishAndApprove(token, admin.token, '冒烟测试成交商品', '88.00', 2);
  const order = await ok('POST', '/api/orders', { productId: target }, zhao);
  check('下单后生成有效成交记录', order.status === '有效');
  check('成交金额＝标价', order.amount === '88.00');
  const soldDetail = await ok('GET', `/api/products/${target}`, undefined, token);
  check('商品在同一动作内转为已售出', soldDetail.status === '已售出');
  const repeatBuy = await ok('POST', '/api/orders', { productId: target }, zhao);
  check('重复提交返回同一订单，不重复成交', repeatBuy.id === order.id);
  const secondBuy = await fail('POST', '/api/orders', { productId: target }, token);
  check('他人对已售出商品下单被拒', secondBuy.code === 3001, JSON.stringify(secondBuy));

  const selfProduct = await publishAndApprove(token, admin.token, '冒烟测试自购商品', '5.00', 1);
  const selfBuy = await fail('POST', '/api/orders', { productId: selfProduct }, token);
  check('不能购买自己发布的商品', selfBuy.code === 3001);
  await ok('POST', `/api/products/${selfProduct}/take-down`, {}, token);

  const zhaoOrders = await ok('GET', '/api/me/orders?role=buyer', undefined, zhao);
  check('买到的订单出现在我的订单', zhaoOrders.some((o) => o.id === order.id));
  const linSellerOrders = await ok('GET', '/api/me/orders?role=seller', undefined, token);
  check('卖出的订单出现在我的订单', linSellerOrders.some((o) => o.id === order.id));

  console.log('\n-- 评价（UC-14 / BR-08 / BR-14 ①）--');
  const creditBefore = (await ok('GET', '/api/me/credit', undefined, zhao)).score;
  await ok('POST', `/api/orders/${order.id}/reviews`, { content: '东西不错，卖家很好沟通。' }, zhao);
  const creditAfter = (await ok('GET', '/api/me/credit', undefined, zhao)).score;
  check('评价人 +2 分', creditAfter === creditBefore + 2, `${creditBefore} -> ${creditAfter}`);
  const dupReview = await fail('POST', `/api/orders/${order.id}/reviews`, { content: '再评一次' }, zhao);
  check('同一订单不可重复评价', dupReview.code === 3001);

  console.log('\n-- 撤销：双方同意 / 拒绝 / 撤回 / 管理员审批（UC-31 / BR-21 / ST-10）--');
  const cancelTarget = await publishAndApprove(zhao, admin.token, '冒烟测试撤销商品', '66.00', 2);
  const cancelOrder = await ok('POST', '/api/orders', { productId: cancelTarget }, token);
  check('买家下线成交（lin 买 zhao 的商品）', cancelOrder.status === '有效' && cancelOrder.myRole === 'buyer');

  const linCreditBefore = (await ok('GET', '/api/me/credit', undefined, token)).score;
  const requested = await ok('POST', `/api/orders/${cancelOrder.id}/cancel`, { reason: '买家不想要了' }, token);
  check('申请撤销后成交仍为「有效」', requested.status === '有效');
  check('申请不改变商品状态（仍已售出）',
    (await ok('GET', `/api/products/${cancelTarget}`, undefined, token)).status === '已售出');
  check('申请人视角为 ME', requested.cancelRequestRole === 'ME');
  check('申请后 cancelRequestStatus=PENDING_PEER', requested.cancelRequestStatus === 'PENDING_PEER',
    String(requested.cancelRequestStatus));
  const repeatRequest = await fail('POST', `/api/orders/${cancelOrder.id}/cancel`, { reason: '买家不想要了' }, token);
  // 重复提交属状态冲突：3001（状态拒绝）或 3003（并发冲突）都表示「不能再次提交」
  check('申请人不可重复提交', repeatRequest.code === 3001 || repeatRequest.code === 3003, JSON.stringify(repeatRequest));
  const sellerView = await ok('GET', `/api/orders/${cancelOrder.id}`, undefined, zhao);
  check('审批人视角为 PEER 且可见原因/时间', sellerView.cancelRequestRole === 'PEER'
    && sellerView.cancelRequestReason === '买家不想要了' && !!sellerView.cancelRequestedAt);
  // OP-31-2：被申请方点「同意」调独立端点；调申请端点必须 409，不得被解释成同意
  const peerCallsApplyEndpoint = await req('POST', `/api/orders/${cancelOrder.id}/cancel`,
    { reason: '买家不想要了' }, zhao);
  check('被申请方调申请端点 → 409（不新建、不视为同意）', peerCallsApplyEndpoint.status === 409,
    `${peerCallsApplyEndpoint.status}/${peerCallsApplyEndpoint.body.code} ${peerCallsApplyEndpoint.body.message}`);
  const approved = await ok('POST', `/api/orders/${cancelOrder.id}/cancel/approve`, {}, zhao);
  check('对方同意后成交转「已撤销」', approved.status === '已撤销');
  // D-07：撤销成交即终结，不再做责任判定；正确终态是 cancel_judgement 与 judgement_at 两列均为空。
  check('同意即撤销、无任何判责（cancelJudgement 与 judgementAt 均为空）',
    approved.cancelJudgement == null && approved.judgementAt == null,
    `cancelJudgement=${approved.cancelJudgement} judgementAt=${approved.judgementAt}`);
  check('同意后申请人仍可看到申请原因与时间（留痕）', approved.cancelRequestStatus === 'APPROVED'
    && approved.cancelReason === '买家不想要了', `${approved.cancelRequestStatus}/${approved.cancelReason}`);
  check('商品回到在售（ST-10）', (await ok('GET', `/api/products/${cancelTarget}`, undefined, token)).status === '在售');
  check('审批人留痕', approved.cancelApproverId === zhaoId);
  check('撤销不扣任何一方信用分', (await ok('GET', '/api/me/credit', undefined, token)).score === linCreditBefore,
    `${linCreditBefore} -> ${(await ok('GET', '/api/me/credit', undefined, token)).score}`);
  // 新增正向锚点：证明「同意」确实落库了（cancelApprovedAt 非空），同时判责两列为空——防「实现什么都不做也绿」
  check('同意已真正落库（cancelApprovedAt 非空、状态已撤销）且判责两列仍为空',
    !!approved.cancelApprovedAt && approved.status === '已撤销'
      && approved.cancelJudgement == null && approved.judgementAt == null,
    `${approved.cancelApprovedAt}/${approved.status}/${approved.cancelJudgement}/${approved.judgementAt}`);
  const dupCancel = await fail('POST', `/api/orders/${cancelOrder.id}/cancel`, { reason: '买家不想要了' }, token);
  check('不可重复撤销', dupCancel.code === 3001);
  const judgeRemoved = await fail('POST', `/api/orders/${cancelOrder.id}/cancel-judgement`, { judgement: '违规' }, zhao);
  // 判据纠偏（不是修 bug）：B+ 口径下 POST /api/orders/{id}/cancel-judgement 已下线，
  // 正确返回是 404 + 3002「接口不存在」；3001 是"端点存在、状态拒绝"的码。
  // 依据：D:\实验报告\软件工程\校园二手交易-约束与测试记录\04-UC31验收裁定与测试判据修正-v1.md
  check('B+ 口径：撤销后不再有免责/违约判定（端点已下线 → 404 + 3002）', judgeRemoved.code === 3002, JSON.stringify(judgeRemoved));

  console.log('\n-- 撤销：拒绝 / 撤回 --');
  const rejectTarget = await publishAndApprove(zhao, admin.token, '冒烟测试拒绝撤销商品', '26.00', 3);
  const rejectOrder = await ok('POST', '/api/orders', { productId: rejectTarget }, token);
  await ok('POST', `/api/orders/${rejectOrder.id}/cancel`, { reason: '约不上时间' }, token);
  const selfReject = await req('POST', `/api/orders/${rejectOrder.id}/cancel/reject`, { reason: '反悔' }, token);
  check('申请人不能拒绝自己的申请（403）', selfReject.status === 403, `${selfReject.status}`);
  const peerRejected = await ok('POST', `/api/orders/${rejectOrder.id}/cancel/reject`, { reason: '已约好今晚取货' }, zhao);
  check('拒绝后成交仍「有效」', peerRejected.status === '有效');
  check('拒绝后无待处理申请', peerRejected.cancelRequestRole === 'NONE');
  check('拒绝后商品仍「已售出」', peerRejected.productStatus === '已售出');
  const withdrawOrder = await ok('POST', '/api/orders', { productId: rejectTarget }, token);
  await ok('POST', `/api/orders/${withdrawOrder.id}/cancel`, { reason: '其他' }, token);
  const withdrawn = await ok('POST', `/api/orders/${withdrawOrder.id}/cancel/withdraw`, {}, token);
  check('撤回后成交仍「有效」且无申请', withdrawn.status === '有效' && withdrawn.cancelRequestRole === 'NONE');
  // 撤回只清申请，不释放商品：再申请一次 → 升级管理员 → 管理员批准，才能让商品回「在售」腾出配额
  await ok('POST', `/api/orders/${withdrawOrder.id}/cancel`, { reason: '其他' }, token);
  await ok('POST', `/api/orders/${withdrawOrder.id}/cancel/request-admin`, {}, token);
  await ok('POST', `/api/admin/cancellations/${withdrawOrder.id}/review`, { approve: true, note: '冒烟测试收尾' }, admin.token);
  await ok('POST', `/api/products/${rejectTarget}/take-down`, {}, zhao);

  console.log('\n-- 撤销：管理员审批 --');
  const adminTarget = await publishAndApprove(zhao, admin.token, '冒烟测试管理员审批撤销', '36.00', 4);
  const adminOrder = await ok('POST', '/api/orders', { productId: adminTarget }, token);
  await ok('POST', `/api/orders/${adminOrder.id}/cancel`, { reason: '货物与描述不符' }, token);
  // OP-31-7：未升级的申请不得进管理员待办
  const pendingBeforeEscalate = await ok('GET', '/api/admin/cancellations', undefined, admin.token);
  check('未升级的申请不进管理员待办（OP-31-7）',
    !pendingBeforeEscalate.some((x) => x.id === adminOrder.id),
    `待办 ${pendingBeforeEscalate.map((x) => x.id).join(',')}`);
  const earlyReview = await req('POST', `/api/admin/cancellations/${adminOrder.id}/review`,
    { approve: true, note: '抢先裁定' }, admin.token);
  check('管理员不得裁定未升级的申请（3001）', earlyReview.status === 409 && earlyReview.body.code === 3001,
    `${earlyReview.status}/${earlyReview.body.code}`);

  console.log('\n-- 升级管理员审批：只读 + 意见必填（AC-31-07 / AC-31-10）--');
  const escalated = await ok('POST', `/api/orders/${adminOrder.id}/cancel/request-admin`, {}, token);
  check('升级后详情 cancelRequestStatus=PENDING_ADMIN', escalated.cancelRequestStatus === 'PENDING_ADMIN',
    String(escalated.cancelRequestStatus));
  check('升级后申请人 canWithdrawRequest=false（双方只读）', escalated.canWithdrawRequest === false);
  const peerAfterEscalate = await ok('GET', `/api/orders/${adminOrder.id}`, undefined, zhao);
  check('升级后对方 canApprove/canReject=false，不显示同意入口',
    peerAfterEscalate.canApproveRequest === false && peerAfterEscalate.canRejectRequest === false,
    `${peerAfterEscalate.canApproveRequest}/${peerAfterEscalate.canRejectRequest}`);
  const peerApproveAfterEscalate = await req('POST', `/api/orders/${adminOrder.id}/cancel/approve`, {}, zhao);
  check('升级后对方点同意 → 3001', peerApproveAfterEscalate.status === 409
    && peerApproveAfterEscalate.body.code === 3001, `${peerApproveAfterEscalate.status}`);
  const peerRejectAfterEscalate = await req('POST', `/api/orders/${adminOrder.id}/cancel/reject`,
    { reason: '不同意' }, zhao);
  check('升级后对方点拒绝 → 3001', peerRejectAfterEscalate.status === 409
    && peerRejectAfterEscalate.body.code === 3001, `${peerRejectAfterEscalate.status}`);
  const withdrawAfterEscalate = await req('POST', `/api/orders/${adminOrder.id}/cancel/withdraw`, {}, token);
  check('升级后申请人撤回 → 3001', withdrawAfterEscalate.status === 409
    && withdrawAfterEscalate.body.code === 3001, `${withdrawAfterEscalate.status}`);
  const pendingList = await ok('GET', '/api/admin/cancellations', undefined, admin.token);
  check('升级后管理端待办出现该申请', pendingList.some((x) => x.id === adminOrder.id));

  const noteMissing = await req('POST', `/api/admin/cancellations/${adminOrder.id}/review`,
    { approve: true }, admin.token);
  check('审批意见缺省 → 2001（422）', noteMissing.status === 422 && noteMissing.body.code === 2001,
    `${noteMissing.status}/${noteMissing.body.code}`);
  const noteBlank = await req('POST', `/api/admin/cancellations/${adminOrder.id}/review`,
    { approve: true, note: '   ' }, admin.token);
  check('审批意见纯空白 → 2001（422）', noteBlank.status === 422 && noteBlank.body.code === 2001,
    `${noteBlank.status}/${noteBlank.body.code}`);
  const noteTooLong = await req('POST', `/api/admin/cancellations/${adminOrder.id}/review`,
    { approve: true, note: 'x'.repeat(201) }, admin.token);
  check('审批意见超 200 字 → 2001（422）', noteTooLong.status === 422 && noteTooLong.body.code === 2001,
    `${noteTooLong.status}/${noteTooLong.body.code}`);
  const stillPending = await ok('GET', `/api/orders/${adminOrder.id}`, undefined, admin.token);
  check('空意见被拒后申请仍「待管理员审批」', stillPending.cancelRequestStatus === 'PENDING_ADMIN'
    && stillPending.status === '有效', `${stillPending.cancelRequestStatus}/${stillPending.status}`);

  const adminApproved = await ok('POST', `/api/admin/cancellations/${adminOrder.id}/review`,
    { approve: true, note: '冒烟测试核实通过' }, admin.token);
  check('管理员批准后成交已撤销', adminApproved.status === '已撤销');
  check('管理员批准后商品回在售', (await ok('GET', `/api/products/${adminTarget}`, undefined, token)).status === '在售');
  await ok('POST', `/api/products/${adminTarget}/take-down`, {}, zhao);

  const rejectTarget2 = await publishAndApprove(zhao, admin.token, '冒烟测试管理员驳回撤销', '28.00', 5);
  const rejectOrder2 = await ok('POST', '/api/orders', { productId: rejectTarget2 }, token);
  await ok('POST', `/api/orders/${rejectOrder2.id}/cancel`, { reason: '其他' }, token);
  const rejectNoNote = await req('POST', `/api/admin/cancellations/${rejectOrder2.id}/review`,
    { approve: false }, admin.token);
  check('驳回时审批意见缺省 → 2001（422）', rejectNoNote.status === 422 && rejectNoNote.body.code === 2001,
    `${rejectNoNote.status}/${rejectNoNote.body.code}`);
  await ok('POST', `/api/orders/${rejectOrder2.id}/cancel/request-admin`, {}, token);
  const adminRejected = await ok('POST', `/api/admin/cancellations/${rejectOrder2.id}/review`,
    { approve: false, note: '证据不足' }, admin.token);
  check('管理员驳回后成交仍「有效」', adminRejected.status === '有效');
  check('管理员驳回后申请清空', adminRejected.cancelRequestRole === 'NONE');
  const studentCall = await req('GET', '/api/admin/cancellations', undefined, token);
  check('学生访问管理端撤销待办被拒（403）', studentCall.status === 403, `${studentCall.status}`);

  console.log('\n-- 并发：双方同时提交申请，终态唯一、后到者 409（BUG-026 / §5.5 并发表）--');
  for (let round = 1; round <= 3; round++) {
    const pid = await publishAndApprove(zhao, admin.token, `冒烟测试并发撤销-${round}`, '30.00', 3);
    const o = await ok('POST', '/api/orders', { productId: pid }, token);
    const [a, b] = await Promise.all([
      req('POST', `/api/orders/${o.id}/cancel`, { reason: '约不上时间' }, token),
      req('POST', `/api/orders/${o.id}/cancel`, { reason: '约不上时间' }, zhao)
    ]);
    const detail = await ok('GET', `/api/orders/${o.id}`, undefined, token);
    // §5.5：双方**同时提交申请**时先到者为申请人，后到者 3003；不得把提交解释为同意，
    // 因此终态必须是「有效 + 一条在途申请」，而不是「已撤销」。
    const won = [a, b].filter((r) => r.body.code === 0);
    const lost = [a, b].filter((r) => r.body.code !== 0);
    check(`第 ${round} 轮并发提交：恰一成功一 409`, won.length === 1 && lost.length === 1
      && lost[0].status === 409 && lost[0].body.code === 3003,
      `${a.status}/${a.body.code} & ${b.status}/${b.body.code}`);
    check(`第 ${round} 轮并发提交后仍是一条在途申请、未撤销`,
      detail.status === '有效' && detail.cancelRequestStatus === 'PENDING_PEER'
        && detail.cancelRequesterId != null,
      `${detail.status}/${detail.cancelRequestStatus}/${detail.cancelRequesterId}`);
    // 收尾：升级后由管理员裁定，商品回在售才能继续下一轮
    await ok('POST', `/api/orders/${o.id}/cancel/request-admin`, {}, token);
    await ok('POST', `/api/admin/cancellations/${o.id}/review`, { approve: true, note: '并发收尾' }, admin.token);
    await ok('POST', `/api/products/${pid}/take-down`, {}, zhao).catch(() => {});
  }

  console.log('\n-- 并发：同一人连点两次申请 → 只有一条申请，另一次 409（BUG-024/026）--');
  {
    const pid = await publishAndApprove(zhao, admin.token, '冒烟测试并发重复申请', '29.00', 3);
    const o = await ok('POST', '/api/orders', { productId: pid }, token);
    const [x, y] = await Promise.all([
      req('POST', `/api/orders/${o.id}/cancel`, { reason: '约不上时间' }, token),
      req('POST', `/api/orders/${o.id}/cancel`, { reason: '约不上时间' }, token)
    ]);
    const winner = [x, y].filter((r) => r.body.code === 0);
    const loser = [x, y].filter((r) => r.body.code !== 0);
    const detail = await ok('GET', `/api/orders/${o.id}`, undefined, token);
    check('连点两次只落一条申请', winner.length === 1 && detail.cancelRequestRole === 'ME'
      && !!detail.cancelRequestedAt, `${winner.length} winner(s), role=${detail.cancelRequestRole}`);
    check('重复的那次拿 409（不是 500）', loser.length === 1 && loser[0].status === 409,
      `${x.status}/${x.body.code} & ${y.status}/${y.body.code}`);
    await ok('POST', `/api/orders/${o.id}/cancel/withdraw`, {}, token);
    await ok('POST', `/api/orders/${o.id}/cancel`, { reason: '约不上时间' }, token);
    await ok('POST', `/api/orders/${o.id}/cancel/request-admin`, {}, token);
    await ok('POST', `/api/admin/cancellations/${o.id}/review`, { approve: true, note: '收尾' }, admin.token);
    await ok('POST', `/api/products/${pid}/take-down`, {}, zhao).catch(() => {});
  }

  console.log('\n-- 并发：同意↔拒绝、撤回↔同意 唯一终态（K2/K3）--');
  for (const kind of ['approve-reject', 'withdraw-approve']) {
    for (let round = 1; round <= 3; round++) {
      const pid = await publishAndApprove(zhao, admin.token,
        `冒烟测试并发表-${kind}-${round}`, '27.00', 3);
      const o = await ok('POST', '/api/orders', { productId: pid }, token);
      await ok('POST', `/api/orders/${o.id}/cancel`, { reason: '约不上时间' }, token);
      const [first, second] = kind === 'approve-reject'
        ? await Promise.all([
          req('POST', `/api/orders/${o.id}/cancel/approve`, {}, zhao),
          req('POST', `/api/orders/${o.id}/cancel/reject`, { reason: '不同意' }, zhao)
        ])
        : await Promise.all([
          req('POST', `/api/orders/${o.id}/cancel/withdraw`, {}, token),
          req('POST', `/api/orders/${o.id}/cancel/approve`, {}, zhao)
        ]);
      const winners = [first, second].filter((r) => r.body.code === 0);
      const losers = [first, second].filter((r) => r.body.code !== 0);
      check(`并发表 ${kind} 第 ${round} 轮：恰一 200 + 一 409/3001`,
        winners.length === 1 && losers.length === 1 && losers[0].status === 409
          && losers[0].body.code === 3001,
        `${first.status}/${first.body.code} & ${second.status}/${second.body.code}`);
      const after = await ok('GET', `/api/orders/${o.id}`, undefined, token);
      // 合法终态只有两种：同意先落库 → 已撤销；拒绝/撤回先落库 → 有效且申请清空
      // **绝不允许**「有效 + 申请人是被申请方」——那是把同意误当新建申请
      check(`并发表 ${kind} 第 ${round} 轮：终态唯一且申请人不被回填`, (
        after.status === '已撤销' && after.cancelJudgement == null && after.judgementAt == null && after.cancelRequesterId == null
      ) || (
        after.status === '有效' && after.cancelRequesterId == null && after.cancelRequestRole === 'NONE'
      ), `${after.status}/${after.cancelRequestRole}/${after.cancelRequesterId}`);
      // 收尾：BR-06 限制每人最多 5 笔「有效」成交，被拒绝/撤回的那轮必须再走一遍
      // 「申请 → 升级 → 管理员批准」，否则有效成交会累积到上限、把后面的用例挡掉。
      if (after.status === '有效') {
        if (after.cancelRequesterId == null) {
          await ok('POST', `/api/orders/${o.id}/cancel`, { reason: '其他' }, token);
        }
        await ok('POST', `/api/orders/${o.id}/cancel/request-admin`, {}, token);
        await ok('POST', `/api/admin/cancellations/${o.id}/review`,
          { approve: true, note: '并发收尾' }, admin.token);
      }
      await ok('POST', `/api/products/${pid}/take-down`, {}, zhao).catch(() => {});
    }
  }

  console.log('\n-- 已评价后不可撤销 --');
  const reviewTarget = await publishAndApprove(zhao, admin.token, '冒烟测试评价后撤销', '20.00', 4);
  const reviewOrder = await ok('POST', '/api/orders', { productId: reviewTarget }, token);
  await ok('POST', `/api/orders/${reviewOrder.id}/reviews`, { content: '好评。' }, token);
  const cancelAfterReview = await fail('POST', `/api/orders/${reviewOrder.id}/cancel`, { reason: '买家不想要了' }, token);
  check('已提交评价后撤销被拒', cancelAfterReview.code === 3001, JSON.stringify(cancelAfterReview));

  console.log('\n-- 私信（UC-29 / UC-30 / BR-20 / NFR-09）--');
  const lv = await login('lv@campus.edu');
  const msgProduct = await publishAndApprove(token, admin.token, '冒烟测试私信商品', '18.00', 5);
  const lvSend = await fail('POST', '/api/messages', { productId: msgProduct, content: '你好' }, lv);
  check('未认证学生不能发起私信', lvSend.code === 1003, JSON.stringify(lvSend));
  await ok('POST', '/api/messages', { productId: msgProduct, content: '同学你好，这个还在吗？' }, zhao);
  const convs = await ok('GET', '/api/messages/conversations', undefined, token);
  const conv = convs.find((c) => c.productId === msgProduct);
  check('卖家会话列表出现该会话', !!conv && conv.unread >= 1);
  check('会话未读数与实际未读一致', conv.unread === 1, String(conv && conv.unread));
  const convDetail = await ok('GET', `/api/messages/conversations/${msgProduct}/${zhaoId}`, undefined, token);
  check('打开会话后未读置为已读', convDetail.messages.every((m) => m.read === true));
  const low = await login('low@campus.edu');
  const peek = await fail('GET', `/api/messages/conversations/${msgProduct}/${zhaoId}`, undefined, low);
  check('第三方读取他人会话被拒（0 条正文）', peek.code === 1003 || peek.code === 3001, JSON.stringify(peek));
  // 释放该商品的在售名额，避免后续发布触发 BR-02 上限
  await ok('POST', `/api/products/${msgProduct}/take-down`, {}, token);

  console.log('\n-- 通知（UC-18 / BR-15）--');
  const notes = await ok('GET', '/api/notifications', undefined, token);
  check('通知列表可按人返回', notes.total >= 1);
  const badge = await ok('GET', '/api/badge', undefined, token);
  check('红点分别统计通知与私信', typeof badge.notificationUnread === 'number' && typeof badge.messageUnread === 'number');
  await ok('POST', '/api/notifications/read-all', {}, token);
  const badge2 = await ok('GET', '/api/badge', undefined, token);
  check('全部已读后通知红点清零', badge2.notificationUnread === 0);

  console.log('\n-- 个人主页（UC-33 / §6.5）--');
  const guestProfile = await req('GET', `/api/students/${zhaoId}/profile`);
  check('游客不可查看他人主页', guestProfile.status === 401);
  const otherProfile = await ok('GET', `/api/students/${zhaoId}/profile`, undefined, token);
  check('他人主页不含手机号/宿舍', otherProfile.student.phone === undefined && otherProfile.student.dorm === undefined);
  check('他人主页展示在售商品与评价区', Array.isArray(otherProfile.inSaleProducts) && Array.isArray(otherProfile.reviews));
  const selfProfile = await ok('GET', `/api/students/${linId}/profile`, undefined, token);
  check('本人主页可见自己的联系方式', selfProfile.self === true && !!selfProfile.selfExtra);

  console.log('\n-- 举报与处置（UC-12 / UC-13 / BR-14 ② / ST-07）--');
  const reportTarget = await publishAndApprove(token, admin.token, '冒烟测试被举报商品', '42.00', 6);
  const report = await ok('POST', '/api/reports', {
    targetType: '商品', targetId: reportTarget, type: '虚假描述', reason: '描述与实物不符，实际尺寸小很多。'
  }, zhao);
  check('举报后为待处理', report.handleStatus === '待处理');
  const dupReport = await fail('POST', '/api/reports', {
    targetType: '商品', targetId: reportTarget, type: '虚假描述', reason: '再举报一次'
  }, zhao);
  check('同一对象重复举报被拒', dupReport.code === 3001);
  const typeMismatch = await fail('POST', '/api/reports', {
    targetType: '商品', targetId: reportTarget, type: '收款不履约', reason: '类型不对'
  }, zhao);
  check('类型与对象不匹配被拒', typeMismatch.code === 2001);

  const creditBeforeReport = (await ok('GET', '/api/me/credit', undefined, token)).score;
  const handled = await ok('POST', `/api/admin/reports/${report.id}/handle`, {
    upheld: true, actions: ['强制下架商品', '扣信用分'], result: '核实与描述不符，强制下架。', categoryCode: 'C3'
  }, admin.token);
  check('举报成立后为已处理', handled.handleStatus === '已处理');
  const offedProduct = await ok('GET', `/api/products/${reportTarget}`, undefined, token);
  check('被处置商品转为已下架（管理员违规下架）',
    offedProduct.status === '已下架' && offedProduct.offShelfReason === '管理员违规下架');
  const creditAfterReport = (await ok('GET', '/api/me/credit', undefined, token)).score;
  check('举报成立：被举报方 −10（BR-14 ②）', creditAfterReport === creditBeforeReport - 10,
    `${creditBeforeReport} -> ${creditAfterReport}`);

  const secondTarget = await publishAndApprove(token, admin.token, '冒烟测试不成立举报', '9.00', 7);
  const report2 = await ok('POST', '/api/reports', {
    targetType: '商品', targetId: secondTarget, type: '价格欺诈', reason: '感觉价格偏高。'
  }, zhao);
  const rejected = await ok('POST', `/api/admin/reports/${report2.id}/handle`, {
    upheld: false, actions: [], result: '经核实价格属正常区间。'
  }, admin.token);
  check('举报不成立时状态为已驳回', rejected.handleStatus === '已驳回');
  const unchanged = await ok('GET', '/api/products/' + secondTarget, undefined, token);
  check('举报不成立时商品状态不变', unchanged.status === '在售');

  console.log('\n-- 定时任务（AT-06/07、BR-14 ③；B+ 取消撤销自动判定）--');
  const pendingProduct = await publishAndApprove(zhao, admin.token, '冒烟测试待评价订单', '31.00', 8);
  await ok('POST', '/api/orders', { productId: pendingProduct }, token);
  const cancelLater = await publishAndApprove(zhao, admin.token, '冒烟测试撤销后不回扣', '23.00', 1);
  const cancelOrder2 = await ok('POST', '/api/orders', { productId: cancelLater }, token);
  await ok('POST', `/api/orders/${cancelOrder2.id}/cancel`, { reason: '约不上时间' }, token);
  await ok('POST', `/api/orders/${cancelOrder2.id}/cancel/approve`, {}, zhao);
  await ok('POST', '/api/dev/time-shift', { hours: 192 }, admin.token);
  const sched = await ok('POST', '/api/dev/scheduler/run', {}, admin.token);
  check('7 天后未评价方被扣分（BR-14 ③）', sched.counts.noReviewPenalties >= 1, JSON.stringify(sched.counts));
  check('调度器不再产出撤销自动判定（B+ 无自动扣分）',
    !('cancelAutoJudgements' in sched.counts) && !('cancelPenalties' in sched.counts),
    JSON.stringify(sched.counts));
  const settled = await ok('GET', `/api/orders/${cancelOrder2.id}`, undefined, token);
  // D-07：撤销成交即终结，调度器不得把已撤销单改写成任何责任判定（旧实现会在此写入判定值与判定时间）
  check('撤销记录 7 天后仍无判责（cancelJudgement 与 judgementAt 均为空、不被改写）',
    settled.status === '已撤销' && settled.cancelJudgement == null && settled.judgementAt == null,
    `${settled.status}/${settled.cancelJudgement}/${settled.judgementAt}`);
  const sched2 = await ok('POST', '/api/dev/scheduler/run', {}, admin.token);
  check('重复执行不重复扣分', !sched2.counts.noReviewPenalties, JSON.stringify(sched2.counts));
  await ok('POST', '/api/dev/time-reset', {}, admin.token);
  await ok('POST', `/api/products/${cancelLater}/take-down`, {}, zhao).catch(() => {});

  console.log('\n-- 撤销申请停留满 168 小时：只提醒不裁决（BR-21 ⑥ / L3 / M4）--');
  const stayTarget = await publishAndApprove(zhao, admin.token, '冒烟测试停留超时撤销', '24.00', 6);
  const stayOrder = await ok('POST', '/api/orders', { productId: stayTarget }, token);
  await ok('POST', `/api/orders/${stayOrder.id}/cancel`, { reason: '约不上时间' }, token);
  await ok('POST', '/api/dev/time-shift', { hours: 200 }, admin.token);
  await ok('POST', '/api/dev/scheduler/run', {}, admin.token);
  const stayAfter = await ok('GET', `/api/orders/${stayOrder.id}`, undefined, token);
  check('满 168 小时 cancelTimeout=true', stayAfter.cancelTimeout === true, String(stayAfter.cancelTimeout));
  check('超时只提醒不改状态（仍「有效 + 待对方同意」）',
    stayAfter.status === '有效' && stayAfter.cancelRequestStatus === 'PENDING_PEER',
    `${stayAfter.status}/${stayAfter.cancelRequestStatus}`);
  // 注意：+200h 同时会让这笔**未评价**成交触发 BR-14 ③ 的 −1，那是未评价扣分，与撤销无关。
  // 因此这里不断言总分不变，而是断言「撤销链路没有产生任何判责/信用流水」——
  // 这正是 BR-21 ⑤ 与 AC-31-14 要求的口径。
  const stayCredit = await ok('GET', '/api/me/credit', undefined, token);
  check('超时不产生撤销判责与撤销信用流水（不自动通过/驳回/扣分）',
    stayAfter.cancelJudgement == null
      && !stayCredit.records.some((r) => String(r.orderId) === String(stayOrder.id)
        && /撤销|违约/.test(String(r.eventType) + String(r.reason))),
    `judgement=${stayAfter.cancelJudgement} records=${
      stayCredit.records.filter((r) => String(r.orderId) === String(stayOrder.id))
        .map((r) => r.eventType).join('/') || '0'}`);
  const stayNotes = await ok('GET', '/api/notifications?pageSize=100', undefined, token);
  check('双方各收到一条含「超时」的停留提醒',
    stayNotes.items.some((n) => n.relatedId === stayOrder.id && String(n.title).includes('超时')),
    stayNotes.items.filter((n) => n.relatedId === stayOrder.id).map((n) => n.title).join('/'));
  const stayAdminNotes = await ok('GET', '/api/notifications?pageSize=100', undefined, admin.token);
  check('管理员也收到该笔停留提醒',
    stayAdminNotes.items.some((n) => n.relatedId === stayOrder.id && String(n.title).includes('超时')));
  const stayAudit = await ok('GET', '/api/admin/audit?limit=200&action=order.cancel.timeout', undefined, admin.token);
  check('审计写入 order.cancel.timeout',
    stayAudit.some((x) => String(x.targetId) === String(stayOrder.id)),
    `rows=${stayAudit.length}`);
  const staySched2 = await ok('POST', '/api/dev/scheduler/run', {}, admin.token);
  check('同一自然日重复执行不重复提醒', !staySched2.counts.cancelTimeouts, JSON.stringify(staySched2.counts));
  console.log('\n-- 升级后满 24 小时：只提醒管理员，不裁决、不新增动作名（BR-21 ⑥）--');
  // 复用同一条已停留超时的申请：升级后再推 30 小时，验证「只提醒管理员、不裁决」
  await ok('POST', `/api/orders/${stayOrder.id}/cancel/request-admin`, {}, token);
  await ok('POST', '/api/dev/time-shift', { hours: 30 }, admin.token);
  const escSched = await ok('POST', '/api/dev/scheduler/run', {}, admin.token);
  check('调度器计入升级超时且不改状态', escSched.counts.cancelAdminTimeouts >= 1, JSON.stringify(escSched.counts));
  const escAfter = await ok('GET', `/api/orders/${stayOrder.id}`, undefined, admin.token);
  check('升级超时后仍「待管理员审批」、未自动裁决',
    escAfter.status === '有效' && escAfter.cancelRequestStatus === 'PENDING_ADMIN',
    `${escAfter.status}/${escAfter.cancelRequestStatus}`);
  const escAudit = await ok('GET', '/api/admin/audit?limit=200', undefined, admin.token);
  check('升级超时不新增审计动作名（八项固定名之外 0 条）',
    !escAudit.some((x) => /order\.cancel\.(adminTimeout|escalationTimeout)/.test(String(x.action))),
    escAudit.map((x) => x.action).filter((a) => String(a).startsWith('order.cancel')).join(','));
  await ok('POST', `/api/admin/cancellations/${stayOrder.id}/review`,
    { approve: true, note: '超时用例收尾' }, admin.token);
  await ok('POST', '/api/dev/time-reset', {}, admin.token);
  await ok('POST', `/api/products/${stayTarget}/take-down`, {}, zhao).catch(() => {});

  console.log('\n-- 封禁联动（ST-13 / BR-10 / BR-19）--');
  const banTarget = await publishAndApprove(zhao, admin.token, '冒烟测试封禁商品', '15.00', 2);
  const banRes = await ok('POST', `/api/admin/students/${zhaoId}/account-status`,
    { status: '封禁', reason: '冒烟测试封禁' }, admin.token);
  check('封禁时联动下架其在售商品', banRes.offShelf >= 1, JSON.stringify(banRes));
  const bannedProduct = await ok('GET', `/api/products/${banTarget}`, undefined, admin.token);
  check('商品转为已下架（管理员违规下架）',
    bannedProduct.status === '已下架' && bannedProduct.offShelfReason === '管理员违规下架');
  const bannedProfile = await ok('GET', `/api/admin/students/${zhaoId}`, undefined, admin.token);
  check('封禁不改变认证状态（BR-19）', bannedProfile.certStatus === '已认证');

  console.log('\n-- 权限面 --');
  const noAuth = await req('GET', '/api/me/products');
  check('未登录访问受保护接口返回 401', noAuth.status === 401);
  const adminCreate = await fail('POST', '/api/products', {
    title: '管理员发布', description: 'x', price: '1.00', condition: '全新', categoryId: cats[0].id, images: [PNG]
  }, admin.token);
  check('管理员不能发布商品', adminCreate.code === 1003, JSON.stringify(adminCreate));
  const adminOrders = await fail('GET', '/api/me/orders', undefined, admin.token);
  check('管理员无「我的订单」视图', adminOrders.code === 1003);

  console.log('\n-- 改密吊销其他设备会话（NFR-10 ⑥ / BUG-002-2b）--');
  // 放在最后并复原口令：中途改密会让后面所有用例的登录全部失效
  const s1 = (await ok('POST', '/api/auth/admin/login',
    { adminNo: accounts().adminNo, password: accounts().adminPassword })).token;
  const s2 = (await ok('POST', '/api/auth/admin/login',
    { adminNo: accounts().adminNo, password: accounts().adminPassword })).token;
  const tempPassword = 'AdmSmoke2026b';
  const changed = await req('POST', '/api/auth/admin/change-password',
    { oldPassword: accounts().adminPassword, newPassword: tempPassword }, s1);
  check('管理员改密成功', changed.body.code === 0, JSON.stringify(changed.body));
  const oldDevice = await req('GET', '/api/admin/dashboard', undefined, s2);
  check('另一设备的旧令牌立即失效（401）', oldDevice.status === 401, `${oldDevice.status}`);
  const currentDevice = await req('GET', '/api/admin/dashboard', undefined, s1);
  check('执行改密的会话不被误踢', currentDevice.body.code === 0, `${currentDevice.status}`);
  const oldTokenChange = await req('POST', '/api/auth/admin/change-password',
    { oldPassword: accounts().adminPassword, newPassword: 'AdmSmoke2026c' }, s2);
  check('旧令牌不能再改密（401）', oldTokenChange.status === 401, `${oldTokenChange.status}`);
  const newLogin = await ok('POST', '/api/auth/admin/login',
    { adminNo: accounts().adminNo, password: tempPassword });
  check('新密码可登录且拿到新会话', !!newLogin.token);
  const restored = await req('POST', '/api/auth/admin/change-password',
    { oldPassword: tempPassword, newPassword: accounts().adminPassword }, newLogin.token);
  check('口令已复原（用例可重复执行）', restored.body.code === 0, JSON.stringify(restored.body));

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
