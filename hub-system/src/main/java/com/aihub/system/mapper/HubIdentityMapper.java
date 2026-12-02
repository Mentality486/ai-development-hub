package com.aihub.system.mapper;

import com.aihub.system.entity.HubIdentity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface HubIdentityMapper extends BaseMapper<HubIdentity> {

    /**
     * 取系统级兜底身份（没有归属人的那条）。
     *
     * <p>V19 之前这里是「取第一条 ACTIVE」—— 那时全局只有一个身份，怎么取都对。
     * 现在一用户一个身份，如果还按「第一条 ACTIVE」取，第二个用户登录后会看到
     * 第一个用户的小明，还能把它的模型切掉。所以显式限定 {@code user_id IS NULL}。
     *
     * <p>兜底身份用于两类场景：渠道消息的发送者没有绑定系统账号（不知道该用谁的小明），
     * 以及正在跑的老数据还没判给任何一个用户。
     */
    @Select("SELECT * FROM hub_identity WHERE status = 'ACTIVE' AND user_id IS NULL "
            + "ORDER BY id LIMIT 1")
    HubIdentity selectSystemDefault();

    /**
     * 取某个用户的 AI 总管。
     *
     * <p>不加 {@code status='ACTIVE'} 过滤：被停用的身份要能被查出来并给出
     * 「你的 AI 总管已停用」这种准确的话，而不是被当成「你还没有」然后悄悄
     * 新建一个同名的新身份 —— 那会让用户以为自己改的人格丢了。
     */
    @Select("SELECT * FROM hub_identity WHERE user_id = #{userId} ORDER BY id LIMIT 1")
    HubIdentity selectByUserId(@Param("userId") Long userId);

    @Select("SELECT * FROM hub_identity WHERE employee_no = #{employeeNo}")
    HubIdentity selectByEmployeeNo(@Param("employeeNo") String employeeNo);

    /** 这个工号是否已被占用（懒建身份时要生成不撞号的工号）。 */
    @Select("SELECT COUNT(*) FROM hub_identity WHERE employee_no LIKE CONCAT(#{prefix}, '%')")
    int countByEmployeePrefix(@Param("prefix") String prefix);

    /**
     * 有多少个身份正在用这个供应商。
     *
     * <p>一人一个 AI 之后，"有没有人在用"不能只看当前这一个身份 ——
     * 删掉别人正在用的供应商，那个人的小明下次说话就 404，
     * 而报错出现在别人的对话里，根本追不到是谁删的。
     */
    @Select("SELECT COUNT(*) FROM hub_identity WHERE llm_provider = #{provider}")
    int countByProvider(@Param("provider") String provider);

    /** 同上，按模型统计。 */
    @Select("SELECT COUNT(*) FROM hub_identity WHERE llm_model = #{model}")
    int countByModel(@Param("model") String model);

    /**
     * 单独更新模型。不整行 updateById 是为了避免把用户在别处改的字段冲掉，
     * 也避开 MyBatis-Plus updateById 跳过 null 字段的老问题。
     */
    @Update("UPDATE hub_identity SET llm_provider = #{provider}, llm_model = #{model}, "
            + "updated_at = NOW(3) WHERE id = #{id}")
    int updateModel(@Param("id") Long id, @Param("provider") String provider, @Param("model") String model);
}
