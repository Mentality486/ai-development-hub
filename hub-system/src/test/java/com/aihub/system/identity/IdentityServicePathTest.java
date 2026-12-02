package com.aihub.system.identity;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 身份文件的路径校验单测。
 *
 * 这条边界很要紧：人格文件由用户在管理后台直接编辑，如果 writeFile 不校验路径，
 * 任何人只要登进后台就能通过这个接口写任意文件 —— 那等于把整台机器的写权限交出去。
 */
class IdentityServicePathTest {

    // 三个 mapper 都传 null：这里只测 writablePath() 这个纯路径判断，
    // 不碰数据库。加了新依赖就得同步这里，否则会 NoSuchMethodError。
    private final IdentityService service = new IdentityService(null, null, null);

    @Test
    @DisplayName("身份目录下的文件允许写")
    void allowInsideIdentityDir() {
        assertTrue(service.writablePath("/home/wangchong/ai-hub/identity/profile.md"));
        assertTrue(service.writablePath("/home/wangchong/ai-hub/identity/memory.md"));
    }

    @Test
    @DisplayName(".. 穿越到身份目录之外必须拒绝")
    void rejectTraversal() {
        assertFalse(service.writablePath("/home/wangchong/ai-hub/identity/../../projects/x.sh"));
        assertFalse(service.writablePath("/home/wangchong/ai-hub/identity/../runtime/hub.pid"));
    }

    @Test
    @DisplayName("身份目录之外的文件一律拒绝")
    void rejectOutside() {
        assertFalse(service.writablePath("/etc/passwd"));
        assertFalse(service.writablePath("/home/wangchong/ai-hub/config/secret"));
        assertFalse(service.writablePath("/home/wangchong/projects/ai-development-hub/pom.xml"));
    }

    @Test
    @DisplayName("前缀相同但不是子路径的目录名要拒绝")
    void rejectSiblingWithSamePrefix() {
        // /home/wangchong/ai-hub/identity-backup 不是 /home/wangchong/ai-hub/identity 的子路径
        assertFalse(service.writablePath("/home/wangchong/ai-hub/identity-backup/x.md"));
    }

    @Test
    @DisplayName("各种畸形输入不能抛异常，只能返回 false")
    void malformedInputIsRejectedNotThrown() {
        assertFalse(service.writablePath(null));
        assertFalse(service.writablePath(""));
        assertFalse(service.writablePath("   "));
    }

    @Test
    @DisplayName("相对路径一律拒绝")
    void rejectRelative() {
        assertEquals(false, service.writablePath("identity/profile.md"));
        assertEquals(false, service.writablePath("./profile.md"));
    }
}
