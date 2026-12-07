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
     * 刷新心跳。轮询每成功一轮就调一次。
     *
     * <p><b>这个方法是给"已连接"这个状态续命的。</b>以前 {@code last_heartbeat_at}
     * 只在 {@link #updateStatus} 里被顺带写一次，而 {@code updateStatus} 只在
     * 扫码成功、退出登录、token 失效这三个时刻被调 —— 也就是说，一条渠道只要
     * 连上过，它的心跳就永远停在扫码那一刻，页面显示"已连接 · 47 小时前"，
     * 而实际上轮询可能早就断了。反过来看更糟：它可能一直好好地连着，
     * 却因为心跳太旧被人当成挂了。
     *
     * <p>如果原来是 ERROR，说明之前判过失效而现在又能连通了 —— 顺手纠正回
     * CONNECTED 并清掉错误。注意 SET 子句的顺序：MySQL 是左到右依次求值，
     * 把 {@code last_error} 的 CASE 放在 {@code status} 之前，它读到的才是旧值；
     * 反过来写的话，改完 status 再判 'ERROR' 就永远不成立，错误信息会留在页面上。
     */
    @Update("UPDATE hub_channel SET "
            + "last_error = CASE WHEN status = 'ERROR' THEN NULL ELSE last_error END, "
            + "status = CASE WHEN status = 'ERROR' THEN 'CONNECTED' ELSE status END, "
            + "last_heartbeat_at = NOW(3), updated_at = NOW(3) WHERE id = #{id}")
    int touchHeartbeat(@Param("id") Long id);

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
