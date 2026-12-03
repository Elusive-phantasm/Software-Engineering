package com.campus.trade.constant;

/**
 * 取值闭集：CreditEvent。数据库以中文值存储，CHECK 约束保证合法取值。
 * <p>
 * V2.2 起撤销改为双方同意，<b>不再有「撤销违约」事件</b>，
 * 撤销相关操作不产生任何信用记录（BR-21）。
 */
public final class CreditEvent {

    public static final String REVIEW_BONUS = "评价加分";
    public static final String VIOLATION = "违规处置";
    public static final String NO_REVIEW = "未评价扣分";

    private CreditEvent() {
    }
}