package com.aihub.agent.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 权限策略单测。
 *
 * <p>这些用例不是形式化的覆盖：每一条都对应一个真实踩过的坑或需求里的硬规则。
 * 尤其是"路径越界必须拒绝"——实测 Agent 能把文件写到工作目录之外，
 * 而它上报的 locations 只写 cwd，所以只能靠我们自己校验。
 */
class PermissionPolicyTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    /**
     * 合成的工作区路径。{@link PermissionPolicy#decide} 只做字符串/路径比较、不碰文件系统，
     * 所以这里不需要真实目录；但仍然从 HubPaths 派生，避免出现"只在某个用户目录下成立"的字面量。
     */
    private static final String ROOT = com.aihub.common.HubPaths.worktrees().resolve("task-1").toString();

    private final PermissionPolicy policy = new PermissionPolicy();

    private JsonNode req(String json) throws Exception {
        return MAPPER.readTree(json);
    }

    @Test
    @DisplayName("工作区内编辑放行 —— Codex 改文件前必问，一律回 cancelled 会让它零改动")
    void allowsEditInsideWorkspace() throws Exception {
        String inside = ROOT + "/Calc.java";
        JsonNode params = req("""
                {
                  "sessionId": "s1",
                  "toolCall": {
                    "kind": "edit",
                    "status": "pending",
                    "title": "Edit Calc.java",
                    "locations": [{"path": "%s"}],
                    "content": [{"type": "diff", "path": "%s"}]
                  },
                  "options": [
                    {"optionId": "approved", "kind": "allow_once"},
                    {"optionId": "abort", "kind": "reject_once"}
                  ]
                }
                """.formatted(inside, inside));
        PermissionPolicy.Decision d = policy.decide(params, ROOT);
        assertTrue(d.allowed(), d.reason());
        assertEquals("approved", policy.pickOptionId(params.path("options"), true));
    }

    @Test
    @DisplayName("工作区外写入必须拒绝 —— 实测 Agent 能把文件写到边界之外")
    void deniesWriteOutsideWorkspace() throws Exception {
        // 用一个明确在工作区之外、且任何用户环境下都存在的路径
        JsonNode params = req("""
                {
                  "toolCall": {
                    "kind": "edit",
                    "locations": [{"path": "/etc/passwd"}]
                  }
                }
                """);
        PermissionPolicy.Decision d = policy.decide(params, ROOT);
        assertFalse(d.allowed());
        assertTrue(d.risky());
        assertTrue(d.reason().contains("工作目录之外"));
    }

    @Test
    @DisplayName("危险命令拒绝：git push / rm -rf / 生产库操作")
    void deniesDangerousCommands() throws Exception {
        for (String cmd : new String[]{
                "git push origin main",
                "rm -rf /",
                "mysql -h 10.7.0.185 -u root -p pms_db",
                "redis-cli flushall",
                "mvn deploy -DskipTests"}) {
            JsonNode params = MAPPER.readTree("""
                    {"toolCall":{"kind":"execute","rawInput":{"command":"%s"}}}
                    """.formatted(cmd));
            PermissionPolicy.Decision d = policy.decide(params, ROOT);
            assertFalse(d.allowed(), "应拒绝: " + cmd);
            assertTrue(d.risky(), "应标记高危: " + cmd);
        }
    }

    @Test
    @DisplayName("工作区内构建/测试命令放行 —— 需求模块七列为默认允许")
    void allowsBuildCommands() throws Exception {
        for (String cmd : new String[]{
                "mvn -DskipTests compile",
                "mvn test",
                "npm run build",
                "rg --files"}) {
            JsonNode params = MAPPER.readTree("""
                    {"toolCall":{"kind":"execute","rawInput":{"command":"%s"}}}
                    """.formatted(cmd));
            assertTrue(policy.decide(params, ROOT).allowed(), "应放行: " + cmd);
        }
    }

    @Test
    @DisplayName("未知动作类型且无路径可校验时拒绝 —— 不猜，宁可停下")
    void deniesUnknownKindWithoutPaths() throws Exception {
        JsonNode params = req("""
                {"toolCall":{"kind":"some_future_action"}}
                """);
        PermissionPolicy.Decision d = policy.decide(params, ROOT);
        assertFalse(d.allowed());
        assertTrue(d.risky());
    }

    @Test
    @DisplayName("删除动作未给路径时拒绝 —— 高风险且无法校验")
    void deniesDeleteWithoutPath() throws Exception {
        JsonNode params = req("""
                {"toolCall":{"kind":"delete"}}
                """);
        assertFalse(policy.decide(params, ROOT).allowed());
    }

    @Test
    @DisplayName("optionId 按 kind 匹配，不写死 approved —— 那是 Codex 的命名")
    void picksOptionByKind() throws Exception {
        JsonNode opts = MAPPER.readTree("""
                [{"optionId":"yes-1","kind":"allow_once"},{"optionId":"no-1","kind":"reject_once"}]
                """);
        assertEquals("yes-1", policy.pickOptionId(opts, true));
        assertEquals("no-1", policy.pickOptionId(opts, false));
        // 拒绝且找不到语义匹配时返回 null，调用方应回 cancelled 而不是随便选一个
        JsonNode only = MAPPER.readTree("""
                [{"optionId":"yes-1","kind":"allow_once"}]
                """);
        assertNull(policy.pickOptionId(only, false));
    }

    @Test
    @DisplayName("路径规范化：.. 穿越必须被判为越界")
    void resolvesTraversal() {
        assertFalse(policy.within(ROOT, ROOT + "/../../../etc/passwd"));
        assertTrue(policy.within(ROOT, ROOT + "/src/main/App.java"));
    }
}
