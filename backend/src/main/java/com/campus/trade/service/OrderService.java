package com.campus.trade.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.campus.trade.audit.AuditService;
import com.campus.trade.common.BizException;
import com.campus.trade.config.AppProperties;
import com.campus.trade.constant.*;
import com.campus.trade.entity.*;
import com.campus.trade.mapper.*;
import com.campus.trade.security.AuthUser;
import com.campus.trade.util.TimeProvider;
import com.campus.trade.vo.Views;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

/**
 * 订单（成交记录）：UC-10 下单成交、UC-16 我的订单、UC-31 撤销成交。
 * 本版订单**没有状态机**，只有「成交状态」与「撤销免责判定」两个标记（SRS §7.1）。
 * 事务与幂等：BR-06（下单即成交、同商品最多一条有效成交）、BR-21（双方审批撤销，平台记录撤销事实）。
 */
@Service
@RequiredArgsConstructor
public class OrderService {

    public static final Set<String> CANCEL_REASONS =
            Set.of("买家不想要了", "卖家不卖了", "货物与描述不符", "约不上时间", "其他");

    private final TradeOrderMapper orderMapper;
    private final ProductMapper productMapper;
    private final ReviewMapper reviewMapper;
    private final StudentMapper studentMapper;
    private final FavoriteMapper favoriteMapper;
    private final PermissionService permissionService;
    private final NotificationService notificationService;
    private final CreditService creditService;
    private final AuditService auditService;
    private final TimeProvider timeProvider;
    private final AppProperties props;

    /* ------------------------------------------------------ UC-10 / ST-05 */
    @Transactional
    public Views.OrderVo create(AuthUser user, Long productId) {
        Student buyer = permissionService.requireOrderRights(user);

        Product product = productMapper.selectById(productId);
        if (product == null || product.getDeletedAt() != null) {
            throw BizException.notFound("该商品已不存在");
        }
        if (product.getSellerId().equals(buyer.getId())) {
            throw BizException.state("不能购买自己发布的商品");
        }
        if (ProductStatus.SOLD.equals(product.getStatus())) {
            // 重复提交同一购买请求 → 返回同一订单，不重复成交（UC-10 辅事件流 F）
            TradeOrder mine = orderMapper.selectOne(Wrappers.<TradeOrder>lambdaQuery()
                    .eq(TradeOrder::getProductId, productId)
                    .eq(TradeOrder::getBuyerId, buyer.getId())
                    .eq(TradeOrder::getStatus, OrderStatus.VALID));
            if (mine != null) {
                return detail(user, mine.getId());
            }
            throw BizException.state("该商品已售出");
        }
        if (!ProductStatus.ON_SALE.equals(product.getStatus())) {
            throw BizException.state("该商品不可购买");
        }
        long activeOrders = orderMapper.selectCount(Wrappers.<TradeOrder>lambdaQuery()
                .eq(TradeOrder::getBuyerId, buyer.getId())
                .eq(TradeOrder::getStatus, OrderStatus.VALID));
        if (activeOrders >= props.getLimits().getMaxActiveOrdersPerStudent()) {
            throw BizException.state("个人有效订单数已达到上限（"
                    + props.getLimits().getMaxActiveOrdersPerStudent() + " 笔）");
        }

        // 原子切换：条件更新 + 唯一索引（uk_order_one_valid）双重保证并发只有一笔成功
        int changed = productMapper.update(null, Wrappers.<Product>lambdaUpdate()
                .eq(Product::getId, productId)
                .eq(Product::getStatus, ProductStatus.ON_SALE)
                .isNull(Product::getDeletedAt)
                .set(Product::getStatus, ProductStatus.SOLD)
                .set(Product::getUpdatedAt, timeProvider.now()));
        if (changed == 0) {
            throw BizException.state("该商品已售出");
        }

        TradeOrder order = new TradeOrder();
        order.setProductId(productId);
        order.setBuyerId(buyer.getId());
        order.setSellerId(product.getSellerId());
        order.setAmountCents(product.getPriceCents());
        order.setStatus(OrderStatus.VALID);
        order.setCreatedAt(timeProvider.now());
        order.setDeliveryDeadline(timeProvider.now().plusHours(props.getDeadlines().getDeliveryWindowHours()));
        order.setUpdatedAt(timeProvider.now());
        orderMapper.insert(order);

        String amount = BigDecimal.valueOf(product.getPriceCents(), 2).toPlainString();
        notificationService.notifyStudent(buyer.getId(), NotifyType.DEAL, "下单成功，交易已成交",
                "你已买下《" + product.getTitle() + "》，成交金额 " + amount
                        + " 元。平台不展示对方手机号，请在站内私信中与卖家约定取货时间与地点。",
                "order", order.getId(), productId, product.getSellerId());
        notificationService.notifyStudent(product.getSellerId(), NotifyType.DEAL, "你的商品已成交",
                "《" + product.getTitle() + "》已被买家下单成交，成交金额 " + amount
                        + " 元。请在站内私信中与买家约定取货时间与地点。",
                "order", order.getId(), productId, buyer.getId());
        auditService.allowed(user, roleOf(buyer), "order.create", "order", order.getId(),
                "productId=" + productId + ", amount=" + amount);

        return detail(user, order.getId());
    }

