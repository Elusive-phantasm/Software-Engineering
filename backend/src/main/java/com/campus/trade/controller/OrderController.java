package com.campus.trade.controller;

import com.campus.trade.common.ApiResponse;
import com.campus.trade.dto.TradeDtos;
import com.campus.trade.security.AuthUser;
import com.campus.trade.security.CurrentUser;
import com.campus.trade.service.OrderService;
import com.campus.trade.service.ReviewService;
import com.campus.trade.vo.Views;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * 交易：UC-10 下单成交、UC-14 评价、UC-16 我的订单、UC-31 撤销成交与免责判定。
 */
@Tag(name = "04-交易", description = "下单成交、我的订单、撤销成交、免责判定、评价")
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class OrderController {

    private final OrderService orderService;
    private final ReviewService reviewService;

    @Operation(summary = "下单成交（创建成交记录 + 商品转已售出，同一事务）")
    @PostMapping("/orders")
    public ApiResponse<Object> create(@CurrentUser AuthUser user,
                                      @Valid @RequestBody TradeDtos.CreateOrderRequest req) {
        return ApiResponse.ok(orderService.create(user, req.productId()), "下单成功，交易已成交");
    }

    @Operation(summary = "我的订单（role=buyer/seller，缺省全部）")
    @GetMapping("/me/orders")
    public ApiResponse<Object> myOrders(@CurrentUser AuthUser user,
                                        @RequestParam(required = false, defaultValue = "all") String role) {
        return ApiResponse.ok(orderService.myOrders(user, role));
    }

    @Operation(summary = "订单详情")
    @GetMapping("/orders/{id}")
    public ApiResponse<Object> detail(@CurrentUser AuthUser user, @PathVariable Long id) {
        return ApiResponse.ok(orderService.detail(user, id));
    }

    @Operation(summary = "提交撤销申请（OP-31-1；只登记申请，不改变成交状态）")
    @PostMapping("/orders/{id}/cancel")
    public ApiResponse<Object> cancel(@CurrentUser AuthUser user, @PathVariable Long id,
                                      @Valid @RequestBody TradeDtos.CancelRequest req) {
        // OP-31-1 与 OP-31-2 必须是两个可区分的操作（SRS §6.4.2）：本端点**永远只提交申请**，
        // 返回体恒为「有效 + 待对方同意」。不再按「有无在途申请」推断调用方意图（K2/K3 根因）。
        Views.OrderVo vo = orderService.cancel(user, id, req.reason());
        return ApiResponse.ok(vo, "撤销申请已提交，等待对方同意");
    }

    @Operation(summary = "同意对方的撤销申请（OP-31-2，独立端点；无在途申请一律 3001）")
    @PostMapping("/orders/{id}/cancel/approve")
    public ApiResponse<Object> approveCancel(@CurrentUser AuthUser user, @PathVariable Long id) {
        Views.OrderVo vo = orderService.approve(user, id);
        return ApiResponse.ok(vo, "对方申请已获同意，成交已撤销，商品已恢复在售");
    }

    @Operation(summary = "拒绝对方的撤销申请（成交与商品状态不变）")
    @PostMapping("/orders/{id}/cancel/reject")
    public ApiResponse<Object> rejectCancel(@CurrentUser AuthUser user, @PathVariable Long id,
                                            @Valid @RequestBody(required = false) TradeDtos.RejectCancelRequest req) {
        Views.OrderVo vo = orderService.reject(user, id, req == null ? null : req.reason());
        return ApiResponse.ok(vo, "已拒绝撤销申请，成交仍为有效");
    }

    @Operation(summary = "撤回本人提交的撤销申请")
    @PostMapping("/orders/{id}/cancel/withdraw")
    public ApiResponse<Object> withdrawCancel(@CurrentUser AuthUser user, @PathVariable Long id) {
        Views.OrderVo vo = orderService.withdrawRequest(user, id);
        return ApiResponse.ok(vo, "已撤回撤销申请，成交仍为有效");
    }

    @Operation(summary = "升级为管理员裁定（OP-31-5；升级后双方只读）")
    @PostMapping("/orders/{id}/cancel/request-admin")
    public ApiResponse<Object> requestAdminReview(@CurrentUser AuthUser user, @PathVariable Long id) {
        Views.OrderVo vo = orderService.requestAdminReview(user, id);
        return ApiResponse.ok(vo, "已转管理员审批，双方只读，结果会通过站内通知告知");
    }

    @Operation(summary = "提交评价（仅文字，成交后 7 天内）")
    @PostMapping("/orders/{id}/reviews")
    public ApiResponse<Object> review(@CurrentUser AuthUser user, @PathVariable Long id,
                                      @Valid @RequestBody TradeDtos.ReviewRequest req) {
        return ApiResponse.ok(reviewService.submit(user, id, req.content()), "评价已提交");
    }

    @Operation(summary = "我发出的评价")
    @GetMapping("/me/reviews/written")
    public ApiResponse<Object> written(@CurrentUser AuthUser user) {
        return ApiResponse.ok(reviewService.writtenBy(user));
    }

    @Operation(summary = "我收到的评价")
    @GetMapping("/me/reviews/received")
    public ApiResponse<Object> received(@CurrentUser AuthUser user) {
        return ApiResponse.ok(reviewService.receivedBy(user));
    }
}
