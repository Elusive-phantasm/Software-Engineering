<template>
  <div class="page">
    <h2 class="section-title">我的订单</h2>
    <el-alert type="info" :closable="false" class="mb"
              title="订单只有「有效/已撤销」状态。撤销必须由一方发起、另一方同意后生效；任一方可转管理员审批，转交后双方只读。成交仅表示下单成功，不代表已付款或已交货。" />

    <el-tabs v-model="role" @tab-change="load">
      <el-tab-pane label="全部" name="all" />
      <el-tab-pane label="我买到的" name="buyer" />
      <el-tab-pane label="我卖出的" name="seller" />
    </el-tabs>

    <div v-if="orders.length" class="list">
      <div v-for="o in orders" :key="o.id" class="order card">
        <div class="head">
          <div>
            <span class="role-tag">{{ o.myRole === 'buyer' ? '买家' : '卖家' }}</span>
            <span class="title">{{ o.productTitle }}</span>
          </div>
          <div class="head-right">
            <StatusTag :status="o.status" />
            <StatusTag v-if="o.cancelJudgement" :status="o.cancelJudgement" />
          </div>
        </div>
        <div class="meta">
          <span>成交金额 ¥{{ o.amount }}</span>
          <span>成交时间 {{ format(o.createdAt) }}</span>
          <span>对方 {{ o.peerNickname || '—' }}</span>
          <span>商品状态 {{ o.productStatus || '—' }}</span>
        </div>
        <div v-if="o.status === '已撤销'" class="cancel-info">
          由{{ o.cancelInitiatorId === auth.me?.id ? '我' : '对方' }}撤销 · 原因：{{ o.cancelReason }}
        </div>
        <div v-else-if="o.cancelRequestStatus === 'PENDING_ADMIN'" class="cancel-info pending">
          已转管理员审批 · 原因：{{ o.cancelRequestReason }} · 申请时间：{{ format(o.cancelRequestedAt) }}
          <span class="readonly">（双方只读，结果由管理员裁定）</span>
        </div>
        <div v-else-if="o.cancelRequestRole === 'PEER'" class="cancel-info pending">
          对方申请撤销 · 原因：{{ o.cancelRequestReason }} · 申请时间：{{ format(o.cancelRequestedAt) }}
          <span v-if="o.cancelTimeout" class="timeout">（已停留超 168 小时，平台只提醒不自动处理）</span>
        </div>
        <div v-else-if="o.cancelRequestRole === 'ME'" class="cancel-info">
          我已申请撤销 · 原因：{{ o.cancelRequestReason }} · 等待对方同意或拒绝
          <span v-if="o.cancelTimeout" class="timeout">（已停留超 168 小时，平台只提醒不自动处理）</span>
        </div>
        <div class="ops">
          <el-button v-if="o.canReview" size="small" type="primary" @click="openReview(o)">评价</el-button>
          <!-- 升级后双方只读：服务端已把 canApprove/Reject/Withdraw 置假，这里不显示任何操作入口 -->
          <template v-if="o.canApproveRequest">
            <el-button size="small" type="danger" @click="openApprove(o)">同意撤销</el-button>
            <el-button size="small" plain @click="openReject(o)">拒绝</el-button>
          </template>
          <el-button v-else-if="o.canCancel" size="small" type="danger" plain @click="openCancel(o)">申请撤销成交</el-button>
          <el-button v-if="o.canWithdrawRequest" size="small" plain @click="submitWithdraw(o)">撤回申请</el-button>
          <el-button v-if="o.canRequestAdminReview && auth.isStudent" size="small" text
                     @click="requestAdmin(o)">申请管理员审批</el-button>
          <span v-if="o.cancelRequestStatus === 'PENDING_ADMIN'" class="readonly-tag">等待管理员裁定</span>
          <el-button size="small" text @click="openProduct(o)">查看商品</el-button>
          <el-button size="small" text type="danger" @click="openReportUser(o)">举报该用户</el-button>
        </div>
      </div>
    </div>
    <el-empty v-else description="还没有成交记录，去逛逛首页吧" />

    <!-- 评价 -->
    <el-dialog v-model="reviewDialog" title="评价这笔交易" width="480px">
      <el-alert type="info" :closable="false" class="mb"
                title="仅文字评价，不设星级；成交后 7 天内可评，双方均提交后展示。" />
      <el-input v-model="reviewContent" type="textarea" :rows="4" maxlength="500" show-word-limit />
      <template #footer>
        <el-button @click="reviewDialog = false">取消</el-button>
        <el-button type="primary" @click="submitReview">提交评价</el-button>
      </template>
    </el-dialog>

    <!-- 申请撤销（只提交申请） -->
    <el-dialog v-model="cancelDialog" title="撤销成交" width="460px">
      <el-alert type="warning" :closable="false" class="mb"
                title="撤销需对方同意后生效：本次提交后成交仍为「有效」，商品仍为「已售出」；对方同意后成交转为「已撤销」，商品回到「在售」。对方长期不处理时，任一方可申请管理员审批。" />
      <el-radio-group v-model="cancelReason" class="reasons">
        <el-radio v-for="r in reasons" :key="r" :value="r">{{ r }}</el-radio>
      </el-radio-group>
      <template #footer>
        <el-button @click="cancelDialog = false">取消</el-button>
        <el-button type="danger" @click="submitCancel">提交撤销申请</el-button>
      </template>
    </el-dialog>

    <!-- 同意撤销（独立操作 OP-31-2，不再复用申请对话框） -->
    <el-dialog v-model="approveDialog" title="同意撤销申请" width="460px">
      <el-alert type="warning" :closable="false" class="mb"
                :title="`对方申请撤销这笔成交，原因：${current?.cancelRequestReason || '—'}。点「同意撤销」后成交立即转为「已撤销」，商品回到「在售」。`" />
      <template #footer>
        <el-button @click="approveDialog = false">取消</el-button>
        <el-button type="danger" @click="submitApprove">同意撤销</el-button>
      </template>
    </el-dialog>

    <!-- 拒绝对方申请 -->
    <el-dialog v-model="rejectDialog" title="拒绝撤销申请" width="460px">
      <el-alert type="info" :closable="false" class="mb"
                title="拒绝后成交仍为「有效」、商品仍为「已售出」，双方都不会因此扣分。" />
      <el-input v-model="rejectReason" type="textarea" :rows="3" maxlength="200" show-word-limit
                placeholder="可填写拒绝说明，便于对方了解原因（选填）" />
      <template #footer>
        <el-button @click="rejectDialog = false">取消</el-button>
        <el-button type="danger" @click="submitReject">确认拒绝</el-button>
      </template>
    </el-dialog>

    <!-- 举报用户 -->
    <el-dialog v-model="reportDialog" title="举报该用户" width="480px">
      <el-alert type="info" :closable="false" class="mb"
                title="对学生的举报只受理与该用户的成交或沟通中发生的行为（BR-04）" />
      <el-form label-position="top">
        <el-form-item label="举报类型">
          <el-radio-group v-model="reportType">
            <el-radio value="收款不履约">收款不履约</el-radio>
            <el-radio value="其他">其他</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="举报说明">
          <el-input v-model="reportReason" type="textarea" :rows="3" maxlength="200" show-word-limit
                    placeholder="说明发生了什么，便于管理员结合私信与成交记录核实" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="reportDialog = false">取消</el-button>
        <el-button type="danger" @click="submitReport">提交举报</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { onMounted, ref } from 'vue';