    /* ------------------------------------------------------ UC-16 我的订单 */
    public List<Views.OrderVo> myOrders(AuthUser user, String role) {
        Student me = permissionService.currentStudent(user);
        var wrapper = Wrappers.<TradeOrder>lambdaQuery().orderByDesc(TradeOrder::getCreatedAt);
        if ("buyer".equals(role)) {
            wrapper.eq(TradeOrder::getBuyerId, me.getId());
        } else if ("seller".equals(role)) {
            wrapper.eq(TradeOrder::getSellerId, me.getId());
        } else {
            wrapper.and(w -> w.eq(TradeOrder::getBuyerId, me.getId()).or().eq(TradeOrder::getSellerId, me.getId()));
        }
        return orderMapper.selectList(wrapper).stream().map(o -> toVo(o, user)).toList();
    }

    public Views.OrderVo detail(AuthUser user, Long orderId) {
        TradeOrder order = orderMapper.selectById(orderId);
        if (order == null) {
            throw BizException.notFound("成交记录不存在");
        }
        if (user == null) {
            throw BizException.of(com.campus.trade.common.ErrorCode.UNAUTHORIZED, "请先登录");
        }
        boolean buyer = user.isStudent() && user.subjectId().equals(order.getBuyerId());
        boolean seller = user.isStudent() && user.subjectId().equals(order.getSellerId());
        if (!buyer && !seller && !user.isAdmin()) {
            throw BizException.permission("仅成交双方可查看该成交记录");
        }
        return toVo(order, user);
    }

    /* ------------------------------------------------------ UC-31 / 成交撤销状态转换 */

    /**
     * 提交撤销申请（UC-31 主事件流 1～3）。
     *
     * <p>申请只登记三元组，**不改变成交状态与商品状态**；生效必须等对方同意或管理员审批（BR-21）。
     * 同一成交同时只允许一条待处理申请（辅事件流 E）。
     *
     * <p><b>本方法只做「提交申请」这一件事。</b>「同意」是独立操作（OP-31-2 {@link #approve}），
     * 不得由「有无在途申请」推断：否则撤回/拒绝与同意并发时，后到的同意会在申请已被清空后
     * 落到「无申请 → 建申请」分支，把被申请方变成新申请人（K2/K3 双 200 的根因）。
     */
    @Transactional
    public Views.OrderVo cancel(AuthUser user, Long orderId, String reason) {
        Student actor = permissionService.requireCertifiedStudent(user);
        String reasonV = reason == null ? "" : reason.trim();
        if (!CANCEL_REASONS.contains(reasonV)) {
            throw BizException.validate("撤销原因须取自固定选项");
        }

        // 行锁：撤销申请、同意、拒绝、撤回都要读「本笔成交有没有申请」再决定分支。
        // 不加锁时双方同时点击会各自读到「无申请」的快照，行为依赖调度顺序（BUG-026）。
        // 加锁后第二个事务排队等第一个提交，读到已写入的申请 → 3003，终态唯一。
        TradeOrder order = orderMapper.selectForUpdate(orderId);
        if (order == null) {
            throw BizException.notFound("成交记录不存在");
        }
        if (!actor.getId().equals(order.getBuyerId()) && !actor.getId().equals(order.getSellerId())) {
            throw BizException.permission("仅限本人参与的成交可撤销");
        }
        if (OrderStatus.CANCELLED.equals(order.getStatus())) {
            throw BizException.state("该成交已撤销");
        }
        boolean escalated = order.getCancelAdminReviewAt() != null;
        if (order.getCancelRequesterId() != null) {
            // 已有在途申请：任何人再调「申请」端点都不能改变状态（辅事件流 E、§5.5 并发表）。
            if (actor.getId().equals(order.getCancelRequesterId())) {
                throw BizException.conflict(escalated
                        ? "已转管理员审批，双方只读；如需结束请等待管理员裁定"
                        : "撤销申请已提交，须等待对方同意或拒绝；如需取消请先撤回申请");
            }
            throw BizException.conflict(escalated
                    ? "该成交的撤销申请已转管理员审批，双方只读，请等待管理员裁定"
                    : "该成交已有待处理申请，如同意请使用「同意撤销」");
        }
        long reviewCount = reviewMapper.selectCount(Wrappers.<Review>lambdaQuery()
                .eq(Review::getOrderId, orderId).isNull(Review::getDeletedAt));
        if (reviewCount > 0) {
            throw BizException.state("评价已提交，成交不可撤销");
        }
        Product product = productMapper.selectById(order.getProductId());
        if (product == null || !ProductStatus.SOLD.equals(product.getStatus())) {
            throw BizException.state("该成交对应商品当前不处于「已售出」，无法撤销");
        }

        LocalDateTime now = timeProvider.now();
        int requested = orderMapper.update(null, Wrappers.<TradeOrder>lambdaUpdate()
                .eq(TradeOrder::getId, orderId)
                .eq(TradeOrder::getStatus, OrderStatus.VALID)
                .isNull(TradeOrder::getCancelRequesterId)
                .set(TradeOrder::getCancelRequesterId, actor.getId())
                .set(TradeOrder::getCancelRequestReason, reasonV.length() > 200 ? reasonV.substring(0, 200) : reasonV)
                .set(TradeOrder::getCancelRequestedAt, now)
                .set(TradeOrder::getCancelAdminReviewAt, null)
                .set(TradeOrder::getUpdatedAt, now));
        // 行锁之后仍可能为 0：订单状态在本次事务开启前已被对方改成「已撤销」。
        // 提示必须说明「对方已处理」，否则失败方不知道下一步做什么（BUG-026 的提示要求）。
        if (requested == 0) {
            throw BizException.conflict("对方已提交撤销申请或成交已撤销，请刷新订单后按页面提示操作");
        }
        Long peerId = actor.getId().equals(order.getBuyerId()) ? order.getSellerId() : order.getBuyerId();
        notificationService.notifyStudent(peerId, NotifyType.DEAL, "收到撤销订单审批申请",
                "对方申请撤销《" + product.getTitle() + "》，原因：" + reasonV
                        + "。请在「我的订单」中打开这笔成交并选择「同意撤销」或「拒绝」。",
                "order", orderId, product.getId(), actor.getId());
        // 审计动作名固定为 order.cancel（申请提交），见 SRS §5.5 第 5 条
        auditService.allowed(user, roleOf(actor), "order.cancel", "order", orderId,
                "reason=" + reasonV);
        return detail(user, orderId);
    }

