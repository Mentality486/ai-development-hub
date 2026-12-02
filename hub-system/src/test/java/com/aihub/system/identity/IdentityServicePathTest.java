package com.aihub.system.identity;

import com.aihub.common.HubPaths;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 身份文件的路径校验单测。
 *
 * <p>这条边界很要紧：人格文件由用户在管理后台直接编辑，如果 writeFile 不校验路径，
 * 任何人只要登进后台就能通过这个接口写任意文件 —— 那等于把整台机器的写权限交出去。
 *
 * <p><b>路径全部从 HubPaths 现算，不写字面量</b>：早期这里硬编码
 * {@code /home/wangchong/ai-hub/identity}，本机跑没问题，但根目录一旦可配置
 * （测试用临时目录、部署用 AI_HUB_HOME），字面量就会与实现里的根目录脱节 ——
 * 断言全部失败，而失败原因看起来像"边界校验坏了"，实际只是测试写死了路径。
 */
class IdentityServicePathTest {

    private static Path tmpRoot;
    private static String originalHome;
    private static String identityDir;

    @BeforeAll
    static void redirectHome() throws IOException {
        tmpRoot = Files.createTempDirectory("aihub-identity-test");
        originalHome = System.getProperty(HubPaths.PROPERTY);
        System.setProperty(HubPaths.PROPERTY, tmpRoot.toString());
        identityDir = HubPaths.identity().toString();
    }

    @AfterAll
    static void restoreHome() {
        if (originalHome == null) {
            System.clearProperty(HubPaths.PROPERTY);
        } else {
            System.setProperty(HubPaths.PROPERTY, originalHome);
        }
    }

    // 三个 mapper 与记忆召回器都传 null：这里只测 writablePath() 这个纯路径判断，
    // 不碰数据库也不拼 system prompt。加了新依赖就得同步这里，否则会 NoSuchMethodError。
    private final IdentityService service = new IdentityService(null, null, null, null);

    @Test
    @DisplayName("身份目录下的文件允许写")
    void allowInsideIdentityDir() {
        assertTrue(service.writablePath(identityDir + "/profile.md"));
        assertTrue(service.writablePath(identityDir + "/memory.md"));
    }

    @Test
    @DisplayName(".. 穿越到身份目录之外必须拒绝")
    void rejectTraversal() {
        assertFalse(service.writablePath(identityDir + "/../../projects/x.sh"));
        assertFalse(service.writablePath(identityDir + "/../runtime/hub.pid"));
    }

    @Test
    @DisplayName("身份目录之外的文件一律拒绝")
    void rejectOutside() {
        assertFalse(service.writablePath("/etc/passwd"));
        assertFalse(service.writablePath(tmpRoot + "/config/secret"));
        // 迁移前的硬编码路径现在也属于"外面"，必须拒
        assertFalse(service.writablePath("/home/wangchong/ai-hub/identity/profile.md"));
    }

    @Test
    @DisplayName("前缀相同但不是子路径的目录名要拒绝")
    void rejectSiblingWithSamePrefix() {
        // <identity>-backup 不是 <identity> 的子路径
        assertFalse(service.writablePath(identityDir + "-backup/x.md"));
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
