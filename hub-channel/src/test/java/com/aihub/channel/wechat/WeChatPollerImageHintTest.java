package com.aihub.channel.wechat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 图片取不到时，模型必须知道"有图但没拿到"。
 *
 * <p>这是真事故的回归测试：{@code extractText} 把图片变成 {@code "[图片]"} 占位，
 * 模型看到一句话就顺着编，用户以为它看懂了图。所以"取到几张 / 一共几张"
 * 必须作为事实写进 prompt，而不是靠模型自己猜。
 */
class WeChatPollerImageHintTest {

    @Test
    @DisplayName("全部取到时不加任何提示，不污染正常文本")
    void silentWhenAllFetched() {
        assertEquals("", WeChatPoller.imageHint(2, 2));
        assertEquals("", WeChatPoller.imageHint(1, 1));
        assertEquals("", WeChatPoller.imageHint(0, 0), "压根没图也不能冒出提示");
    }

    @Test
    @DisplayName("一张都没取到：明确让模型承认没收到，禁止猜测内容")
    void tellsModelNothingArrived() {
        String hint = WeChatPoller.imageHint(1, 0);

        assertTrue(hint.contains("一张都没取到"), "实际：" + hint);
        assertTrue(hint.contains("没有收到") || hint.contains("没收到"), "必须让模型说没收到，实际：" + hint);
        assertTrue(hint.contains("不要猜测"), "不禁止猜测，模型就会编，实际：" + hint);
    }

    @Test
    @DisplayName("部分取到：只按取到的回答，并说明有图缺失")
    void reportsPartial() {
        String hint = WeChatPoller.imageHint(3, 1);

        assertTrue(hint.contains("3 张"), "原始张数要如实写，实际：" + hint);
        assertTrue(hint.contains("只取到 1 张"), "取到几张要如实写，实际：" + hint);
        assertTrue(hint.contains("没收到"), "实际：" + hint);
        assertFalse(hint.contains("一张都没取到"), "部分成功不能被说成全失败，实际：" + hint);
    }
}
