package com.aihub.system.mapper;

import com.aihub.system.entity.HubIdentity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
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
     * 兜底身份的第二选择：最早那条 ACTIVE，不管它归谁。
     *
     * <p><b>为什么需要这一条</b>：V19 把唯一的「小明」判给了 admin，
     * 从此 {@link #selectSystemDefault()}（要求 {@code user_id IS NULL}）恒为 null。
     * 那之后凡是"没登录就说话"的路径（共享口令的 /v1）和新用户建身份时的模板
     * 都会静默退化成空配置 —— 表现为"机器人还在、但一说话就错"，不报错。
     *
     * <p>退到别人那条身份只是拿来当<b>起点</b>（抄人格文件、抄模型），
     * 不改变归属：新用户拿到的是自己的 {@code user_id}，改人格只改自己那份。
     */
    @Select("SELECT * FROM hub_identity WHERE status = 'ACTIVE' ORDER BY id LIMIT 1")
    HubIdentity selectEarliestActive();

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

    /**
     * 有多少个 AI 总管叫这个名字。
     *
     * <p>两个用途：①新用户懒建身份时挑一个没被用过的默认名；②改名时挡住重名 ——
     * 两个人各有一个都叫「小北」的中枢，在记忆、审批、日志里会分不清谁是谁。
     */
    @Select("SELECT COUNT(*) FROM hub_identity WHERE name = #{name}")
    int countByName(@Param("name") String name);

    /**
     * 只更新名字与自我介绍。
     *
     * <p>{@code intro} 一起更新是必须的：默认自我介绍里写着名字（"我是小北，你的 AI
     * 研发总监"），只改 name 会让它自称旧名字 —— 而这段话会被拼进每次对话的开头。
     */
    @Update("UPDATE hub_identity SET name = #{name}, intro = #{intro}, updated_at = NOW(3) "
            + "WHERE id = #{id}")
    int updateName(@Param("id") Long id, @Param("name") String name, @Param("intro") String intro);

    /**
     * 删掉某个账号的 AI 总管。
     *
     * <p>{@code user_id = #{userId}} 这个条件是本方法唯一的安全阀：
     * 兜底身份（{@code user_id IS NULL}）永远不会被它删到。兜底身份是所有
     * "没绑定账号的微信"共用的起点，误删之后这些人发消息会静默落到裸模型上。
     *
     * <p>为什么真的删、而不是把 status 改成 DISABLED：账号已经不存在了，
     * 留一行指向不存在 user_id 的身份，下次同名账号（自增 id 不会重用，
     * 但人可能会想起用过的名字）时并不会复活它；而它带着一份人格文件目录
     * 一直躺在磁盘上，没人能通过界面删掉 —— 那是纯粹的数据垃圾。
     */
    @Delete("DELETE FROM hub_identity WHERE user_id = #{userId}")
    int deleteByUserId(@Param("userId") Long userId);
}
