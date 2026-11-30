package com.campus.trade.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.campus.trade.audit.AuditService;
import com.campus.trade.config.AppProperties;
import com.campus.trade.constant.CertStatus;
import com.campus.trade.constant.CreditEvent;
import com.campus.trade.constant.NotifyType;
import com.campus.trade.constant.OrderStatus;
import com.campus.trade.constant.ProductStatus;
import com.campus.trade.constant.ReportStatus;
import com.campus.trade.entity.CertificationApplication;
import com.campus.trade.entity.Notification;
import com.campus.trade.entity.Product;
import com.campus.trade.entity.Report;
import com.campus.trade.entity.Review;
import com.campus.trade.entity.Student;
import com.campus.trade.entity.TradeOrder;
import com.campus.trade.mapper.CertificationApplicationMapper;
import com.campus.trade.mapper.NotificationMapper;
import com.campus.trade.mapper.ProductMapper;
import com.campus.trade.mapper.ReportMapper;
import com.campus.trade.mapper.ReviewMapper;
import com.campus.trade.mapper.StudentMapper;
import com.campus.trade.mapper.TradeOrderMapper;
import com.campus.trade.util.TimeProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 定时任务（需求中没有「定时任务」用例，但以下判定必须由系统完成）：
 *   AT-06 学生证审核超 24 小时 → 提醒管理员、计入超时统计，**不得自动通过**
 *   AT-07 注册满 7 天未提交核验 → 每日提醒一次，**不得自动驳回或封禁**
 *   商品审核 / 举报处理超 24 小时 → 提醒管理员
 *   BR-14 ③ 成交满 7 天未评价 → 未评价方 −1
 *   UC-31（D-07 口径）：撤销经双方同意或管理员审批即成立并终结，不做责任判定、不写判定字段，
 *   因此本类不含撤销相关的定时扣分；定时任务只负责提醒与未评价扣分。
 *   BR-25 交割截止时间到达 → 提醒买卖双方，不改变订单状态
 *   BR-21 ⑥：撤销申请停留满 168 小时 → 每日提醒双方与管理员各一次、写审计 order.cancel.timeout，
 *   只提醒不裁决、不扣分；升级后满 24 小时未裁定 → 每日提醒管理员，同样不裁决
 * 所有时间以服务端 now() 为准，判定区间左闭右开（恰好到点即视为超期）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SchedulerService {

    private static final int REMIND_DEDUPE_HOURS = 6;
    /** 升级后管理员建议处理时限（BR-21 ⑥：只提醒，不裁决） */
    private static final int CANCEL_ADMIN_TIMEOUT_HOURS = 24;
    /** 168 小时停留提醒的标题（去重与断言都按它取） */
    static final String CANCEL_TIMEOUT_TITLE = "撤销申请已停留超时";
    /** 升级后 24 小时提醒的标题（仅管理员可见，不是新的审计动作名） */
    static final String CANCEL_ADMIN_TIMEOUT_TITLE = "撤销审批已超时";

    private final StudentMapper studentMapper;
    private final ProductMapper productMapper;
    private final TradeOrderMapper orderMapper;
    private final ReviewMapper reviewMapper;
    private final CertificationApplicationMapper certMapper;
    private final ReportMapper reportMapper;
    private final NotificationMapper notificationMapper;
    private final NotificationService notificationService;
    private final CreditService creditService;
    private final TimeProvider timeProvider;
    private final AuditService auditService;
    private final AppProperties props;

    @Scheduled(fixedDelay = 30_000, initialDelay = 20_000)
    public void tick() {
        try {
            Map<String, Object> result = runAll();
            if (!((Map<?, ?>) result.get("counts")).isEmpty()) {
                log.debug("定时判定执行: {}", result.get("counts"));
            }
        } catch (Exception e) {
            log.warn("定时任务执行失败: {}", e.getMessage(), e);
        }
    }

    @Transactional
    public Map<String, Object> runAll() {
        LocalDateTime now = timeProvider.now();
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("certReminders", certSubmitReminder(now));
        counts.put("certTimeouts", certReviewTimeout(now));
        counts.put("productTimeouts", productReviewTimeout(now));
        counts.put("reportTimeouts", reportTimeout(now));
        counts.put("noReviewPenalties", noReviewPenalty(now));
        counts.put("deliveryReminders", deliveryReminders(now));
        counts.put("cancelTimeouts", cancelStayTimeout(now));
        counts.put("cancelAdminTimeouts", cancelAdminTimeout(now));
        counts.values().removeIf(v -> v == 0);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("at", now.toString());
        result.put("counts", counts);
        return result;
    }

    /* ------------------------------------------------ AT-07 提交期限提醒 */
    private int certSubmitReminder(LocalDateTime now) {
        int count = 0;
        List<Student> students = studentMapper.selectList(Wrappers.<Student>lambdaQuery()
                .eq(Student::getCertStatus, CertStatus.NONE));
        for (Student s : students) {
            if (s.getRegisteredAt() == null) {
                continue;
            }
            LocalDateTime deadline = s.getRegisteredAt().plusHours(props.getDeadlines().getCertSubmitHours());
            if (now.isBefore(deadline)) {
                continue;
            }
            if (s.getLastCertReminderAt() != null && s.getLastCertReminderAt().isAfter(now.minusHours(20))) {
                continue;
            }
            notificationService.notifyStudent(s.getId(), NotifyType.CERT, "请尽快提交学生证核验",
                    "你已注册满 7 天但尚未提交学生证核验。未通过核验前可以浏览与收藏，但无法发布商品、下单、评价与举报。",
                    "cert", null, null, null);
            studentMapper.update(null, Wrappers.<Student>lambdaUpdate()
                    .eq(Student::getId, s.getId())
                    .set(Student::getLastCertReminderAt, now));
            count++;
        }
        return count;
    }

    /* ------------------------------------------------ AT-06 审核超时提醒 */
    private int certReviewTimeout(LocalDateTime now) {
        int count = 0;
        List<CertificationApplication> apps = certMapper.selectList(Wrappers.<CertificationApplication>lambdaQuery()
                .eq(CertificationApplication::getReviewStatus, "待审核"));
        for (CertificationApplication app : apps) {
            LocalDateTime deadline = app.getSubmittedAt()
                    .plusHours(props.getDeadlines().getCertReviewTimeoutHours());
            if (now.isBefore(deadline) || recentlyNotified("核验", app.getId(), now)) {
                continue;
            }
            notificationService.notifyAllAdmins(NotifyType.CERT, "学生证核验已超时",
                    "认证申请 #" + app.getId() + " 已超过 24 小时未出结论，请尽快审核（系统不会自动通过）。",
                    "cert", app.getId());
            count++;
        }
        return count;
    }

    /* -------------------------------------------- 商品审核超时 / 举报超时 */
    private int productReviewTimeout(LocalDateTime now) {
        int count = 0;
        List<Product> products = productMapper.selectList(Wrappers.<Product>lambdaQuery()
                .eq(Product::getStatus, ProductStatus.PENDING).isNull(Product::getDeletedAt));
        for (Product p : products) {
            LocalDateTime deadline = p.getPublishedAt()
                    .plusHours(props.getDeadlines().getProductReviewTimeoutHours());
            if (now.isBefore(deadline) || recentlyNotified("商品审核", p.getId(), now)) {
                continue;
            }
            notificationService.notifyAllAdmins(NotifyType.PRODUCT_REVIEW, "商品审核已超时",
                    "商品《" + p.getTitle() + "》已超过 24 小时未审核，请尽快处理。", "product", p.getId());
            count++;
        }
        return count;
    }

    private int reportTimeout(LocalDateTime now) {
        int count = 0;
        List<Report> reports = reportMapper.selectList(Wrappers.<Report>lambdaQuery()
                .eq(Report::getHandleStatus, ReportStatus.PENDING));
        for (Report r : reports) {
            LocalDateTime deadline = r.getCreatedAt()
                    .plusHours(props.getDeadlines().getReportHandleTimeoutHours());
            if (now.isBefore(deadline) || recentlyNotified("处置", r.getId(), now)) {
                continue;
            }
            notificationService.notifyAllAdmins(NotifyType.DISPOSE, "举报处理已超时",
                    "举报 #" + r.getId() + " 已超过 24 小时未处理，请尽快判定。", "report", r.getId());
            count++;
        }
        return count;
    }

    /* ------------------------------------------- BR-14 ③ 7 天未评价 −1 */
    private int noReviewPenalty(LocalDateTime now) {
        int count = 0;
        List<TradeOrder> orders = orderMapper.selectList(Wrappers.<TradeOrder>lambdaQuery()
                .eq(TradeOrder::getStatus, OrderStatus.VALID));
        for (TradeOrder o : orders) {
            LocalDateTime deadline = o.getCreatedAt()
                    .plusHours(props.getDeadlines().getNoReviewPenaltyHours());
            if (now.isBefore(deadline)) {
                continue;
            }
            for (Long studentId : List.of(o.getBuyerId(), o.getSellerId())) {
                boolean reviewed = reviewMapper.selectCount(Wrappers.<Review>lambdaQuery()
                        .eq(Review::getOrderId, o.getId())
                        .eq(Review::getReviewerId, studentId)
                        .isNull(Review::getDeletedAt)) > 0;
                if (reviewed) {
                    continue;
                }
                var res = creditService.apply(studentId, props.getCredit().getNoReviewPenalty(),
                        CreditEvent.NO_REVIEW, "成交后 7 天内未提交评价",
                        "noreview:" + o.getId() + ":" + studentId, o.getId());
                if (res.applied() != 0) {
                    count++;
                }
            }
        }
        return count;
    }

    private int deliveryReminders(LocalDateTime now) {
        int count = 0;
        List<TradeOrder> orders = orderMapper.selectList(Wrappers.<TradeOrder>lambdaQuery()
                .eq(TradeOrder::getStatus, OrderStatus.VALID)
                .isNotNull(TradeOrder::getDeliveryDeadline)
                .le(TradeOrder::getDeliveryDeadline, now));
        for (TradeOrder o : orders) {
            if (recentlyNotified("成交", o.getId(), now)) {
                continue;
            }
            notificationService.notifyStudent(o.getBuyerId(), NotifyType.DEAL, "交割时间已到",
                    "订单 #" + o.getId() + " 已达到交割截止时间，请尽快与卖家完成线下交割或协商处理。",
                    "order", o.getId(), o.getProductId(), o.getSellerId());
            notificationService.notifyStudent(o.getSellerId(), NotifyType.DEAL, "交割时间已到",
                    "订单 #" + o.getId() + " 已达到交割截止时间，请尽快与买家完成线下交割或协商处理。",
                    "order", o.getId(), o.getProductId(), o.getBuyerId());
            count++;
        }
        return count;
    }

    /* ------------------------------------ BR-21 ⑥ 撤销申请停留满 168 小时 */
    /**
     * 申请停留满 168 小时：每日提醒双方与管理员各一次、写审计 {@code order.cancel.timeout}。
     *
     * <p>**只提醒不裁决**：不改成交状态、不改商品状态、不产生任何信用记录（AC-31-14、BR-21 ⑤⑥）。
     * 去重口径用「同一订单在同一自然日内只提醒一次」，与 {@link #recentlyNotified} 的 6 小时窗口无关：
     * 24 小时窗口会让每天只跑一次的手工演示漏掉提醒，也会让 6 小时内重跑重复写审计。
     */
    private int cancelStayTimeout(LocalDateTime now) {
        int count = 0;
        List<TradeOrder> orders = orderMapper.selectList(Wrappers.<TradeOrder>lambdaQuery()
                .eq(TradeOrder::getStatus, OrderStatus.VALID)
                .isNotNull(TradeOrder::getCancelRequesterId)
                .isNotNull(TradeOrder::getCancelRequestedAt));
        for (TradeOrder o : orders) {
            LocalDateTime deadline = o.getCancelRequestedAt()
                    .plusHours(props.getDeadlines().getCancelJudgementHours());
            if (now.isBefore(deadline)) {
                continue;
            }
            // 同一订单同一自然日只提醒一次（每日一次，不随每 30 秒 tick 重复）
            boolean alreadyToday = notificationMapper.selectCount(Wrappers.<Notification>lambdaQuery()
                    .eq(Notification::getMsgType, NotifyType.DEAL)
                    .eq(Notification::getRelatedKind, "order")
                    .eq(Notification::getRelatedId, o.getId())
                    .eq(Notification::getTitle, CANCEL_TIMEOUT_TITLE)
                    .ge(Notification::getCreatedAt, now.toLocalDate().atStartOfDay())) > 0;
            if (alreadyToday) {
                continue;
            }
            String content = "成交 #" + o.getId() + " 的撤销申请已停留满 "
                    + props.getDeadlines().getCancelJudgementHours()
                    + " 小时仍无人处理。平台不会自动通过、自动驳回或扣分；请尽快协商同意/拒绝，或申请管理员裁定。";
            notificationService.notifyStudent(o.getBuyerId(), NotifyType.DEAL, CANCEL_TIMEOUT_TITLE,
                    content, "order", o.getId(), o.getProductId(), o.getSellerId());
            notificationService.notifyStudent(o.getSellerId(), NotifyType.DEAL, CANCEL_TIMEOUT_TITLE,
                    content, "order", o.getId(), o.getProductId(), o.getBuyerId());
            notificationService.notifyAllAdmins(NotifyType.DEAL, CANCEL_TIMEOUT_TITLE,
                    content + "（管理员侧：可提醒双方或等待当事人升级裁定）", "order", o.getId());
            auditService.log("system", null, "系统", "order.cancel.timeout", "order", o.getId(),
                    "allowed", null, "requesterId=" + o.getCancelRequesterId()
                            + ", requestedAt=" + o.getCancelRequestedAt()
                            + ", statusUnchanged=" + o.getStatus());
            count++;
        }
        return count;
    }

    /* --------------------------- BR-21 ⑥ 升级满 24 小时未裁定（只提醒管理员） */
    /**
     * 升级后 24 小时未裁定：只计入审批超时统计并每日提醒管理员，**不自动裁决**，
     * **不新增审计动作名**（八项固定名之外不得自造，SRS §5.5 第 5 条 / BR-21 ⑥）。
     */
    private int cancelAdminTimeout(LocalDateTime now) {
        int count = 0;
        List<TradeOrder> orders = orderMapper.selectList(Wrappers.<TradeOrder>lambdaQuery()
                .eq(TradeOrder::getStatus, OrderStatus.VALID)
                .isNotNull(TradeOrder::getCancelRequesterId)
                .isNotNull(TradeOrder::getCancelAdminReviewAt));
        for (TradeOrder o : orders) {
            LocalDateTime deadline = o.getCancelAdminReviewAt().plusHours(CANCEL_ADMIN_TIMEOUT_HOURS);
            if (now.isBefore(deadline)) {
                continue;
            }
            boolean alreadyToday = notificationMapper.selectCount(Wrappers.<Notification>lambdaQuery()
                    .eq(Notification::getRecipientType, "admin")
                    .eq(Notification::getTitle, CANCEL_ADMIN_TIMEOUT_TITLE)
                    .eq(Notification::getRelatedId, o.getId())
                    .ge(Notification::getCreatedAt, now.toLocalDate().atStartOfDay())) > 0;
            if (alreadyToday) {
                continue;
            }
            notificationService.notifyAllAdmins(NotifyType.DEAL, CANCEL_ADMIN_TIMEOUT_TITLE,
                    "成交 #" + o.getId() + " 的撤销申请已转管理员审批超过 " + CANCEL_ADMIN_TIMEOUT_HOURS
                            + " 小时未裁定，请尽快处理（系统不会自动通过或驳回）。",
                    "order", o.getId());
            count++;
        }
        return count;
    }

    private boolean recentlyNotified(String msgType, Long relatedId, LocalDateTime now) {
        return notificationMapper.selectCount(Wrappers.<Notification>lambdaQuery()
                .eq(Notification::getMsgType, msgType)
                .eq(Notification::getRelatedId, relatedId)
                .ge(Notification::getCreatedAt, now.minusHours(REMIND_DEDUPE_HOURS))) > 0;
    }
}
