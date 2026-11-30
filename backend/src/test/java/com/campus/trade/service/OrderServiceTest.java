package com.campus.trade.service;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.campus.trade.audit.AuditService;
import com.campus.trade.common.BizException;
import com.campus.trade.common.ErrorCode;
import com.campus.trade.config.AppProperties;
import com.campus.trade.constant.OrderStatus;
import com.campus.trade.constant.ProductStatus;
import com.campus.trade.entity.Favorite;
import com.campus.trade.entity.Product;
import com.campus.trade.entity.Review;
import com.campus.trade.entity.Student;
import com.campus.trade.entity.TradeOrder;
import com.campus.trade.mapper.*;
import com.campus.trade.security.AuthUser;
import com.campus.trade.util.TimeProvider;
import com.campus.trade.vo.Views;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OrderServiceTest {
    @Mock TradeOrderMapper orderMapper;
    @Mock ProductMapper productMapper;
    @Mock ReviewMapper reviewMapper;
    @Mock StudentMapper studentMapper;
    @Mock FavoriteMapper favoriteMapper;
    @Mock PermissionService permissionService;
    @Mock NotificationService notificationService;
    @Mock CreditService creditService;
    @Mock AuditService auditService;
    @Mock TimeProvider timeProvider;
    @Spy @InjectMocks OrderService service;

    private final AppProperties props = new AppProperties();
    private final AuthUser buyerUser = new AuthUser("student", 2L, "student");
    private final AuthUser adminUser = new AuthUser("admin", 1L, "admin");

    /**
     * 纯 Mockito 单测没有 SqlSessionFactory，MyBatis-Plus 的 lambda 列名缓存为空，
     * `Wrappers.<TradeOrder>lambdaUpdate()` 会抛「can not find lambda cache」。
     * 这里显式注册实体元数据，让 Wrapper 能解析列名（不连库）。
     */
    @BeforeAll
    static void initTableMeta() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        for (Class<?> type : new Class<?>[]{TradeOrder.class, Product.class, Review.class, Favorite.class}) {
            TableInfoHelper.initTableInfo(assistant, type);
        }
    }

    @BeforeEach
    void setUp() {
        service = spy(new OrderService(orderMapper, productMapper, reviewMapper, studentMapper,
                favoriteMapper, permissionService, notificationService, creditService,
                auditService, timeProvider, props));

    }

    @Test
    void rejectsBuyingOwnProduct() {
        Student buyer = student(2L, 100);
        Product product = product(8L, 2L, ProductStatus.ON_SALE);
        when(permissionService.requireOrderRights(buyerUser)).thenReturn(buyer);
        when(productMapper.selectById(8L)).thenReturn(product);

        BizException ex = assertThrows(BizException.class, () -> service.create(buyerUser, 8L));
        assertEquals("不能购买自己发布的商品", ex.getMessage());
        verify(productMapper, never()).update(any(), any());
    }

    @Test
    void rejectsUnavailableProduct() {
        Student buyer = student(2L, 100);
        when(permissionService.requireOrderRights(buyerUser)).thenReturn(buyer);
        when(productMapper.selectById(8L)).thenReturn(product(8L, 3L, ProductStatus.OFF_SHELF));

        BizException ex = assertThrows(BizException.class, () -> service.create(buyerUser, 8L));
        assertEquals("该商品不可购买", ex.getMessage());
        verify(orderMapper, never()).insert(any(com.campus.trade.entity.TradeOrder.class));
    }

    @Test
    void returnsExistingOrderForRepeatedSoldRequest() {
        Student buyer = student(2L, 100);
        Product product = product(8L, 3L, ProductStatus.SOLD);
        when(permissionService.requireOrderRights(buyerUser)).thenReturn(buyer);
        when(productMapper.selectById(8L)).thenReturn(product);
        var existing = new com.campus.trade.entity.TradeOrder(); existing.setId(22L);        when(orderMapper.selectOne(any(Wrapper.class))).thenReturn(existing);
        doReturn(null).when(service).detail(any(), eq(22L));

        assertNull(service.create(buyerUser, 8L));
        verify(productMapper, never()).update(any(), any());
        verify(orderMapper, never()).insert(any(com.campus.trade.entity.TradeOrder.class));
    }

    private Student student(Long id, int score) { Student s = new Student(); s.setId(id); s.setCreditScore(score); return s; }
    private Product product(Long id, Long sellerId, String status) {
        Product p = new Product(); p.setId(id); p.setSellerId(sellerId); p.setStatus(status); p.setPriceCents(1250); p.setTitle("教材"); return p;
    }

    /* ===================== UC-31 撤销：BUG-001 / 024 / 025 / 026 回归 ===================== */

    private final LocalDateTime now = LocalDateTime.of(2026, 11, 27, 3, 0);
    private final AuthUser sellerUser = new AuthUser("student", 3L, "student");

    private TradeOrder order(Long id, Long buyerId, Long sellerId, String status) {
        TradeOrder o = new TradeOrder();
        o.setId(id); o.setProductId(8L); o.setBuyerId(buyerId); o.setSellerId(sellerId);
        o.setAmountCents(1250); o.setStatus(status); o.setCreatedAt(now.minusDays(1));
        return o;
    }

    /** 撤销入口的共同前置：已认证学生、可撤销的成交与「已售出」商品、无评价 */
    private void givenCancellableOrder(TradeOrder o, Student actor) {
        lenient().when(permissionService.requireCertifiedStudent(any())).thenReturn(actor);
        lenient().when(orderMapper.selectForUpdate(o.getId())).thenReturn(o);
        lenient().when(reviewMapper.selectCount(any(Wrapper.class))).thenReturn(0L);
        lenient().when(productMapper.selectById(8L)).thenReturn(product(8L, o.getSellerId(), ProductStatus.SOLD));
        lenient().when(timeProvider.now()).thenReturn(now);
        lenient().when(favoriteMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        lenient().doReturn(null).when(service).detail(any(), eq(o.getId()));
    }

    @Test
    void cancelReadsOrderWithRowLock() {
        // BUG-026 的修法前提：撤销必须在事务内加行锁读订单，否则两个并发请求各读一次快照。
        TradeOrder o = order(31L, 2L, 3L, OrderStatus.VALID);
        givenCancellableOrder(o, student(2L, 100));
        when(orderMapper.update(any(), any())).thenReturn(1);

        service.cancel(buyerUser, 31L, "买家不想要了");

        verify(orderMapper).selectForUpdate(31L);
        verify(orderMapper, never()).selectById(31L);
    }

    @Test
    void cancelRequestWritesRequesterAndNotifiesPeer() {
        TradeOrder o = order(31L, 2L, 3L, OrderStatus.VALID);
        givenCancellableOrder(o, student(2L, 100));
        when(orderMapper.update(any(), any())).thenReturn(1);

        service.cancel(buyerUser, 31L, "买家不想要了");

        // 申请分支只登记申请三元组，不改成交状态、不动商品
        verify(orderMapper, never()).insert(any(TradeOrder.class));
        verify(productMapper, never()).update(any(), any());
        verify(notificationService).notifyStudent(eq(3L), any(), eq("收到撤销订单审批申请"),
                contains("买家不想要了"), eq("order"), eq(31L), eq(8L), eq(2L));
        // 审计动作名固定为 order.cancel（SRS §5.5 第 5 条），不得自造 order.cancel.request
        verify(auditService).allowed(any(), anyString(), eq("order.cancel"), eq("order"), eq(31L), anyString());
    }

    @Test
    void approvalCancelsOrderWithoutWritingJudgementColumns() {
        // D-07：撤销成交即终结，不再做责任判定。审批生效的 UPDATE 不得触碰 cancel_judgement / judgement_at。
        // 旧实现（D-07 前）在此把「已免责」与判定时间两列写进 SET 子句，下面两条断言在旧实现下必红。
        TradeOrder o = order(31L, 2L, 3L, OrderStatus.VALID);
        o.setCancelRequesterId(2L);
        o.setCancelRequestReason("买家不想要了");
        o.setCancelRequestedAt(now.minusHours(1));
        givenCancellableOrder(o, student(3L, 100));
        when(orderMapper.update(any(), any())).thenReturn(1);
        when(productMapper.update(any(), any())).thenReturn(1);

        // 同意走独立端点 OP-31-2，不再由「申请」端点推断
        service.approve(sellerUser, 31L);

        ArgumentCaptor<Wrapper<TradeOrder>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(orderMapper).update(isNull(), captor.capture());
        String sql = ((LambdaUpdateWrapper<TradeOrder>) captor.getValue()).getSqlSet();
        // 正向锚点：审批确实落终态，避免「实现什么都不做」也能通过
        assertTrue(sql.contains("status"), "审批通过必须落终态：" + sql);
        assertTrue(updateWritesValue(captor.getValue(), OrderStatus.CANCELLED),
                "审批通过即置「已撤销」：" + sql);
        // D-07 新契约：撤销即终结，不再做责任判定 —— 两个判定列一律不得出现在 SET 子句
        assertFalse(sql.contains("cancel_judgement"), "撤销即终结，审批不得写责任判定列：" + sql);
        assertFalse(sql.contains("judgement_at"), "撤销即终结，审批不得写判定时间列：" + sql);
        verify(productMapper).update(any(), any());
        // 申请人收到「双方已同意」，审批人（本次操作者）收到「撤销已生效」
        verify(notificationService).notifyStudent(eq(2L), any(), eq("双方已同意撤销成交"), anyString(),
                eq("order"), eq(31L), eq(8L), eq(3L));
        verify(notificationService).notifyStudent(eq(3L), any(), eq("撤销已生效"), anyString(),
                eq("order"), eq(31L), eq(8L), eq(2L));
    }

    @Test
    void requesterCannotApproveOwnRequest() {
        TradeOrder o = order(31L, 2L, 3L, OrderStatus.VALID);
        o.setCancelRequesterId(2L);
        givenCancellableOrder(o, student(2L, 100));

        BizException ex = assertThrows(BizException.class, () -> service.cancel(buyerUser, 31L, "买家不想要了"));
        // B+ 口径：申请人再点「撤销成交」不是「再申请」，而是提示改走「撤回」或等对方处理
        assertEquals("撤销申请已提交，须等待对方同意或拒绝；如需取消请先撤回申请", ex.getMessage());
        assertEquals(ErrorCode.CONFLICT, ex.getErrorCode(), "重复提交属状态冲突，应返回 409");
        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    void cancellationLostRaceTellsUserPeerActed() {
        // BUG-026：加锁后仍可能被对方抢先处理 → 失败提示必须说明「对方已处理」，不能只说「刷新重试」。
        TradeOrder o = order(31L, 2L, 3L, OrderStatus.VALID);
        givenCancellableOrder(o, student(2L, 100));
        when(orderMapper.update(any(), any())).thenReturn(0);

        BizException ex = assertThrows(BizException.class, () -> service.cancel(buyerUser, 31L, "买家不想要了"));
        assertTrue(ex.getMessage().contains("对方已提交撤销申请"), ex.getMessage());
        assertEquals(ErrorCode.CONFLICT, ex.getErrorCode(), "失败方应拿 409 而不是 200/500");
        verify(notificationService, never()).notifyStudent(anyLong(), any(), anyString(), anyString(),
                any(), any(), any(), any());
    }

    @Test
    void pendingRequestIsVisibleToPeerAndOwnerIsNotOfferedCancel() {
        // BUG-025：审批人要能从详情看到「谁/为什么/何时」并知道这是待自己审批。
        TradeOrder o = order(31L, 2L, 3L, OrderStatus.VALID);
        o.setCancelRequesterId(2L);
        o.setCancelRequestReason("约不上时间");
        o.setCancelRequestedAt(now.minusHours(2));
        when(orderMapper.selectById(31L)).thenReturn(o);
        when(productMapper.selectById(8L)).thenReturn(product(8L, 3L, ProductStatus.SOLD));
        when(studentMapper.selectById(2L)).thenReturn(student(2L, 100));
        when(studentMapper.selectById(3L)).thenReturn(student(3L, 100));
        when(reviewMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(timeProvider.now()).thenReturn(now);

        Views.OrderVo peerView = service.detail(sellerUser, 31L);
        assertEquals(2L, peerView.cancelRequesterId());
        assertEquals("约不上时间", peerView.cancelRequestReason());
        assertNotNull(peerView.cancelRequestedAt());
        assertEquals("PEER", peerView.cancelRequestRole());
        // B+ 口径：审批人看到的不是「撤销成交」，而是专门的「同意 / 拒绝」入口
        assertFalse(peerView.canCancel(), "有待批申请时不得再显示「撤销成交」，否则语义混成发起");
        assertTrue(peerView.canApproveRequest(), "审批人应能同意对方申请");

        Views.OrderVo ownView = service.detail(buyerUser, 31L);
        assertEquals("ME", ownView.cancelRequestRole());
        assertFalse(ownView.canCancel(), "申请人不能重复提交");
        assertTrue(ownView.canWithdrawRequest(), "申请人应能撤回自己的申请");
        assertFalse(ownView.canApproveRequest(), "申请人不能审批自己的申请");
    }

    @Test
    void noRequestMeansNeutralRoleAndNoTriplet() {
        TradeOrder o = order(31L, 2L, 3L, OrderStatus.VALID);
        when(orderMapper.selectById(31L)).thenReturn(o);
        when(productMapper.selectById(8L)).thenReturn(product(8L, 3L, ProductStatus.SOLD));
        when(studentMapper.selectById(2L)).thenReturn(student(2L, 100));
        when(studentMapper.selectById(3L)).thenReturn(student(3L, 100));
        when(reviewMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(timeProvider.now()).thenReturn(now);

        Views.OrderVo vo = service.detail(sellerUser, 31L);
        assertEquals("NONE", vo.cancelRequestRole());
        assertNull(vo.cancelRequesterId());
        assertNull(vo.cancelRequestReason());
        assertNull(vo.cancelRequestedAt());
        assertTrue(vo.canCancel());
        assertFalse(vo.canApproveRequest());
        assertFalse(vo.canWithdrawRequest());
        assertFalse(vo.adminReviewPending());
    }

    /* ===================== B+ 追加：拒绝 / 撤回 / 管理员审批 / 不扣分 ===================== */

    private TradeOrder orderWithPendingRequest(Long orderId, Long requesterId) {
        TradeOrder o = order(orderId, 2L, 3L, OrderStatus.VALID);
        o.setCancelRequesterId(requesterId);
        o.setCancelRequestReason("约不上时间");
        o.setCancelRequestedAt(now.minusHours(2));
        return o;
    }

    /** 已升级为管理员裁定的申请：升级后双方只读，只有管理员能落终态 */
    private TradeOrder orderWithEscalatedRequest(Long orderId, Long requesterId) {
        TradeOrder o = orderWithPendingRequest(orderId, requesterId);
        o.setCancelAdminReviewAt(now.minusHours(1));
        return o;
    }

    /**
     * lambdaUpdate 的取值在 SQL 文本里是 MPGENVAL 占位符：
     * 判「写了哪些列」看 getSqlSet，判「写了什么值」看参数表。
     */
    private String updateColumns(Wrapper<TradeOrder> wrapper) {
        return ((LambdaUpdateWrapper<TradeOrder>) wrapper).getSqlSet();
    }

    private boolean updateWritesValue(Wrapper<TradeOrder> wrapper, Object value) {
        return ((LambdaUpdateWrapper<TradeOrder>) wrapper).getParamNameValuePairs().containsValue(value);
    }

    @Test
    void rejectKeepsOrderAndProductUnchangedAndNotifiesRequester() {
        // UC-31 辅事件流 A：拒绝时成交仍「有效」、商品仍「已售出」，不扣分、不写撤销列
        TradeOrder o = orderWithPendingRequest(31L, 2L);
        givenCancellableOrder(o, student(3L, 100));
        when(orderMapper.update(any(), any())).thenReturn(1);

        service.reject(sellerUser, 31L, "已经约好明天取货");

        ArgumentCaptor<Wrapper<TradeOrder>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(orderMapper).update(isNull(), captor.capture());
        String sql = updateColumns(captor.getValue());
        assertTrue(sql.contains("cancel_requester_id"), "拒绝即清空申请三元组：" + sql);
        assertFalse(sql.contains("status"), "拒绝不得改动成交状态：" + sql);
        assertFalse(sql.contains("cancel_judgement"), "拒绝不得产生判定记录：" + sql);
        verify(productMapper, never()).update(any(), any());
        verify(creditService, never()).apply(anyLong(), anyInt(), anyString(), anyString(), anyString(), anyLong());
        verify(notificationService).notifyStudent(eq(2L), any(), eq("撤销申请被拒绝"),
                contains("已经约好明天取货"), eq("order"), eq(31L), eq(8L), eq(3L));
        verify(auditService).allowed(any(), anyString(), eq("order.cancel.reject"), eq("order"), eq(31L), anyString());
    }

    @Test
    void requesterCannotRejectOwnRequest() {
        TradeOrder o = orderWithPendingRequest(31L, 2L);
        givenCancellableOrder(o, student(2L, 100));

        BizException ex = assertThrows(BizException.class, () -> service.reject(buyerUser, 31L, "算了"));
        assertEquals(ErrorCode.FORBIDDEN, ex.getErrorCode());
        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    void rejectWithoutPendingRequestIsRejected() {
        TradeOrder o = order(31L, 2L, 3L, OrderStatus.VALID);
        givenCancellableOrder(o, student(3L, 100));

        BizException ex = assertThrows(BizException.class, () -> service.reject(sellerUser, 31L, ""));
        assertTrue(ex.getMessage().contains("没有待处理的撤销申请"), ex.getMessage());
        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    void withdrawOnlyByRequesterAndKeepsOrderValid() {
        TradeOrder o = orderWithPendingRequest(31L, 2L);
        givenCancellableOrder(o, student(2L, 100));
        when(orderMapper.update(any(), any())).thenReturn(1);

        service.withdrawRequest(buyerUser, 31L);

        ArgumentCaptor<Wrapper<TradeOrder>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(orderMapper).update(isNull(), captor.capture());
        String sql = ((LambdaUpdateWrapper<TradeOrder>) captor.getValue()).getSqlSet();
        assertFalse(sql.contains("cancel_judgement"), "撤回不得产生判定记录：" + sql);
        verify(productMapper, never()).update(any(), any());
        verify(notificationService).notifyStudent(eq(3L), any(), eq("对方撤回了撤销申请"), anyString(),
                eq("order"), eq(31L), eq(8L), eq(2L));
        verify(auditService).allowed(any(), anyString(), eq("order.cancel.withdraw"), eq("order"), eq(31L), anyString());
    }

    @Test
    void peerCannotWithdrawSomeoneElsesRequest() {
        TradeOrder o = orderWithPendingRequest(31L, 2L);
        givenCancellableOrder(o, student(3L, 100));

        BizException ex = assertThrows(BizException.class, () -> service.withdrawRequest(sellerUser, 31L));
        assertEquals(ErrorCode.FORBIDDEN, ex.getErrorCode());
        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    void adminApproveCancelsOrderAndRecordsApprover() {
        TradeOrder o = orderWithEscalatedRequest(31L, 2L);
        when(permissionService.currentAdmin(any())).thenReturn(new com.campus.trade.entity.Admin());
        when(orderMapper.selectForUpdate(31L)).thenReturn(o);
        when(orderMapper.update(any(), any())).thenReturn(1);
        when(productMapper.selectById(8L)).thenReturn(product(8L, 3L, ProductStatus.SOLD));
        when(studentMapper.selectById(3L)).thenReturn(student(3L, 100));
        when(timeProvider.now()).thenReturn(now);
        doReturn(null).when(service).detail(any(), eq(31L));

        service.adminReview(adminUser, 31L, true, "已核对私信，同意撤销");

        ArgumentCaptor<Wrapper<TradeOrder>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(orderMapper).update(isNull(), captor.capture());
        String sql = updateColumns(captor.getValue());
        assertTrue(updateWritesValue(captor.getValue(), OrderStatus.CANCELLED), "审批通过即置「已撤销」：" + sql);
        // D-07：管理员批准撤销同样只终结成交、不写任何责任判定列（旧实现在此写 judgement_at，本断言必红）
        assertFalse(sql.contains("judgement_at"), "撤销即终结，管理员审批不得写判定时间列：" + sql);
        assertFalse(sql.contains("cancel_judgement"), "撤销即终结，管理员审批不得写责任判定列：" + sql);
        verify(creditService, never()).apply(anyLong(), anyInt(), anyString(), anyString(), anyString(), anyLong());
        verify(auditService).allowed(any(), anyString(), eq("order.cancel.adminApprove"), eq("order"), eq(31L),
                contains("note=已核对私信"));
    }

    @Test
    void adminRejectKeepsOrderAndNotifiesBothSides() {
        TradeOrder o = orderWithEscalatedRequest(31L, 2L);
        when(permissionService.currentAdmin(any())).thenReturn(new com.campus.trade.entity.Admin());
        when(orderMapper.selectForUpdate(31L)).thenReturn(o);
        when(orderMapper.update(any(), any())).thenReturn(1);
        when(productMapper.selectById(8L)).thenReturn(product(8L, 3L, ProductStatus.SOLD));
        when(timeProvider.now()).thenReturn(now);
        doReturn(null).when(service).detail(any(), eq(31L));

        service.adminReview(adminUser, 31L, false, "证据不足");

        ArgumentCaptor<Wrapper<TradeOrder>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(orderMapper).update(isNull(), captor.capture());
        String sql = updateColumns(captor.getValue());
        assertFalse(sql.contains("status"), "驳回不得改动成交状态：" + sql);
        verify(productMapper, never()).update(any(), any());
        verify(notificationService).notifyStudent(eq(2L), any(), eq("管理员驳回了撤销申请"), anyString(),
                eq("order"), eq(31L), eq(8L), isNull());
        verify(notificationService).notifyStudent(eq(3L), any(), eq("管理员驳回了撤销申请"), anyString(),
                eq("order"), eq(31L), eq(8L), isNull());
    }

    @Test
    void studentCannotUseAdminReview() {
        when(permissionService.currentAdmin(any()))
                .thenThrow(BizException.permission("仅管理员可执行该操作"));

        BizException ex = assertThrows(BizException.class, () -> service.adminReview(sellerUser, 31L, true, null));
        assertEquals(ErrorCode.FORBIDDEN, ex.getErrorCode());
        verify(orderMapper, never()).selectForUpdate(anyLong());
    }

    @Test
    void approvedCancellationNeverTouchesCredit() {
        // D-07 的核心断言：撤销成立即终结、不再判定责任，执行路径中不得出现任何信用分扣减调用
        TradeOrder o = orderWithPendingRequest(31L, 2L);
        givenCancellableOrder(o, student(3L, 100));
        when(orderMapper.update(any(), any())).thenReturn(1);
        when(productMapper.update(any(), any())).thenReturn(1);

        service.approve(sellerUser, 31L);

        verify(creditService, never()).apply(anyLong(), anyInt(), anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void adminSeesPendingRequestOnDetail() {
        TradeOrder o = orderWithPendingRequest(31L, 2L);
        when(orderMapper.selectById(31L)).thenReturn(o);
        when(productMapper.selectById(8L)).thenReturn(product(8L, 3L, ProductStatus.SOLD));
        when(studentMapper.selectById(2L)).thenReturn(student(2L, 100));
        when(studentMapper.selectById(3L)).thenReturn(student(3L, 100));
        when(reviewMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(timeProvider.now()).thenReturn(now);

        Views.OrderVo vo = service.detail(adminUser, 31L);
        assertEquals("ADMIN_PENDING", vo.cancelRequestRole());
        // OP-31-7：未升级的申请不进管理员待办（adminReviewPending 只对已升级申请为真）
        assertFalse(vo.adminReviewPending(), "未升级的申请不得进管理员待办");
        assertEquals("PENDING_PEER", vo.cancelRequestStatus(), "未升级时状态仍是待对方同意");
        assertFalse(vo.canApproveRequest(), "管理员不代当事人点同意，只走审批接口");
        assertFalse(vo.canCancel());
    }

    /* ================= 本轮返工：契约、只读、意见必填、超时、并发语义 ================= */

    @Test
    void cancelEndpointNeverApprovesEvenWhenRequestExists() {
        // K2/K3 的根因断言：同意必须是独立操作，申请端点不得按「有无在途申请」推断意图。
        TradeOrder o = orderWithPendingRequest(31L, 2L);
        givenCancellableOrder(o, student(3L, 100));

        BizException ex = assertThrows(BizException.class, () -> service.cancel(sellerUser, 31L, "约不上时间"));
        assertEquals(ErrorCode.CONFLICT, ex.getErrorCode(), "被申请方调申请端点必须是 409，而不是变成同意");
        assertTrue(ex.getMessage().contains("同意撤销"), "提示要引导用户改用「同意撤销」：" + ex.getMessage());
        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    void approveWithoutPendingRequestIsStateRejectedAndCreatesNothing() {
        // 撤回/拒绝先成功后，后到的同意必须是 3001，不得回填申请或新建申请（§5.5 并发表）
        TradeOrder o = order(31L, 2L, 3L, OrderStatus.VALID);
        givenCancellableOrder(o, student(3L, 100));

        BizException ex = assertThrows(BizException.class, () -> service.approve(sellerUser, 31L));
        assertEquals(ErrorCode.STATE_REJECTED, ex.getErrorCode());
        verify(orderMapper, never()).update(any(), any());
        verify(orderMapper, never()).insert(any(TradeOrder.class));
    }

    @Test
    void escalatedRequestIsReadOnlyForBothParties() {
        // AC-31-07 / BR-21 ④：升级后同意、拒绝、撤回一律 3001，状态保持待管理员审批
        TradeOrder approveAttempt = orderWithEscalatedRequest(31L, 2L);
        givenCancellableOrder(approveAttempt, student(3L, 100));
        BizException onApprove = assertThrows(BizException.class, () -> service.approve(sellerUser, 31L));
        assertEquals(ErrorCode.STATE_REJECTED, onApprove.getErrorCode());

        TradeOrder rejectAttempt = orderWithEscalatedRequest(32L, 2L);
        givenCancellableOrder(rejectAttempt, student(3L, 100));
        BizException onReject = assertThrows(BizException.class, () -> service.reject(sellerUser, 32L, "不同意"));
        assertEquals(ErrorCode.STATE_REJECTED, onReject.getErrorCode());

        TradeOrder withdrawAttempt = orderWithEscalatedRequest(33L, 2L);
        givenCancellableOrder(withdrawAttempt, student(2L, 100));
        BizException onWithdraw = assertThrows(BizException.class, () -> service.withdrawRequest(buyerUser, 33L));
        assertEquals(ErrorCode.STATE_REJECTED, onWithdraw.getErrorCode());

        TradeOrder cancelAttempt = orderWithEscalatedRequest(34L, 2L);
        givenCancellableOrder(cancelAttempt, student(3L, 100));
        BizException onCancel = assertThrows(BizException.class, () -> service.cancel(sellerUser, 34L, "约不上时间"));
        assertEquals(ErrorCode.CONFLICT, onCancel.getErrorCode(), "升级后再提交申请仍是 409");

        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    void requestAdminReviewWritesEscalationAndMakesBothSidesReadOnly() {
        TradeOrder o = orderWithPendingRequest(31L, 2L);
        givenCancellableOrder(o, student(3L, 100));
        when(orderMapper.update(any(), any())).thenReturn(1);

        service.requestAdminReview(sellerUser, 31L);

        ArgumentCaptor<Wrapper<TradeOrder>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(orderMapper).update(isNull(), captor.capture());
        String sql = updateColumns(captor.getValue());
        assertTrue(sql.contains("cancel_admin_review_at"), "升级必须落库，否则只写审计、接口无法区分：" + sql);
        assertFalse(sql.contains("status"), "升级不得改动成交状态：" + sql);
        verify(notificationService).notifyAllAdmins(any(), eq("有当事人请求介入撤销审批"), anyString(),
                eq("order"), eq(31L));
        verify(auditService).allowed(any(), anyString(), eq("order.cancel.requestAdmin"), eq("order"), eq(31L),
                contains("requesterId=2"));
        // 升级后双方各一条「已转管理员审批」
        verify(notificationService).notifyStudent(eq(2L), any(), eq("撤销申请已转管理员审批"), anyString(),
                eq("order"), eq(31L), eq(8L), isNull());
        verify(notificationService).notifyStudent(eq(3L), any(), eq("撤销申请已转管理员审批"), anyString(),
                eq("order"), eq(31L), eq(8L), isNull());
    }

    @Test
    void adminCannotReviewRequestThatWasNotEscalated() {
        // §5.2 / OP-31-6：管理员只受理 PENDING_ADMIN 的申请
        TradeOrder o = orderWithPendingRequest(31L, 2L);
        when(permissionService.currentAdmin(any())).thenReturn(new com.campus.trade.entity.Admin());
        when(orderMapper.selectForUpdate(31L)).thenReturn(o);

        BizException ex = assertThrows(BizException.class,
                () -> service.adminReview(adminUser, 31L, true, "已核实"));
        assertEquals(ErrorCode.STATE_REJECTED, ex.getErrorCode());
        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    void adminNoteIsMandatory() {
        // AC-31-10：缺省 / 纯空白的审批意见一律 2001，且不落终态
        for (String note : new String[]{null, "", "   "}) {
            TradeOrder o = orderWithEscalatedRequest(31L, 2L);
            when(permissionService.currentAdmin(any())).thenReturn(new com.campus.trade.entity.Admin());
            when(orderMapper.selectForUpdate(31L)).thenReturn(o);

            BizException ex = assertThrows(BizException.class, () -> service.adminReview(adminUser, 31L, true, note),
                    "note=[" + note + "] 应被拒");
            assertEquals(ErrorCode.VALIDATION_FAILED, ex.getErrorCode());
            verify(orderMapper, never()).update(any(), any());
            reset(orderMapper);
        }
    }

    @Test
    void viewExposesCancelRequestStatusAndTimeout() {
        // §6.4.2：cancelRequestStatus 四值恒有；PENDING_ADMIN 必须与 PENDING_PEER 可区分
        TradeOrder pending = orderWithPendingRequest(31L, 2L);
        when(orderMapper.selectById(31L)).thenReturn(pending);
        when(productMapper.selectById(8L)).thenReturn(product(8L, 3L, ProductStatus.SOLD));
        when(studentMapper.selectById(2L)).thenReturn(student(2L, 100));
        when(studentMapper.selectById(3L)).thenReturn(student(3L, 100));
        when(reviewMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(timeProvider.now()).thenReturn(now);

        Views.OrderVo peer = service.detail(sellerUser, 31L);
        assertEquals("PENDING_PEER", peer.cancelRequestStatus());
        assertTrue(peer.canApproveRequest());
        assertTrue(peer.canRejectRequest(), "§6.4.2 要求 canRejectRequest 与 canApproveRequest 同源");

        TradeOrder escalated = orderWithEscalatedRequest(32L, 2L);
        when(orderMapper.selectById(32L)).thenReturn(escalated);
        Views.OrderVo readonly = service.detail(sellerUser, 32L);
        assertEquals("PENDING_ADMIN", readonly.cancelRequestStatus());
        assertFalse(readonly.canApproveRequest(), "升级后对方不得再同意");
        assertFalse(readonly.canRejectRequest(), "升级后对方不得再拒绝");
        assertFalse(readonly.canWithdrawRequest(), "升级后申请人不得撤回");
        assertFalse(readonly.canRequestAdminReview(), "已在审批中不得重复升级");

        TradeOrder none = order(33L, 2L, 3L, OrderStatus.VALID);
        when(orderMapper.selectById(33L)).thenReturn(none);
        assertEquals("NONE", service.detail(sellerUser, 33L).cancelRequestStatus());

        TradeOrder cancelled = order(34L, 2L, 3L, OrderStatus.CANCELLED);
        cancelled.setCancelInitiatorId(2L);
        when(orderMapper.selectById(34L)).thenReturn(cancelled);
        assertEquals("APPROVED", service.detail(sellerUser, 34L).cancelRequestStatus());
    }

    @Test
    void viewFlagsCancelTimeoutAfter168Hours() {
        TradeOrder o = orderWithPendingRequest(31L, 2L);
        o.setCancelRequestedAt(now.minusHours(169));
        when(orderMapper.selectById(31L)).thenReturn(o);
        when(productMapper.selectById(8L)).thenReturn(product(8L, 3L, ProductStatus.SOLD));
        when(studentMapper.selectById(2L)).thenReturn(student(2L, 100));
        when(studentMapper.selectById(3L)).thenReturn(student(3L, 100));
        when(reviewMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(timeProvider.now()).thenReturn(now);

        assertTrue(service.detail(sellerUser, 31L).cancelTimeout(), "满 168 小时应置 cancelTimeout=true");

        o.setCancelRequestedAt(now.minusHours(167));
        assertFalse(service.detail(sellerUser, 31L).cancelTimeout(), "167 小时不得提前置真");
    }
}





