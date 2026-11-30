package com.campus.trade.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 交易相关请求体：下单、撤销、免责判定、评价。
 */
public final class TradeDtos {

    public record CreateOrderRequest(@NotNull(message = "请选择商品") Long productId) {
    }

    /** 撤销原因必须取自 UC-31 主事件流第 1 步的固定选项 */
    public record CancelRequest(@NotBlank(message = "请选择撤销原因") String reason) {
    }

    /** 拒绝撤销申请：说明可选，最多 200 字 */
    public record RejectCancelRequest(@Size(max = 200, message = "拒绝说明不得超过 200 字") String reason) {
    }

    /** 管理员审批撤销申请：批准则撤销并恢复商品，驳回则状态不变 */
    public record AdminCancelReviewRequest(
            boolean approve,
            // AC-31-10 / OP-31-6：审批意见必填。@NotBlank 只拦住「缺省/纯空白」，
            // 长度上限仍由 @Size 把关；两者顺序无关，任何一条不满足都是 2001（422）。
            @NotBlank(message = "审批意见必填")
            @Size(max = 200, message = "审批意见不得超过 200 字") String note
    ) {
    }

    public record JudgeRequest(@NotBlank(message = "请选择判定结论") String judgement) {
    }

    public record ReviewRequest(
            @NotBlank(message = "请填写评价内容")
            @Size(max = 500, message = "评价内容不得超过 500 字") String content
    ) {
    }

    /** 批量查询用（我的收藏等） */
    public record IdsRequest(List<Long> ids) {
    }
}
