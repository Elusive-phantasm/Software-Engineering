package com.campus.trade.constant;

/**
 * 撤销审批标记的取值闭集（SRS V2.2 · BR-21）。
 * <p>
 * 订单本身没有状态机，只有两个标记：
 * <ul>
 *   <li>{@code 成交状态}：{@code 有效} / {@code 已撤销}</li>
 *   <li>{@code 撤销审批}：本类，{@code 待对方同意} / {@code 已同意}；无申请时为空</li>
 * </ul>
 * 撤销须对方同意才生效。对方<b>拒绝</b>时申请字段整体清空，
 * 因此不存在「已拒绝」取值——拒绝痕迹见审计记录。
 * <p>
 * 本版<b>没有</b>免责判定、违约判定与超时自动处理。
 */
public final class CancelJudgement {

    /** 申请已提交，等待对方同意。此时成交仍为「有效」、商品仍「已售出」。 */
    public static final String PENDING = "待对方同意";

    /** 对方已同意，成交置「已撤销」，商品回「在售」（或按 ST-11 转「已下架」）。 */
    public static final String AGREED = "已同意";

    private CancelJudgement() {
    }
}
