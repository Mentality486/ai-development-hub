package com.aihub.project.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WSL 原生路径校验。
 *
 * <p>这是需求里最硬的一条约束之一：<b>项目必须使用 WSL Linux 路径</b>，
 * 禁止 {@code Z:\}、{@code \\wsl.localhost\...}。写成单测是因为这类校验
 * 一旦放松，后果不是报错而是"看起来能跑、实际在错误的文件系统上跑"——
 * 那种问题等到 Agent 改了文件、构建却莫名其妙失败时才发现，代价很大。
 */
class WslPathTest {

    @Test
    @DisplayName("正常 WSL 路径通过，并被规范化")
    void acceptsNativeLinuxPath() {
        assertEquals("/home/wangchong/projects/mgiot-pms",
                WslPath.normalize("/home/wangchong/projects/mgiot-pms"));
        // 多余斜杠与 . 段要消掉，否则同一个目录能注册成多个项目
        assertEquals("/home/wangchong/projects/mgiot-pms",
                WslPath.normalize("/home//wangchong/./projects/mgiot-pms/"));
        // 两端空白吃掉，避免复制粘贴带空格
        assertEquals("/home/wangchong/projects/x", WslPath.normalize("  /home/wangchong/projects/x  "));
    }

    @Test
    @DisplayName("Windows 盘符路径拒绝 —— 需求明令禁止 Z:\\ 这类路径")
    void rejectsWindowsDrive() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> WslPath.normalize("Z:\\项目目录"));
        assertTrue(e.getMessage().contains("Windows 盘符"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> WslPath.normalize("C:/Users/Administrator/projects"));
    }

    @Test
    @DisplayName("UNC 路径拒绝 —— \\\\wsl.localhost\\... 只能人工浏览")
    void rejectsUnc() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> WslPath.normalize("\\\\wsl.localhost\\Ubuntu-24.04\\home\\wangchong\\projects\\x"));
        assertTrue(e.getMessage().contains("UNC"), e.getMessage());
    }

    @Test
    @DisplayName("/mnt/ 下的路径必须拒绝 —— 它是 9p 挂载，不是 Linux 原生文件系统")
    void rejectsMntMounts() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> WslPath.normalize("/mnt/c/Users/Administrator/projects/mgiot-pms"));
        // 理由必须讲清楚，否则用户只会觉得"这个校验莫名其妙"
        assertTrue(e.getMessage().contains("9p"), e.getMessage());
        assertTrue(e.getMessage().contains("/home/"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> WslPath.normalize("/mnt/d/work"));
    }

    @Test
    @DisplayName("相对路径、空值、根目录都拒绝")
    void rejectsRelativeAndEmpty() {
        assertThrows(IllegalArgumentException.class, () -> WslPath.normalize("projects/mgiot-pms"));
        assertThrows(IllegalArgumentException.class, () -> WslPath.normalize("./x"));
        assertThrows(IllegalArgumentException.class, () -> WslPath.normalize(""));
        assertThrows(IllegalArgumentException.class, () -> WslPath.normalize("   "));
        assertThrows(IllegalArgumentException.class, () -> WslPath.normalize(null));
        // 把 / 注册成项目会把整个文件系统当成工作区
        assertThrows(IllegalArgumentException.class, () -> WslPath.normalize("/"));
    }

    @Test
    @DisplayName(".. 穿越被规范化消掉，不会留在结果里")
    void normalizesTraversal() {
        // /home/a/projects/../projects/x 与 /home/a/projects/x 是同一个目录，
        // 规范化后必须一致，否则唯一路径约束会被绕过
        assertEquals("/home/a/projects/x", WslPath.normalize("/home/a/projects/../projects/x"));
    }

    @Test
    @DisplayName("within 按路径分段比较，同前缀的兄弟目录不算在内")
    void withinComparesBySegment() {
        assertTrue(WslPath.within("/home/a/worktrees", "/home/a/worktrees/task-1/src/App.java"));
        // 字符串前缀相同但实际是兄弟目录 —— 必须判为不在内
        assertFalse(WslPath.within("/home/a/worktrees", "/home/a/worktrees-old/task-1"));
        assertFalse(WslPath.within("/home/a/worktrees", "/home/a"));
        assertFalse(WslPath.within("/home/a/worktrees", "/etc/passwd"));
    }

    @Test
    @DisplayName("按项目类型给默认构建/测试命令，Maven 用需求里指定的那两条")
    void defaultCommandsByType() {
        assertEquals("mvn -DskipTests compile", WslPath.defaultBuildCommand("JAVA_MAVEN"));
        assertEquals("mvn test", WslPath.defaultTestCommand("JAVA_MAVEN"));
        assertEquals("npm run build", WslPath.defaultBuildCommand("NODE"));
        assertEquals("npm test", WslPath.defaultTestCommand("NODE"));
        // 未知类型返回空串而不是瞎猜一个命令
        assertEquals("", WslPath.defaultBuildCommand("SOMETHING_NEW"));
        assertEquals("", WslPath.defaultTestCommand(null));
    }
}
