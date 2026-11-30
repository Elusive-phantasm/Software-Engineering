package com.campus.trade.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.campus.trade.entity.TradeOrder;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface TradeOrderMapper extends BaseMapper<TradeOrder> {

    /**
     * 加行锁读取成交记录（UC-31 撤销申请/审批的并发入口）。
     * 双方同时点「撤销」时，两个事务在此串行：后到者读到前者已提交的申请，
     * 从而进入「审批」分支，而不是都按「无申请」快照各写一次申请。
     * 必须在 @Transactional 方法内调用，锁到事务结束释放。
     */
    @Select("SELECT * FROM orders WHERE id = #{id} FOR UPDATE")
    TradeOrder selectForUpdate(@Param("id") Long id);

    /**
     * 待管理员审批的撤销申请（UC-31 辅事件流 C）。
     * **仅**含已升级为管理员裁定的申请（OP-31-7）；未升级的「待对方同意」不得进入待办。
     */
    @Select("SELECT * FROM orders WHERE status = '有效' AND cancel_requester_id IS NOT NULL "
            + "AND cancel_admin_review_at IS NOT NULL "
            + "ORDER BY cancel_requested_at")
    java.util.List<TradeOrder> selectPendingAdminReviews();
}