    /**
     * 对方同意（OP-31-2，独立端点 {@code POST /orders/{id}/cancel/approve}）。
     *
     * <p>审批通过即撤销成立并终结，**不做任何责任判定、不产生扣分记录、不改变信用分**；成交与商品在同一事务内翻转
     * （BR-21、ST-10／ST-11），任一步失败整体回滚。
     *
     * <p><b>没有在途申请就是 3001，绝不新建申请。</b>这正是 K2/K3 并发失败的修法：
     * 同意只表达「同意」，申请被撤回/拒绝后它的意图已不可能被满足。
     */
    @Transactional
    public Views.OrderVo approve(AuthUser user, Long orderId) {
        Student actor = permissionService.requireCertifiedStudent(user);
        TradeOrder order = orderMapper.selectForUpdate(orderId);
        if (order == null) {
            throw BizException.notFound("成交记录不存在");
        }
        if (!actor.getId().equals(order.getBuyerId()) && !actor.getId().equals(order.getSellerId())) {
            throw BizException.permission("仅限本人参与的成交可审批");
        }
        if (OrderStatus.CANCELLED.equals(order.getStatus())) {
            throw BizException.state("该成交已撤销，无需再次同意");
        }
        if (order.getCancelRequesterId() == null) {
            // 并发下申请可能刚被撤回、被拒绝或被管理员处理：终态唯一，后到者 3001。
            throw BizException.state("该撤销申请已被撤回或处理，请刷新订单后重试");
        }
        if (actor.getId().equals(order.getCancelRequesterId())) {
            throw BizException.permission("撤销申请人不能审批自己的申请");
        }
        if (order.getCancelAdminReviewAt() != null) {
            // 升级后双方只读：唯一出口是管理员裁定（BR-21 ④、AC-31-07）
            throw BizException.state("该撤销申请已转管理员审批，双方只读，请等待管理员裁定");
        }
        Product product = productMapper.selectById(order.getProductId());
        if (product == null) {
            throw BizException.notFound("商品已不存在");
        }
        LocalDateTime now = timeProvider.now();
        Long requesterId = order.getCancelRequesterId();
        int changed = orderMapper.update(null, Wrappers.<TradeOrder>lambdaUpdate()
                .eq(TradeOrder::getId, orderId)
                .eq(TradeOrder::getStatus, OrderStatus.VALID)
                .eq(TradeOrder::getCancelRequesterId, requesterId)
                .isNull(TradeOrder::getCancelAdminReviewAt)
                .set(TradeOrder::getStatus, OrderStatus.CANCELLED)
                .set(TradeOrder::getCancelInitiatorId, requesterId)
                .set(TradeOrder::getCancelReason, order.getCancelRequestReason())
                .set(TradeOrder::getCancelledAt, now)
                .set(TradeOrder::getCancelApproverId, actor.getId())
                .set(TradeOrder::getCancelApprovedAt, now)
                .set(TradeOrder::getCancelRequesterId, null)
                .set(TradeOrder::getCancelRequestReason, null)
                .set(TradeOrder::getCancelRequestedAt, null)
                .set(TradeOrder::getCancelAdminReviewAt, null)
                .set(TradeOrder::getUpdatedAt, now));
        // 并发下申请可能刚被对方撤回或被管理员处理：终态唯一，后到者拿 409 并说明原因（BUG-026）。
        if (changed == 0) {
            throw BizException.state("该撤销申请已被撤回或处理，请刷新订单后重试");
        }
        boolean backToOnSale = applyCancelledProduct(product, order.getSellerId(), now);
        notifyCancelled(order, product, actor.getId(), requesterId, backToOnSale);
        auditService.allowed(user, roleOf(actor), "order.cancel.approve", "order", orderId,
                "requesterId=" + requesterId + ", approverId=" + actor.getId()
                        + ", reason=" + order.getCancelRequestReason() + ", backToOnSale=" + backToOnSale);
        return detail(user, orderId);
    }

