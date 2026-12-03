package com.aihub.channel.mapper;

import com.aihub.channel.entity.HubChannel;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface HubChannelMapper extends BaseMapper<HubChannel> {

    @Select("SELECT * FROM hub_channel ORDER BY is_default DESC, id")
    List<HubChannel> selectAll();

    @Select("SELECT * FROM hub_channel WHERE channel_key = #{key}")
    HubChannel selectByKey(@Param("key") String key);

    @Select("SELECT * FROM hub_channel WHERE is_default = 1 AND enabled = 1 ORDER BY id LIMIT 1")
    HubChannel selectDefault();

    /**
     * 写连通状态。
     *
     * <p>错误信息必须能被清空 —— 用显式 SQL 而不是 {@code updateById}，
     * 后者跳过 null 字段，会让"上次失败了"的错误永远挂在页面上（本项目已踩过两次）。
     */
    @Update("UPDATE hub_channel SET status = #{status}, last_error = #{error}, "
            + "last_heartbeat_at = NOW(3), updated_at = NOW(3) WHERE id = #{id}")
    int updateStatus(@Param("id") Long id,
                     @Param("status") String status,
                     @Param("error") String error);

    /**
     * 某个系统账号名下的微信渠道。
     *
     * <p>多微信号之后，"这个人的微信连着哪个机器人"不能再靠
     * {@code selectDefault()} 猜 —— 那是全局唯一一条。这里按
     * {@code owner_user_id} 取，没归属人的渠道（存量数据）不会出现在任何人的名下，
     * 靠默认渠道兜底。
     */
    @Select("SELECT * FROM hub_channel WHERE owner_user_id = #{userId} AND enabled = 1 ORDER BY id")
    List<HubChannel> selectOwnedBy(@Param("userId") Long userId);

    /**
     * 改渠道归属人。
     *
     * <p>显式 SQL 而不是 {@code updateById}：要把归属人改回"无主"（NULL）时，
     * MyBatis-Plus 会跳过 null 字段，UPDATE 根本不会带这一列。
     */
    @Update("UPDATE hub_channel SET owner_user_id = #{ownerUserId}, updated_at = NOW(3) "
            + "WHERE id = #{id}")
    int updateOwner(@Param("id") Long id, @Param("ownerUserId") Long ownerUserId);

    /**
     * 把这个账号名下的所有微信号退回"无主"。
     *
     * <p>管理员删账号时必须调。不调的话渠道的 {@code owner_user_id} 一直指着
     * 一个不存在的 id，而 {@code selectOwnedBy} / {@code selectDefault} 的语义
     * 会变成"这条微信属于某个已经不在的人"—— 界面上看起来正常，
     * 但谁也认领不了它，只有手工改库才能恢复。
     *
     * <p><b>不能顺手把渠道停用</b>：微信号本身还在，机器人还连着，
     * 停掉它等于"删了一个账号顺带让机器人闭嘴"。退回无主之后它仍然是
     * 默认渠道的候选，新账号可以重新认领。
     */
    @Update("UPDATE hub_channel SET owner_user_id = NULL, updated_at = NOW(3) "
            + "WHERE owner_user_id = #{userId}")
    int detachOwner(@Param("userId") Long userId);
}
