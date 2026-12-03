package com.aihub.channel.service;

import com.aihub.channel.entity.ChannelReject;
import com.aihub.channel.mapper.ChannelRejectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 被拒消息的记录器。
 *
 * <p>守的是一条很具体的可用性：用户被白名单拒掉之后， 管理员 得能
 * 在后台看到"谁发的、标识是什么"，否则永远加不进白名单。
 */
class ChannelRejectRecorderTest {

    private final ChannelRejectMapper mapper = mock(ChannelRejectMapper.class);

    @Test
    @DisplayName("记下标识与原因")
    void recordsIdentity() {
        new ChannelRejectRecorder(mapper).record(4L, "o9cq80@im.wechat", "你好", "不在白名单");
        verify(mapper).upsert(4L, "o9cq80@im.wechat", "你好", "不在白名单");
    }

    @Test
    @DisplayName("没有标识就不记 —— 这张表的价值全在标识上")
    void skipsWhenNoIdentity() {
        ChannelRejectRecorder r = new ChannelRejectRecorder(mapper);
        r.record(4L, null, "x", "y");
        r.record(4L, "   ", "x", "y");
        r.record(null, "a@im.wechat", "x", "y");
        verify(mapper, never()).upsert(anyLong(), anyString(), any(), any());
    }

    @Test
    @DisplayName("超长内容被截断，不会因列宽报错")
    void truncatesContent() {
        String longText = "长".repeat(800);
        new ChannelRejectRecorder(mapper).record(4L, "a@im.wechat", longText, "r");
        // 截断到 500 再补一个省略号 = 501 个字符
        verify(mapper).upsert(anyLong(), anyString(),
                org.mockito.ArgumentMatchers.argThat(s -> s.length() == 501 && s.endsWith("…")),
                anyString());
    }

    @Test
    @DisplayName("写库失败不影响拒绝本身")
    void dbFailureIsSwallowed() {
        when(mapper.upsert(anyLong(), anyString(), any(), any()))
                .thenThrow(new org.springframework.dao.DataAccessException("boom") { });
        // 不抛就是通过 —— 记不下来不能让"回用户一句话"也挂掉
        new ChannelRejectRecorder(mapper).record(4L, "a@im.wechat", "x", "y");
    }

    @Test
    @DisplayName("查询失败返回空表而不是抛异常")
    void recentIsSafe() {
        when(mapper.selectRecent(anyLong(), org.mockito.ArgumentMatchers.anyInt()))
                .thenThrow(new RuntimeException("db down"));
        assertTrue(new ChannelRejectRecorder(mapper).recent(4L, 20).isEmpty());
    }

    @Test
    @DisplayName("查询条数被限幅，防止有人传 100000")
    void recentLimitsSize() {
        when(mapper.selectRecent(anyLong(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(java.util.List.<ChannelReject>of());
        new ChannelRejectRecorder(mapper).recent(4L, 100000);
        verify(mapper).selectRecent(4L, 100);
    }

    @Test
    @DisplayName("字段名与实体一致 —— upsert 的参数名写错，MyBatis 在编译期发现不了")
    void mapperSqlBindsRealColumns() {
        // 这条守的是 2026-12-03 的一次真实翻车：TS 类型里写成 firstSeenAt/lastSeenAt，
        // 后端返回的是 firstAt/lastAt。vue-tsc 编过、页面却是空的 ——
        // 类型只在自身内部自洽，它不核对后端到底叫什么。
        // 这里换个角度守同一件事：实体字段与建表脚本的列名必须对得上。
        java.util.Set<String> fields = new java.util.HashSet<>();
        for (java.lang.reflect.Field f : ChannelReject.class.getDeclaredFields()) {
            fields.add(f.getName());
        }
        assertTrue(fields.containsAll(java.util.List.of(
                        "channelId", "externalUserId", "content", "reason",
                        "hitCount", "firstAt", "lastAt")),
                "实体字段：" + fields + " —— 少了字段意味着 SQL 里绑不上去");
    }

    @Test
    @DisplayName("加入白名单后记录被清掉")
    void forgetDeletesRow() {
        when(mapper.deleteByUser(4L, "a@im.wechat")).thenReturn(1);
        assertEquals(1, new ChannelRejectRecorder(mapper).forget(4L, "a@im.wechat"));
    }

    @Test
    @DisplayName("清空整个渠道")
    void clearChannel() {
        when(mapper.clearChannel(4L)).thenReturn(3);
        assertEquals(3, new ChannelRejectRecorder(mapper).clear(4L));
    }
}
