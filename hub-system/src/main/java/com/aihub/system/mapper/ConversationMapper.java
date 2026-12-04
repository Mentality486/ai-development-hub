package com.aihub.system.mapper;

import com.aihub.system.conversation.HubConversation;
import com.aihub.system.conversation.HubConversationMessage;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 对话与消息的读写。
 *
 * <p>刻意不用 MyBatis-Plus 的通用 CRUD 处理"关闭旧对话"和"计数自增"：
 * 这两件事都必须是一条 SQL —— 先 SELECT 再 updateById 的话，
 * 两个并发请求会各自读到旧值，结果要么两条活跃对话，
 * 要么计数少加一次。计数少加一次没人会发现，直到某天发现分页对不上。
 */
@Mapper
public interface ConversationMapper extends BaseMapper<HubConversation> {

    /** 取某会话键当前活跃的对话。没有则 null。 */
    @Select("SELECT * FROM hub_conversation WHERE active_key = #{sessionKey} LIMIT 1")
    HubConversation selectActive(@Param("sessionKey") String sessionKey);

    /**
     * 把某会话键下所有活跃对话关掉。
     *
     * <p>用 UPDATE 而不是先查后改：并发下"先查到的活跃对话"可能已经被另一个请求关了，
     * 再拿它去做 updateById 会把 active_key 又写回去 —— 于是同一个会话键下出现两条活跃对话，
     * 之后的读取每次都随机命中其中一条，表现为"小明时记得时忘记"，极难排查。
     */
    @Update("UPDATE hub_conversation SET status = 'CLOSED', active_key = NULL, "
            + "updated_at = NOW(3) WHERE active_key = #{sessionKey}")
    int closeActive(@Param("sessionKey") String sessionKey);

    /** 消息数 +1 并刷新最后活跃时间。同样必须是一条 SQL。 */
    @Update("UPDATE hub_conversation SET message_count = message_count + 1, "
            + "last_message_at = NOW(3), updated_at = NOW(3) WHERE id = #{id}")
    int bumpMessage(@Param("id") Long id);

    /**
     * 只写标题，不碰别的列。
     *
     * <p><b>为什么不能用 updateById</b>：踩过。第一次落消息时会把标题一起设上，
     * 用 {@code updateById(conversation)} 写回的是开头读出来的那个对象 ——
     * 它的 {@code message_count} 还是 0，于是刚做完的 {@code message_count + 1}
     * 被覆盖回 0。表现是"库里 4 条消息，计数显示 3"，而且永远差那么多。
     * 会话的其它字段（计数、最后活跃时间）都该由各自的 SQL 单独维护，
     * 一个"整对象写回"就会把它们互相踩平。
     */
    @Update("UPDATE hub_conversation SET title = #{title}, updated_at = NOW(3) "
            + "WHERE id = #{id} AND (title IS NULL OR title = '')")
    int setTitleIfAbsent(@Param("id") Long id, @Param("title") String title);

    /** 首次落项目时补上（之后不再改，避免用户在别的项目里说话把历史项目覆盖掉）。 */
    @Update("UPDATE hub_conversation SET project_id = #{projectId}, updated_at = NOW(3) "
            + "WHERE id = #{id} AND project_id IS NULL")
    int bindProjectIfAbsent(@Param("id") Long id, @Param("projectId") Long projectId);

    @Insert("INSERT INTO hub_conversation_message (conversation_id, role, content, image_count, "
            + "prompt_tokens, completion_tokens) VALUES (#{conversationId}, #{role}, #{content}, "
            + "#{imageCount}, #{promptTokens}, #{completionTokens})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insertMessage(HubConversationMessage m);

    /**
     * 取最近 N 条消息，倒序返回（最近的在前），由调用方反转。
     *
     * <p>为什么倒序再反转：直接正序 LIMIT 拿到的是最老的 N 条，
     * 而这里要的是最新的 N 条。
     */
    @Select("SELECT * FROM hub_conversation_message WHERE conversation_id = #{conversationId} "
            + "ORDER BY id DESC LIMIT #{limit}")
    List<HubConversationMessage> selectRecentMessages(@Param("conversationId") Long conversationId,
                                                      @Param("limit") int limit);

    /** 该对话下的全部消息，按时间正序。给"查看历史"用。 */
    @Select("SELECT * FROM hub_conversation_message WHERE conversation_id = #{conversationId} "
            + "ORDER BY id")
    List<HubConversationMessage> selectAllMessages(@Param("conversationId") Long conversationId);

    /**
     * 取最近 N 条消息，<b>按时间正序</b>返回。
     *
     * <p>和 {@link #selectRecentMessages} 的区别只在外层再排一次序：那个返回倒序
     * 要调用方自己反转，而"把这段对话铺到界面上"是个很常见的需求，让每个调用方
     * 各写一遍 {@code Collections.reverse} 迟早有人忘 —— 忘了就是整个聊天记录颠倒。
     *
     * <p>内层先 DESC 取最近 N 条（正序 LIMIT 拿到的是最老的 N 条）、外层再 ASC
     * 排回来。多一层子查询换调用方一句代码，值。
     */
    @Select("SELECT * FROM ("
            + "  SELECT * FROM hub_conversation_message WHERE conversation_id = #{conversationId} "
            + "  ORDER BY id DESC LIMIT #{limit}"
            + ") t ORDER BY t.id")
    List<HubConversationMessage> selectLastMessagesAsc(@Param("conversationId") Long conversationId,
                                                       @Param("limit") int limit);

    /** 某会话键下的历史对话（关掉的那些），最近的在前。 */
    @Select("SELECT * FROM hub_conversation WHERE session_key = #{sessionKey} "
            + "ORDER BY id DESC LIMIT #{limit}")
    List<HubConversation> selectHistory(@Param("sessionKey") String sessionKey,
                                        @Param("limit") int limit);

    /**
     * 删掉某个账号的对话记录。
     *
     * <p>对话和任务不一样：任务改了代码、开了分支，是既成事实要留痕；
     * 对话只是这个人跟他自己 AI 的聊天，账号没了就再也不会有人读到 ——
     * 会话键里带着 {@code web:<userId>:} 前缀，没有那个账号就永远取不出来。
     * 留着它只会让 {@code hub_conversation} 一直长。
     *
     * <p><b>顺序必须先删消息再删对话</b>：{@code hub_conversation_message}
     * 的 {@code conversation_id} 没有外键（本项目一贯不加，见 V19 注释），
     * 先删对话会留下一批孤儿消息，而它们没有任何入口能清理。
     */
    @Delete("DELETE m FROM hub_conversation_message m "
            + "JOIN hub_conversation c ON c.id = m.conversation_id WHERE c.user_id = #{userId}")
    int deleteMessagesOfUser(@Param("userId") Long userId);

    @Delete("DELETE FROM hub_conversation WHERE user_id = #{userId}")
    int deleteByUser(@Param("userId") Long userId);
}