import { useRouter } from 'vue-router';
import { ElMessage } from 'element-plus';
import StatusTag from '../../components/StatusTag.vue';
import { favoriteApi, orderApi, socialApi } from '../../api';
import { useAuthStore } from '../../stores/auth';

const auth = useAuthStore();
const router = useRouter();
const orders = ref([]);
const role = ref('all');
const reasons = ['买家不想要了', '卖家不卖了', '货物与描述不符', '约不上时间', '其他'];

const reviewDialog = ref(false);
const reviewContent = ref('');
const current = ref(null);

const cancelDialog = ref(false);
const cancelReason = ref(reasons[0]);
const approveDialog = ref(false);

const reportDialog = ref(false);
const reportType = ref('收款不履约');
const reportReason = ref('');

const rejectDialog = ref(false);
const rejectReason = ref('');

function format(value) {
  return value ? String(value).replace('T', ' ').slice(0, 16) : '—';
}

async function load() {
  const res = await orderApi.mine(role.value);
  orders.value = res.data;
}

function openReview(o) {
  current.value = o;
  reviewContent.value = '';
  reviewDialog.value = true;
}

async function submitReview() {
  if (!reviewContent.value.trim()) {
    ElMessage.warning('请填写评价内容');
    return;
  }
  await orderApi.review(current.value.id, reviewContent.value.trim());
  ElMessage.success('评价已提交');
  reviewDialog.value = false;
  load();
}