    /**
     * 对方拒绝（UC-31 辅事件流 A）：申请驳回，成交与商品状态不变、无扣分。
     */
    @Transactional
    public Views.OrderVo reject(AuthUser user, Long orderId, String reason) {
        Student actor = permissionService.requireCertifiedStudent(user);
        TradeOrder order = orderMapper.selectForUpdate(orderId);
        if (order == null) {
            throw BizException.notFound("成交记录不存在");
        }
        if (!actor.getId().equals(order.getBuyerId()) && !actor.getId().equals(order.getSellerId())) {
            throw BizException.permission("仅限本人参与的成交可审批");
        }
        if (OrderStatus.CANCELLED.equals(order.getStatus()) || order.getCancelRequesterId() == null) {
            throw BizException.state("当前没有待处理的撤销申请");
        }
        Long requesterId = order.getCancelRequesterId();
        if (actor.getId().equals(requesterId)) {
            throw BizException.permission("撤销申请人不能审批自己的申请");
        }
        if (order.getCancelAdminReviewAt() != null) {
            // 升级后双方只读（BR-21 ④、AC-31-07）
            throw BizException.state("该撤销申请已转管理员审批，双方只读，请等待管理员裁定");
        }
        String rejectReason = reason == null ? "" : reason.trim();
        if (rejectReason.length() > 200) {
            throw BizException.validate("拒绝说明不得超过 200 字");
        }
        Product product = productMapper.selectById(order.getProductId());
        LocalDateTime now = timeProvider.now();
        int changed = orderMapper.update(null, Wrappers.<TradeOrder>lambdaUpdate()
                .eq(TradeOrder::getId, orderId)
                .eq(TradeOrder::getStatus, OrderStatus.VALID)
                .eq(TradeOrder::getCancelRequesterId, requesterId)
                .isNull(TradeOrder::getCancelAdminReviewAt)
                .set(TradeOrder::getCancelRequesterId, null)
                .set(TradeOrder::getCancelRequestReason, null)
                .set(TradeOrder::getCancelRequestedAt, null)
                .set(TradeOrder::getCancelAdminReviewAt, null)
                .set(TradeOrder::getUpdatedAt, now));
        if (changed == 0) {
            throw BizException.state("该撤销申请已被撤回或处理，请刷新订单后重试");
        }
        notificationService.notifyStudent(requesterId, NotifyType.DEAL, "撤销申请被拒绝",
                "对方不同意撤销《" + (product == null ? "" : product.getTitle()) + "》的成交"
                        + (rejectReason.isEmpty() ? "。" : "，说明：" + rejectReason + "。")
                        + "成交仍为「有效」；如确有争议，可再次发起申请，或联系管理员审批。",
                "order", orderId, order.getProductId(), actor.getId());
        auditService.allowed(user, roleOf(actor), "order.cancel.reject", "order", orderId,
                "requesterId=" + requesterId + ", rejectReason=" + rejectReason);
        return detail(user, orderId);
    }

