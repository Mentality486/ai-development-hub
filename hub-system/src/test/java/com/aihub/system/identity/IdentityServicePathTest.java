package com.aihub.system.identity;

import com.aihub.common.HubPaths;
import com.aihub.system.entity.HubIdentity;
import com.aihub.system.mapper.HubIdentityMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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

    // 三个 mapper、记忆召回器与项目清单都传 null：这里只测 writablePath() 这个纯路径判断，
    // 不碰数据库也不拼 system prompt。加了新依赖就得同步这里，否则会 NoSuchMethodError。
    //
    // 注意这里必须只有一个构造器。曾经为了"不打扰既有调用点"保留了一个四参重载，
    // 结果 Spring 面对两个构造器又都没有 @Autowired，直接判定"没有默认构造器"启动失败 ——
    // 编译期全绿、单测全绿，只有真正启动才炸。少一个构造器比少一次启动事故便宜。
    private final IdentityService service = new IdentityService(null, null, null, null, null, null);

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

    // ---------------------------------------------------------------- 一人一个 AI 总管

    @Test
    @DisplayName("能写自己那套人格文件")
    void allowOwnUserDir() {
        String mine = IdentityService.userIdentityDir(7L).toString();
        assertTrue(service.writablePathFor(7L, mine + "/profile.md"));
        assertTrue(service.writablePathFor(7L, mine + "/rules.md"));
    }

    @Test
    @DisplayName("能写别的人格文件必须拒绝")
    void rejectOtherUserDir() {
        String theirs = IdentityService.userIdentityDir(8L).toString();
        // 这一条是本次改造的核心安全边界：之前只有一个小明，
        // 路径校验只挡住"身份目录之外"；一人一套之后，同一个目录内部的
        // 越权写入才是真问题 —— 改别人的性格等于冒充别人说话。
        assertFalse(service.writablePathFor(7L, theirs + "/profile.md"));
        assertFalse(service.writablePathFor(7L, theirs + "/rules.md"));
    }

    @Test
    @DisplayName("共享兜底身份（identity 根目录）不属于任何个人，不能被个人接口写")
    void rejectSharedRootFiles() {
        // 存量的小明三份 md 就在根目录下。它们是兜底身份，
        // 若 individual 接口能改，任何用户都能改"所有未绑微信的人"的性格。
        assertFalse(service.writablePathFor(7L, identityDir + "/profile.md"));
        assertFalse(service.writablePathFor(7L, identityDir + "/rules.md"));
    }

    @Test
    @DisplayName("user 目录里带 .. 穿越到根目录也必须拒绝")
    void rejectEscapeFromUserDir() {
        String mine = IdentityService.userIdentityDir(7L).toString();
        assertFalse(service.writablePathFor(7L, mine + "/../../profile.md"));
        assertFalse(service.writablePathFor(7L, mine + "/../../users/8/profile.md"));
    }

    @Test
    @DisplayName("userId 为空时个人接口一律拒绝（宁可写不进去，也不能放过）")
    void rejectNullUser() {
        assertFalse(service.writablePathFor(null, identityDir + "/profile.md"));
        assertFalse(service.writablePathFor(null, IdentityService.userIdentityDir(7L) + "/profile.md"));
    }

    // ---------------------------------------------------------------- 兜底身份的退路

    @Test
    @DisplayName("没有系统级兜底身份时 current() 退回最早那条 ACTIVE，而不是 null")
    void currentFallsBackWhenNoSystemDefault() {
        // 这条守的是一个真实事故：V19 把唯一的小明判给了 admin，
        // 之后 selectSystemDefault()（要求 user_id IS NULL）恒为 null。
        // current() 返回 null 不报错，只表现为"新用户的 AI 总管没有模型"
        // 和"共享口令入口没有 system prompt"—— 一说话才错，最难查。
        HubIdentityMapper mapper = org.mockito.Mockito.mock(HubIdentityMapper.class);
        HubIdentity earliest = new HubIdentity();
        earliest.setId(1L);
        earliest.setEmployeeNo("AI-0001");
        earliest.setLlmProvider("magpie");
        earliest.setLlmModel("group/never-stuck");
        org.mockito.Mockito.when(mapper.selectSystemDefault()).thenReturn(null);
        org.mockito.Mockito.when(mapper.selectEarliestActive()).thenReturn(earliest);

        IdentityService svc = new IdentityService(mapper, null, null, null, null, null);
        HubIdentity got = svc.current();
        assertNotNull(got, "systemDefault 为空时必须退回 earliestActive，不能返回 null");
        assertEquals("group/never-stuck", got.getLlmModel());
    }

    @Test
    @DisplayName("真的一个身份都没有时 current() 返回 null 而不是抛异常")
    void currentIsNullWhenTableEmpty() {
        HubIdentityMapper mapper = org.mockito.Mockito.mock(HubIdentityMapper.class);
        org.mockito.Mockito.when(mapper.selectSystemDefault()).thenReturn(null);
        org.mockito.Mockito.when(mapper.selectEarliestActive()).thenReturn(null);

        IdentityService svc = new IdentityService(mapper, null, null, null, null, null);
        assertNull(svc.current(), "库还没初始化时要返回 null，让调用方判空，而不是崩在启动路径上");
    }
}
