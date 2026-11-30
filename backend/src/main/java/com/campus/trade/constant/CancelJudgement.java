package com.campus.trade.constant;

/**
 * 取值闭集：CancelJudgement。数据库以中文值存储，CHECK 约束保证合法取值。
 *
 * <p>D-07：撤销成交即终结，不再做责任判定。因此除 PENDING 外的取值已整体废止，
 * 该列降为遗留观测列：已撤销单的 cancel_judgement 与 judgement_at 均为 NULL。
 */
public final class CancelJudgement {

    /** 遗留取值：仅用于与 ck_order_judge 词表对齐，任何业务路径都不得写入 */
    public static final String PENDING = "待判定";

    private CancelJudgement() {
    }
}