    /**
     * 申请人撤回自己的申请：申请撤销后成交与商品状态不变。
     */
    @Transactional
    public Views.OrderVo withdrawRequest(AuthUser user, Long orderId) {
        Student actor = permissionService.requireCertifiedStudent(user);
        TradeOrder order = orderMapper.selectForUpdate(orderId);
        if (order == null) {
            throw BizException.notFound("成交记录不存在");
        }
        if (OrderStatus.CANCELLED.equals(order.getStatus()) || order.getCancelRequesterId() == null) {
            throw BizException.state("当前没有待处理的撤销申请");
        }
        if (!actor.getId().equals(order.getCancelRequesterId())) {
            throw BizException.permission("仅申请人本人可撤回撤销申请");
        }
        if (order.getCancelAdminReviewAt() != null) {
            // 升级后申请人同样只读：唯一出口是管理员裁定（BR-21 ④）
            throw BizException.state("该撤销申请已转管理员审批，双方只读，请等待管理员裁定");
        }
        Product product = productMapper.selectById(order.getProductId());
        LocalDateTime now = timeProvider.now();
        int changed = orderMapper.update(null, Wrappers.<TradeOrder>lambdaUpdate()
                .eq(TradeOrder::getId, orderId)
                .eq(TradeOrder::getStatus, OrderStatus.VALID)
                .eq(TradeOrder::getCancelRequesterId, actor.getId())
                .isNull(TradeOrder::getCancelAdminReviewAt)
                .set(TradeOrder::getCancelRequesterId, null)
                .set(TradeOrder::getCancelRequestReason, null)
                .set(TradeOrder::getCancelRequestedAt, null)
                .set(TradeOrder::getCancelAdminReviewAt, null)
                .set(TradeOrder::getUpdatedAt, now));
        if (changed == 0) {
            throw BizException.state("该撤销申请已被处理，请刷新订单后重试");
        }
        Long peerId = actor.getId().equals(order.getBuyerId()) ? order.getSellerId() : order.getBuyerId();
        notificationService.notifyStudent(peerId, NotifyType.DEAL, "对方撤回了撤销申请",
                "《" + (product == null ? "" : product.getTitle()) + "》的撤销申请已由对方撤回，成交仍为「有效」。",
                "order", orderId, order.getProductId(), actor.getId());
        auditService.allowed(user, roleOf(actor), "order.cancel.withdraw", "order", orderId, "by=requester");
        return detail(user, orderId);
    }

    /**
     * 管理员审批（UC-31 辅事件流 C）：approve=true 撤销并恢复商品，false 驳回且状态不变。
     * 两种结果都留痕（审批人、意见、时间）。
     */
    @Transactional
    public Views.OrderVo adminReview(AuthUser user, Long orderId, boolean approve, String note) {
        var admin = permissionService.currentAdmin(user);
        TradeOrder order = orderMapper.selectForUpdate(orderId);
        if (order == null) {
            throw BizException.notFound("成交记录不存在");
        }
        if (OrderStatus.CANCELLED.equals(order.getStatus()) || order.getCancelRequesterId() == null) {
            throw BizException.state("当前没有待处理的撤销申请");
        }
        if (order.getCancelAdminReviewAt() == null) {
            // §5.2「仅限裁定待管理员审批的申请」：未升级的申请不得直接裁定（OP-31-6）
            throw BizException.state("该撤销申请尚未升级为管理员审批，须由当事人先申请管理员介入");
        }
        String noteV = note == null ? "" : note.trim();
        if (noteV.isEmpty()) {
            // AC-31-10：审批意见必填（DTO 的 @NotBlank 是第一道，这里兜住 controller 之外的调用）
            throw BizException.validate("审批意见必填");
        }
        if (noteV.length() > 200) {
            throw BizException.validate("审批意见不得超过 200 字");
        }
        Product product = productMapper.selectById(order.getProductId());
        LocalDateTime now = timeProvider.now();
        Long requesterId = order.getCancelRequesterId();
        Long peerId = requesterId.equals(order.getBuyerId()) ? order.getSellerId() : order.getBuyerId();

        if (!approve) {
            int rejected = orderMapper.update(null, Wrappers.<TradeOrder>lambdaUpdate()
                    .eq(TradeOrder::getId, orderId)
                    .eq(TradeOrder::getStatus, OrderStatus.VALID)
                    .eq(TradeOrder::getCancelRequesterId, requesterId)
                    .isNotNull(TradeOrder::getCancelAdminReviewAt)
                    .set(TradeOrder::getCancelRequesterId, null)
                    .set(TradeOrder::getCancelRequestReason, null)
                    .set(TradeOrder::getCancelRequestedAt, null)
                    .set(TradeOrder::getCancelAdminReviewAt, null)
                    .set(TradeOrder::getUpdatedAt, now));
            if (rejected == 0) {
                throw BizException.state("该撤销申请已被撤回或处理，请刷新后重试");
            }
            for (Long sid : new Long[]{requesterId, peerId}) {
                notificationService.notifyStudent(sid, NotifyType.DEAL, "管理员驳回了撤销申请",
                        "《" + (product == null ? "" : product.getTitle()) + "》的撤销申请经管理员核实后驳回"
                                + "，意见：" + noteV + "。成交仍为「有效」。",
                        "order", orderId, order.getProductId(), null);
            }
            auditService.allowed(user, "管理员", "order.cancel.adminReject", "order", orderId,
                    "requesterId=" + requesterId + ", adminId=" + admin.getId() + ", note=" + noteV);
            return detail(user, orderId);
        }

        int changed = orderMapper.update(null, Wrappers.<TradeOrder>lambdaUpdate()
                .eq(TradeOrder::getId, orderId)
                .eq(TradeOrder::getStatus, OrderStatus.VALID)
                .eq(TradeOrder::getCancelRequesterId, requesterId)
                .isNotNull(TradeOrder::getCancelAdminReviewAt)
                .set(TradeOrder::getStatus, OrderStatus.CANCELLED)
                .set(TradeOrder::getCancelInitiatorId, requesterId)
                .set(TradeOrder::getCancelReason, order.getCancelRequestReason())
                .set(TradeOrder::getCancelledAt, now)
                .set(TradeOrder::getCancelApproverId, admin.getId())
                .set(TradeOrder::getCancelApprovedAt, now)
                .set(TradeOrder::getCancelRequesterId, null)
                .set(TradeOrder::getCancelRequestReason, null)
                .set(TradeOrder::getCancelRequestedAt, null)
                .set(TradeOrder::getCancelAdminReviewAt, null)
                .set(TradeOrder::getUpdatedAt, now));
        if (changed == 0) {
            throw BizException.state("该撤销申请已被撤回或处理，请刷新后重试");
        }
        boolean backToOnSale = applyCancelledProduct(product, order.getSellerId(), now);
        for (Long sid : new Long[]{requesterId, peerId}) {
            notificationService.notifyStudent(sid, NotifyType.DEAL, "管理员批准撤销成交",
                    "《" + (product == null ? "" : product.getTitle()) + "》的撤销申请经管理员核实通过，成交已撤销"
                            + "，意见：" + noteV + "。"
                            + (backToOnSale ? "商品已回到「在售」。" : "因卖家账号已封禁，商品转为「已下架」。"),
                    "order", orderId, order.getProductId(), null);
        }
        auditService.allowed(user, "管理员", "order.cancel.adminApprove", "order", orderId,
                "requesterId=" + requesterId + ", adminId=" + admin.getId() + ", note=" + noteV
                        + ", backToOnSale=" + backToOnSale);
        return detail(user, orderId);
    }

