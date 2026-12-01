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
    private static final String ROOT = "/home/wangchong/ai-hub/worktrees/task-1";

    private final PermissionPolicy policy = new PermissionPolicy();

    private JsonNode req(String json) throws Exception {
        return MAPPER.readTree(json);
    }

    @Test
    @DisplayName("工作区内编辑放行 —— Codex 改文件前必问，一律回 cancelled 会让它零改动")
    void allowsEditInsideWorkspace() throws Exception {
        JsonNode params = req("""
                {
                  "sessionId": "s1",
                  "toolCall": {
                    "kind": "edit",
                    "status": "pending",
                    "title": "Edit Calc.java",
                    "locations": [{"path": "/home/wangchong/ai-hub/worktrees/task-1/Calc.java"}],
                    "content": [{"type": "diff", "path": "/home/wangchong/ai-hub/worktrees/task-1/Calc.java"}]
                  },
                  "options": [
                    {"optionId": "approved", "kind": "allow_once"},
                    {"optionId": "abort", "kind": "reject_once"}
                  ]
                }
                """);
        PermissionPolicy.Decision d = policy.decide(params, ROOT);
        assertTrue(d.allowed(), d.reason());
        assertEquals("approved", policy.pickOptionId(params.path("options"), true));
    }

    @Test
    @DisplayName("工作区外写入必须拒绝 —— 实测 Agent 能把文件写到边界之外")
    void deniesWriteOutsideWorkspace() throws Exception {
        JsonNode params = req("""
                {
                  "toolCall": {
                    "kind": "edit",
                    "locations": [{"path": "/home/wangchong/projects/mgiot-pms/pom.xml"}]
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
                "rm -rf /home/wangchong/projects",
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
        assertFalse(policy.within(ROOT, ROOT + "/../../../projects/mgiot-pms/pom.xml"));
        assertTrue(policy.within(ROOT, ROOT + "/src/main/App.java"));
    }
}
