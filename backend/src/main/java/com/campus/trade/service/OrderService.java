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
 * 事务与幂等：BR-06（下单即成交、同商品最多一条有效成交）、BR-21（单方即时撤销、7 天判定）。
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

    /* ------------------------------------------------------ UC-31 / ST-10、ST-11 */
    /**
     * UC-31 第 1～4 步：提交撤销申请。
     * <p>
     * 只登记申请，<b>不改变任何业务状态</b>：成交仍「有效」、商品仍「已售出」。
     */
    @Transactional
    public Views.OrderVo cancel(AuthUser user, Long orderId, String reason) {
        Student actor = permissionService.requireCertifiedStudent(user);
        String reasonV = reason == null ? "" : reason.trim();
        if (!CANCEL_REASONS.contains(reasonV)) {
            throw BizException.validate("撤销原因须取自固定选项");
        }

        TradeOrder order = requireCancelableOrder(orderId);
        if (!actor.getId().equals(order.getBuyerId()) && !actor.getId().equals(order.getSellerId())) {
            throw BizException.permission("仅限本人参与的成交可撤销");
        }
        if (order.getCancelRequesterId() != null) {
            if (actor.getId().equals(order.getCancelRequesterId())) {
                throw BizException.state("撤销申请已提交，须等待对方同意");
            }
            throw BizException.state("已有在途撤销申请，请先处理对方的申请");
        }

        Product product = productMapper.selectById(order.getProductId());
        LocalDateTime now = timeProvider.now();
        int requested = orderMapper.update(null, Wrappers.<TradeOrder>lambdaUpdate()
                .eq(TradeOrder::getId, orderId)
                .eq(TradeOrder::getStatus, OrderStatus.VALID)
                .isNull(TradeOrder::getCancelRequesterId)
                .set(TradeOrder::getCancelRequesterId, actor.getId())
                .set(TradeOrder::getCancelRequestReason, reasonV.length() > 200 ? reasonV.substring(0, 200) : reasonV)
                .set(TradeOrder::getCancelRequestedAt, now)
                .set(TradeOrder::getCancelJudgement, CancelJudgement.PENDING)
                .set(TradeOrder::getUpdatedAt, now));
        if (requested == 0) {
            throw BizException.state("撤销申请状态已变化，请刷新后重试");
        }

        Long peerId = actor.getId().equals(order.getBuyerId()) ? order.getSellerId() : order.getBuyerId();
        notificationService.notifyStudent(peerId, NotifyType.DEAL, "收到撤销成交申请",
                "对方申请撤销《" + (product == null ? "商品" : product.getTitle())
                        + "》。同意后成交即撤销、商品回到在售；拒绝则成交保持有效。",
                "order", orderId, order.getProductId(), actor.getId());
        auditService.allowed(user, roleOf(actor), "order.cancel.request", "order", orderId,
                "reason=" + reasonV);
        return detail(user, orderId);
    }

    /**
     * UC-31 第 5a 步：对方同意撤销。
     * <p>
     * 成交置「已撤销」、撤销审批置「已同意」，商品回「在售」；若卖家已封禁则转「已下架（撤销后不可交易）」（ST-11）。
     * 撤销<b>不写任何信用记录</b>。
     */
    @Transactional
    public Views.OrderVo approveCancel(AuthUser user, Long orderId, String comment) {
        Student actor = permissionService.requireCertifiedStudent(user);
        TradeOrder order = requireCancelableOrder(orderId);
        requirePendingRequestByPeer(order, actor);

        Product product = productMapper.selectById(order.getProductId());
        LocalDateTime now = timeProvider.now();
        int changed = orderMapper.update(null, Wrappers.<TradeOrder>lambdaUpdate()
                .eq(TradeOrder::getId, orderId)
                .eq(TradeOrder::getStatus, OrderStatus.VALID)
                .eq(TradeOrder::getCancelJudgement, CancelJudgement.PENDING)
                .set(TradeOrder::getStatus, OrderStatus.CANCELLED)
                .set(TradeOrder::getCancelInitiatorId, order.getCancelRequesterId())
                .set(TradeOrder::getCancelReason, order.getCancelRequestReason())
                .set(TradeOrder::getCancelledAt, now)
                .set(TradeOrder::getCancelApproverId, actor.getId())
                .set(TradeOrder::getCancelApprovedAt, now)
                .set(TradeOrder::getCancelJudgement, CancelJudgement.AGREED)
                .set(TradeOrder::getCancelRequesterId, null)
                .set(TradeOrder::getCancelRequestReason, null)
                .set(TradeOrder::getCancelRequestedAt, null)
                .set(TradeOrder::getJudgementAt, null)
                .set(TradeOrder::getUpdatedAt, now));
        if (changed == 0) {
            throw BizException.state("该撤销申请已处理，请刷新后重试");
        }

        Student seller = studentMapper.selectById(order.getSellerId());
        boolean sellerBanned = seller != null && AccountStatus.BANNED.equals(seller.getAccountStatus());
        boolean backToOnSale;
        if (sellerBanned) {
            // ST-11：撤销时卖家已封禁 → 转「已下架（撤销后不可交易）」
            productMapper.update(null, Wrappers.<Product>lambdaUpdate()
                    .eq(Product::getId, product.getId())
                    .set(Product::getStatus, ProductStatus.OFF_SHELF)
                    .set(Product::getOffShelfReason, OffShelfReason.CANCEL_NO_TRADE)
                    .set(Product::getReviewNote, "撤销成交时卖家账号已封禁（ST-11）")
                    .set(Product::getUpdatedAt, now));
            backToOnSale = false;
        } else {
            productMapper.update(null, Wrappers.<Product>lambdaUpdate()
                    .eq(Product::getId, product.getId())
                    .set(Product::getStatus, ProductStatus.ON_SALE)
                    .set(Product::getOffShelfReason, null)
                    .set(Product::getUpdatedAt, now));
            backToOnSale = true;
        }

        Long requesterId = order.getCancelRequesterId();
        notificationService.notifyStudent(requesterId, NotifyType.DEAL, "撤销已生效",
                backToOnSale
                        ? "《" + product.getTitle() + "》的成交已撤销，商品已回到「在售」。"
                        : "《" + product.getTitle() + "》的成交已撤销。因卖家账号已封禁，商品转为「已下架（撤销后不可交易）」（ST-11）。",
                "order", orderId, product.getId(), actor.getId());
        if (backToOnSale) {
            notifyFavoriters(product.getId(), product.getTitle());
        }
        auditService.allowed(user, roleOf(actor), "order.cancel.approve", "order", orderId,
                "requester=" + requesterId + ", approvedBy=" + actor.getId() + ", backToOnSale=" + backToOnSale);
        return detail(user, orderId);
    }

    /**
     * UC-31 第 5b 步：对方拒绝撤销。
     * <p>
     * 申请字段<b>整体清空</b>，成交状态与商品状态均不变，申请人可再次申请。
     * 不保留「已拒绝」取值——拒绝痕迹见审计记录。
     */
    @Transactional
    public Views.OrderVo rejectCancel(AuthUser user, Long orderId, String comment) {
        Student actor = permissionService.requireCertifiedStudent(user);
        TradeOrder order = requireCancelableOrder(orderId);
        requirePendingRequestByPeer(order, actor);

        Long requesterId = order.getCancelRequesterId();
        LocalDateTime now = timeProvider.now();
        int changed = orderMapper.update(null, Wrappers.<TradeOrder>lambdaUpdate()
                .eq(TradeOrder::getId, orderId)
                .eq(TradeOrder::getCancelJudgement, CancelJudgement.PENDING)
                .set(TradeOrder::getCancelRequesterId, null)
                .set(TradeOrder::getCancelRequestReason, null)
                .set(TradeOrder::getCancelRequestedAt, null)
                .set(TradeOrder::getCancelJudgement, null)
                .set(TradeOrder::getUpdatedAt, now));
        if (changed == 0) {
            throw BizException.state("该撤销申请已处理，请刷新后重试");
        }

        notificationService.notifyStudent(requesterId, NotifyType.DEAL, "撤销申请被拒绝",
                "对方拒绝了本次撤销申请，成交保持有效。你可以在订单详情中再次申请。",
                "order", orderId, order.getProductId(), actor.getId());
        auditService.allowed(user, roleOf(actor), "order.cancel.reject", "order", orderId,
                "comment=" + (comment == null ? "" : comment));
        return detail(user, orderId);
    }

    /** 撤销前置校验：订单存在、未撤销、双方均未评价、商品仍「已售出」。 */
    private TradeOrder requireCancelableOrder(Long orderId) {
        TradeOrder order = orderMapper.selectById(orderId);
        if (order == null) {
            throw BizException.notFound("成交记录不存在");
        }
        if (OrderStatus.CANCELLED.equals(order.getStatus())) {
            throw BizException.state("该成交已撤销");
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
        return order;
    }

    /** 同意/拒绝只能是「对方」对「在途申请」发起，申请人不得自行批处理。 */
    private void requirePendingRequestByPeer(TradeOrder order, Student actor) {
        if (order.getCancelRequesterId() == null
                || !CancelJudgement.PENDING.equals(order.getCancelJudgement())) {
            throw BizException.state("当前没有待处理的撤销申请");
        }
        if (!actor.getId().equals(order.getBuyerId()) && !actor.getId().equals(order.getSellerId())) {
            throw BizException.permission("仅限成交双方处理撤销申请");
        }
        if (actor.getId().equals(order.getCancelRequesterId())) {
            throw BizException.state("撤销申请由你发起，须等待对方处理");
        }
    }

    /* -------------------------------------- UC-31 / BR-21 撤销审批 */
    /**
     * 旧版「撤销免责判定」入口，<b>V2.2 起停用</b>。
     * <p>
     * 本版撤销须双方同意，成交一旦经同意撤销即不可回滚，
     * 不存在「这份撤销算不算违约」的判定环节，也不做 −2 扣分。
     * 保留本方法仅为兼容旧调用方，返回明确错误。
     *
     * @deprecated 改用 {@link #approveCancel} / {@link #rejectCancel}
     */
    @Deprecated
    public Views.OrderVo judge(AuthUser user, Long orderId, String judgement) {
        throw BizException.state("当前规则要求双方同意撤销，不再支持撤销后的免责/违约判定");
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

        List<Review> reviews = reviewMapper.selectList(Wrappers.<Review>lambdaQuery()
                .eq(Review::getOrderId, o.getId()).isNull(Review::getDeletedAt));
        boolean myReviewed = reviews.stream().anyMatch(r -> user != null && r.getReviewerId().equals(user.subjectId()));
        Long peerId = isBuyer ? o.getSellerId() : isSeller ? o.getBuyerId() : null;
        boolean peerReviewed = peerId != null && reviews.stream().anyMatch(r -> r.getReviewerId().equals(peerId));

        LocalDateTime reviewDeadline = o.getCreatedAt() == null ? null
                : o.getCreatedAt().plusHours(props.getDeadlines().getReviewWindowHours());
        boolean canReview = (isBuyer || isSeller)
                && OrderStatus.VALID.equals(o.getStatus())
                && !myReviewed
                && reviewDeadline != null && timeProvider.now().isBefore(reviewDeadline);

        // V2.2：撤销无超时机制，不存在「判定截止时间」
        LocalDateTime judgeDeadline = null;
        boolean hasPendingRequest = o.getCancelRequesterId() != null
                && CancelJudgement.PENDING.equals(o.getCancelJudgement());
        boolean meIsRequester = user != null && o.getCancelRequesterId() != null
                && o.getCancelRequesterId().equals(user.subjectId());
        // 可发起申请：本人为当事人、成交有效、没有在途申请、双方未评价、商品仍已售出
        boolean canCancel = (isBuyer || isSeller)
                && OrderStatus.VALID.equals(o.getStatus())
                && !hasPendingRequest
                && reviews.isEmpty()
                && product != null && ProductStatus.SOLD.equals(product.getStatus());
        // 可审批：存在对方发起的在途申请，且本人是当事人但非申请人
        boolean canJudge = (isBuyer || isSeller)
                && hasPendingRequest
                && !meIsRequester
                && OrderStatus.VALID.equals(o.getStatus());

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
                o.getCancelInitiatorId(), o.getCancelReason(), o.getCancelledAt(),
                o.getCancelJudgement(), o.getJudgementAt(),
                canReview, canCancel, canJudge, reviewDeadline, judgeDeadline, remaining,
                myReviewed, peerReviewed);
    }

    private String roleOf(Student s) {
        return CertStatus.CERTIFIED.equals(s.getCertStatus()) ? "已认证学生" : "未认证学生";
    }
}