    /** 管理端待办：仅含「有效 + 已挂申请 + 已升级」的成交（OP-31-7） */
    public List<Views.OrderVo> adminPendingCancels(AuthUser user) {
        permissionService.currentAdmin(user);
        return orderMapper.selectPendingAdminReviews().stream()
                // SQL 已按 cancel_admin_review_at 过滤；这里防御性再判一次，避免空值混入待办
                .filter(o -> o.getCancelAdminReviewAt() != null && o.getCancelRequesterId() != null)
                .map(o -> toVo(o, user))
                .toList();
    }

    /**
     * 当事人把待处理申请转交管理员审批（UC-31 辅事件流 C）。
     *
     * <p>升级写入 {@code cancel_admin_review_at}：申请进入「待管理员审批」，**双方（含申请人）转只读**，
     * 同意/拒绝/撤回一律 3001，唯一出口是管理员裁定（BR-21 ④、AC-31-07）。
     * 不新增订单状态取值，故与 {@code ck_order_cancel} 无冲突。
     */
    @Transactional
    public Views.OrderVo requestAdminReview(AuthUser user, Long orderId) {
        Student actor = permissionService.requireCertifiedStudent(user);
        TradeOrder order = orderMapper.selectForUpdate(orderId);
        if (order == null) {
            throw BizException.notFound("成交记录不存在");
        }
        if (!actor.getId().equals(order.getBuyerId()) && !actor.getId().equals(order.getSellerId())) {
            throw BizException.permission("仅限本人参与的成交可申请管理员审批");
        }
        if (OrderStatus.CANCELLED.equals(order.getStatus()) || order.getCancelRequesterId() == null) {
            throw BizException.state("当前没有待处理的撤销申请");
        }
        if (order.getCancelAdminReviewAt() != null) {
            throw BizException.state("该撤销申请已在管理员审批中，请等待裁定");
        }
        LocalDateTime now = timeProvider.now();
        // 条件更新：只有仍是「有效 + 同一申请人 + 尚未升级」时才落升级时间，并发重复升级只成功一次
        int escalated = orderMapper.update(null, Wrappers.<TradeOrder>lambdaUpdate()
                .eq(TradeOrder::getId, orderId)
                .eq(TradeOrder::getStatus, OrderStatus.VALID)
                .eq(TradeOrder::getCancelRequesterId, order.getCancelRequesterId())
                .isNull(TradeOrder::getCancelAdminReviewAt)
                .set(TradeOrder::getCancelAdminReviewAt, now)
                .set(TradeOrder::getUpdatedAt, now));
        if (escalated == 0) {
            throw BizException.state("该撤销申请已被撤回或处理，请刷新后重试");
        }
        Long requesterId = order.getCancelRequesterId();
        // 升级后双方都收到「已转管理员审批」；管理员收到待办提醒
        for (Long sid : new Long[]{order.getBuyerId(), order.getSellerId()}) {
            notificationService.notifyStudent(sid, NotifyType.DEAL, "撤销申请已转管理员审批",
                    "成交 #" + orderId + " 的撤销申请已转管理员审批，双方只读，结果会通过站内通知告知。",
                    "order", orderId, order.getProductId(), null);
        }
        Product product = productMapper.selectById(order.getProductId());
        notificationService.notifyAllAdmins(NotifyType.DEAL, "有当事人请求介入撤销审批",
                "成交 #" + orderId + "《" + (product == null ? "" : product.getTitle()) + "》的撤销申请"
                        + "（申请人 #" + requesterId + "，原因："
                        + order.getCancelRequestReason() + "）已由当事人请求管理员核实，请在「撤销审批」中处理。",
                "order", orderId);
        auditService.allowed(user, roleOf(actor), "order.cancel.requestAdmin", "order", orderId,
                "requesterId=" + requesterId + ", escalatedBy=" + actor.getId());
        return detail(user, orderId);
    }