function openCancel(o) {
  current.value = o;
  cancelReason.value = reasons[0];
  cancelDialog.value = true;
}

function openApprove(o) {
  current.value = o;
  approveDialog.value = true;
}

function openReject(o) {
  current.value = o;
  rejectReason.value = '';
  rejectDialog.value = true;
}

async function submitCancel() {
  const res = await orderApi.cancel(current.value.id, cancelReason.value);
  // 申请端点恒为「提交申请」；若并发下对方已先处理，服务端返回 409，由 http 层提示，不会走到这里
  ElMessage.success(res.message || '撤销申请已提交，等待对方同意');
  cancelDialog.value = false;
  load();
}

async function submitApprove() {
  const res = await orderApi.approveCancel(current.value.id);
  ElMessage.success(res.message || '已同意撤销，成交已撤销');
  approveDialog.value = false;
  load();
}

async function submitReject() {
  const res = await orderApi.rejectCancel(current.value.id, rejectReason.value.trim());
  ElMessage.success(res.message || '已拒绝撤销申请，成交仍为有效');
  rejectDialog.value = false;
  load();
}

async function submitWithdraw(o) {
  await orderApi.withdrawCancel(o.id);
  ElMessage.success('已撤回撤销申请，成交仍为有效');
  load();
}

async function requestAdmin(o) {
  const res = await orderApi.requestAdminReview(o.id);
  ElMessage.success(res.message || '已转管理员审批，双方只读');
  load();
}

function openProduct(o) {
  router.push(`/product/${o.productId}`);
}

function openReportUser(o) {
  current.value = o;
  reportType.value = '收款不履约';
  reportReason.value = '';
  reportDialog.value = true;
}

async function submitReport() {
  if (!reportReason.value.trim()) {
    ElMessage.warning('请填写举报说明');
    return;
  }
  await socialApi.report({
    targetType: '学生',
    targetId: current.value.peerId,
    type: reportType.value,
    reason: reportReason.value.trim()
  });
  ElMessage.success('举报已提交，管理员将在 24 小时内处理');
  reportDialog.value = false;
}

onMounted(load);
</script>

<style scoped>
.mb { margin-bottom: 12px; }
.list { display: flex; flex-direction: column; gap: 12px; }
.order { padding: 14px 16px; }
.head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
}
.head-right { display: flex; gap: 6px; }
.role-tag {
  background: var(--brand-light);
  color: var(--brand);
  font-size: 12px;
  border-radius: 4px;
  padding: 2px 6px;
  margin-right: 8px;
}
.title { font-weight: 600; }
.meta {
  display: flex;
  gap: 18px;
  flex-wrap: wrap;
  color: var(--muted);
  font-size: 13px;
  margin-top: 8px;
}
.cancel-info {
  margin-top: 8px;
  font-size: 13px;
  color: #b26a00;
}
.cancel-info.pending { font-weight: 600; }
.timeout { color: #d9534f; font-weight: 600; }
.readonly { color: var(--muted); font-weight: 400; }
.readonly-tag {
  font-size: 12px;
  color: #b26a00;
  align-self: center;
}
.ops {
  margin-top: 10px;
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}
.reasons {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
</style>