    /**
     * 撤销生效后的商品处置（ST-10／ST-11），返回是否回到「在售」。
     * 卖家已封禁 → 转「已下架（撤销后不可交易）」，否则回到「在售」。
     */
    private boolean applyCancelledProduct(Product product, Long sellerId, LocalDateTime now) {
        Student seller = studentMapper.selectById(sellerId);
        boolean sellerBanned = seller != null && AccountStatus.BANNED.equals(seller.getAccountStatus());
        if (sellerBanned) {
            productMapper.update(null, Wrappers.<Product>lambdaUpdate()
                    .eq(Product::getId, product.getId())
                    .set(Product::getStatus, ProductStatus.OFF_SHELF)
                    .set(Product::getOffShelfReason, OffShelfReason.CANCEL_NO_TRADE)
                    .set(Product::getReviewNote, "撤销成交时卖家账号已封禁（ST-11）")
                    .set(Product::getUpdatedAt, now));
            return false;
        }
        productMapper.update(null, Wrappers.<Product>lambdaUpdate()
                .eq(Product::getId, product.getId())
                .set(Product::getStatus, ProductStatus.ON_SALE)
                .set(Product::getOffShelfReason, null)
                .set(Product::getUpdatedAt, now));
        notifyFavoriters(product.getId(), product.getTitle());
        return true;
    }

    /** 撤销生效：通知双方（申请人收到「对方已同意」，审批人收到「已生效」） */
    private void notifyCancelled(TradeOrder order, Product product, Long approverId,
                                 Long requesterId, boolean backToOnSale) {
        Long peerId = approverId.equals(order.getBuyerId()) ? order.getSellerId() : order.getBuyerId();
        notificationService.notifyStudent(peerId, NotifyType.DEAL, "双方已同意撤销成交",
                "《" + product.getTitle() + "》已通过双方同意，成交已撤销。",
                "order", order.getId(), product.getId(), approverId);
        notificationService.notifyStudent(approverId, NotifyType.DEAL, "撤销已生效",
                backToOnSale
                        ? "《" + product.getTitle() + "》的成交已撤销，商品已回到「在售」。"
                        : "《" + product.getTitle() + "》的成交已撤销。因卖家账号已封禁，商品转为「已下架（撤销后不可交易）」（ST-11）。",
                "order", order.getId(), product.getId(), peerId);
    }

    /* ------------------------------------------------------------- 内部方法 */

    private void notifyFavoriters(Long productId, String title) {
        List<Long> ids = favoriteMapper.selectList(Wrappers.<Favorite>lambdaQuery()
                        .eq(Favorite::getProductId, productId))
                .stream().map(Favorite::getStudentId).toList();
        notificationService.notifyFavoriters(ids, "你收藏的商品重新在售",
                "商品《" + title + "》已重新回到「在售」，可以下单了。", productId);
    }

    private Views.OrderVo toVo(TradeOrder o, AuthUser user) {
        Product product = productMapper.selectById(o.getProductId());
        Student buyer = studentMapper.selectById(o.getBuyerId());
        Student seller = studentMapper.selectById(o.getSellerId());
        boolean isBuyer = user != null && user.isStudent() && user.subjectId().equals(o.getBuyerId());
        boolean isSeller = user != null && user.isStudent() && user.subjectId().equals(o.getSellerId());
        boolean isParticipant = isBuyer || isSeller;
        boolean valid = OrderStatus.VALID.equals(o.getStatus());
        boolean sold = product != null && ProductStatus.SOLD.equals(product.getStatus());

        List<Review> reviews = reviewMapper.selectList(Wrappers.<Review>lambdaQuery()
                .eq(Review::getOrderId, o.getId()).isNull(Review::getDeletedAt));
        boolean myReviewed = reviews.stream().anyMatch(r -> user != null && r.getReviewerId().equals(user.subjectId()));
        Long peerId = isBuyer ? o.getSellerId() : isSeller ? o.getBuyerId() : null;
        boolean peerReviewed = peerId != null && reviews.stream().anyMatch(r -> r.getReviewerId().equals(peerId));

        LocalDateTime reviewDeadline = o.getCreatedAt() == null ? null
                : o.getCreatedAt().plusHours(props.getDeadlines().getReviewWindowHours());
        boolean canReview = isParticipant
                && valid
                && !myReviewed
                && reviewDeadline != null && timeProvider.now().isBefore(reviewDeadline);

        LocalDateTime judgeDeadline = o.getCancelledAt() == null ? null
                : o.getCancelledAt().plusHours(props.getDeadlines().getCancelJudgementHours());

        // 申请归属决定按钮语义：ME（等对方）只有「撤回」，PEER（待我）有「同意/拒绝」，无申请才可发起。
        boolean hasRequest = o.getCancelRequesterId() != null;
        boolean escalated = hasRequest && o.getCancelAdminReviewAt() != null;
        // 升级后双方一律只读（BR-21 ④）；管理员只走审批接口，不代当事人点同意
        boolean peerActionsAllowed = hasRequest && !escalated;
        String cancelRequestRole;
        if (!hasRequest) {
            cancelRequestRole = "NONE";
        } else if (escalated) {
            cancelRequestRole = user != null && user.isAdmin() ? "ADMIN_PENDING" : "READONLY";
        } else if (user != null && o.getCancelRequesterId().equals(user.subjectId())) {
            cancelRequestRole = "ME";
        } else if (user != null && user.isAdmin()) {
            cancelRequestRole = "ADMIN_PENDING";
        } else {
            cancelRequestRole = "PEER";
        }

        // §6.4.2 cancelRequestStatus：四值，恒有
        String cancelRequestStatus;
        if (!hasRequest) {
            cancelRequestStatus = OrderStatus.CANCELLED.equals(o.getStatus()) ? "APPROVED" : "NONE";
        } else if (escalated) {
            cancelRequestStatus = "PENDING_ADMIN";
        } else {
            cancelRequestStatus = "PENDING_PEER";
        }

        // 可发起：无待处理申请、成交有效、商品仍已售出、双方均未评价（UC-31 前置条件，BR-21）
        boolean canCancel = isParticipant && valid && !hasRequest && reviews.isEmpty() && sold;
        boolean canApproveRequest = isParticipant && valid && peerActionsAllowed && "PEER".equals(cancelRequestRole);
        boolean canRejectRequest = canApproveRequest;
        boolean canWithdrawRequest = isParticipant && valid && peerActionsAllowed && "ME".equals(cancelRequestRole);
        boolean canRequestAdminReview = isParticipant && valid && hasRequest && !escalated;
        boolean adminReviewPending = user != null && user.isAdmin() && valid && escalated;
        boolean canJudge = false;

        // 168 小时停留：满 168h 起置真并每日提醒（只提醒不裁决，不扣分）；与升级后 24h 提醒无关
        boolean cancelTimeout = hasRequest && o.getCancelRequestedAt() != null
                && !timeProvider.now().isBefore(
                        o.getCancelRequestedAt().plusHours(props.getDeadlines().getCancelJudgementHours()));

        Student peer = peerId == null ? null : studentMapper.selectById(peerId);
        String remaining = null;
        if (judgeDeadline != null && timeProvider.now().isBefore(judgeDeadline)) {
            Duration d = Duration.between(timeProvider.now(), judgeDeadline);
            remaining = d.toDays() + " 天 " + (d.toHoursPart()) + " 小时";
        }

        return new Views.OrderVo(o.getId(), o.getProductId(),
                product == null ? "（商品已删除）" : product.getTitle(),
                product == null ? null : product.getStatus(),
                BigDecimal.valueOf(o.getAmountCents(), 2).toPlainString(),
                o.getStatus(), o.getCreatedAt(), o.getDeliveryDeadline(), o.getBuyerId(), o.getSellerId(),
                Views.PublicStudentVo.of(buyer), Views.PublicStudentVo.of(seller),
                isBuyer ? "buyer" : isSeller ? "seller" : "admin",
                peerId, peer == null ? null : peer.getNickname(),
                o.getCancelRequesterId(), o.getCancelRequestReason(), o.getCancelRequestedAt(),
                cancelRequestStatus, cancelTimeout, cancelRequestRole,
                o.getCancelInitiatorId(), o.getCancelReason(), o.getCancelledAt(), o.getCancelApproverId(),
                o.getCancelJudgement(), o.getJudgementAt(), o.getCancelApprovedAt(),
                canCancel, canApproveRequest, canRejectRequest, canWithdrawRequest, canRequestAdminReview,
                adminReviewPending,
                canReview, canJudge, reviewDeadline, judgeDeadline, remaining,
                myReviewed, peerReviewed);
    }

    private String roleOf(Student s) {
        return CertStatus.CERTIFIED.equals(s.getCertStatus()) ? "已认证学生" : "未认证学生";
    }
}
