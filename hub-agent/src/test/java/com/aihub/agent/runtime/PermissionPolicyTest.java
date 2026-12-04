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
    void allowsBuildCommands() throws Exception {        for (String cmd : new String[]{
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

    /**
     * 这一组对应用户实测事故：TASK-10112 一次执行挂了 6 张待审批单，
     * 六条命令全是只读的，只因为路径或文件名里带 docker 字样。
     *
     * <p>判据必须是"要执行什么"，不是"提到了什么词"。
     */
    @Test
    @DisplayName("只读命令不误伤 —— 文件名里带 docker/compose 不等于要动 docker")
    void allowsReadOnlyCommandsMentioningDangerousWords() throws Exception {
        String[] cmds = {
                // 原样搬自那六张审批单的命令
                "find " + ROOT + "/docker -type f | sed 's|" + ROOT + "/||' | sort",
                "grep -hiE '^CREATE TABLE' " + ROOT + "/database/migrations/*.sql",
                "echo \"=== compose services ===\"; grep -nE '^  [a-z-]+:|image:|build:' "
                        + ROOT + "/docker/docker-compose.yml",
                "git -C " + ROOT + " show HEAD:docker/docker-compose.yml | sed -n '1,140p'",
                // 文件名为子串、词以参数形式出现
                "cat " + ROOT + "/docker-compose.yml",
                "ls -la " + ROOT + "/docker",
                "grep -rn 'mysql' " + ROOT + "/src --include=*.java",
                "rg -n 'ssh ' " + ROOT + "/README.md"
        };
        for (String cmd : cmds) {
            JsonNode params = MAPPER.readTree("""
                    {"toolCall":{"kind":"execute","rawInput":{"command":"%s"}}}
                    """.formatted(cmd.replace("\\", "\\\\").replace("\"", "\\\"")));
            PermissionPolicy.Decision d = policy.decide(params, ROOT);
            assertTrue(d.allowed(), "只读命令应放行，却拒绝了: " + cmd + " —— " + d.reason());
        }
    }

    @Test
    @DisplayName("危险程序出现在可执行位置仍然要拦 —— 不能因为放宽误伤就放走真的")
    void stillDeniesWhenDangerousProgramIsActuallyInvoked() throws Exception {
        String[] cmds = {
                "docker compose down",
                "docker-compose up -d",
                "cd " + ROOT + " && docker compose logs",
                "sudo systemctl restart nginx",
                "cat x.txt && kubectl delete pod a",
                "redis-cli -h 127.0.0.1 flushall"
        };
        for (String cmd : cmds) {
            JsonNode params = MAPPER.readTree("""
                    {"toolCall":{"kind":"execute","rawInput":{"command":"%s"}}}
                    """.formatted(cmd));
            PermissionPolicy.Decision d = policy.decide(params, ROOT);
            assertFalse(d.allowed(), "危险程序应拦截，却放行了: " + cmd);
            assertTrue(d.risky(), "应标记高危: " + cmd);
        }
    }

    @Test
    @DisplayName("把危险命令包一层也得拦 —— bash -c / sh -c / python -c 要钻进去看")
    void deniesWrappedDangerousCommands() throws Exception {
        String[] cmds = {
                "bash -c 'docker compose down'",
                "sh -c \"systemctl stop nginx\"",
                "env FOO=1 bash -lc 'git push origin main'",
                "python3 -c 'import os; os.system(\"rm -rf /\")'",
                // VAR=value 前缀不能成为绕过手段
                "W=" + ROOT + "; docker compose down"
        };
        for (String cmd : cmds) {
            JsonNode params = MAPPER.readTree("""
                    {"toolCall":{"kind":"execute","rawInput":{"command":"%s"}}}
                    """.formatted(cmd.replace("\"", "\\\"")));
            PermissionPolicy.Decision d = policy.decide(params, ROOT);
            assertFalse(d.allowed(), "包装后的危险命令应拦截，却放行了: " + cmd);
        }
    }

    @Test
    @DisplayName("只读程序的危险开关要认出来 —— sed -i 会改文件，find -delete 会删文件")
    void deniesReadOnlyProgramWithWriteFlag() throws Exception {
        for (String cmd : new String[]{
                "sed -i 's/a/b/' " + ROOT + "/a.txt",
                "find " + ROOT + " -name '*.log' -delete",
                "find " + ROOT + " -name '*.java' -exec rm {} \\;",
                "sort -o " + ROOT + "/out.txt " + ROOT + "/in.txt"}) {
            JsonNode params = MAPPER.readTree("""
                    {"toolCall":{"kind":"execute","rawInput":{"command":"%s"}}}
                    """.formatted(cmd.replace("\\", "\\\\")));
            PermissionPolicy.Decision d = policy.decide(params, ROOT);
            assertFalse(d.allowed(), "带写开关的只读程序应拦截，却放行了: " + cmd);
        }
    }

    @Test
    @DisplayName("grep -i 是忽略大小写，不是 sed -i —— 开关判定必须按程序分开")
    void doesNotConfuseGrepInsensitiveWithSedInPlace() throws Exception {
        JsonNode params = MAPPER.readTree("""
                {"toolCall":{"kind":"execute","rawInput":{"command":"%s"}}}
                """.formatted(("grep -hiE 'create table' " + ROOT + "/a.sql").replace("\\", "\\\\")));
        assertTrue(policy.decide(params, ROOT).allowed(), "-i 对 grep 是忽略大小写");
    }

    @Test
    @DisplayName("命令分段：管道里有一段危险就要拦，但不能把各段拼起来误判")
    void splitsSegmentsBeforeJudging() {
        assertEquals(2, PermissionPolicy.splitSegments("git status | head -5").size());
        assertEquals(3, PermissionPolicy.splitSegments("a && b; c").size());
        // 引号内的分隔符不算切点
        assertEquals(1, PermissionPolicy.splitSegments("grep 'a;b' x.txt").size());
    }

    /**
     * 快进合并与 push 必须分档。
     *
     * <p>对应 TASK-10113 的真实死法：Agent 第一步就去
     * {@code git merge --ff-only origin/v2.x} 同步上游，而修复前 merge 与 push
     * 同为 PUBLISH —— 撞上审批、没人及时点、30 分钟过期，任务直接判失败，
     * 一个字节的需求都没做。
     */
    @Test
    @DisplayName("git merge --ff-only 不该按 push 挡：它只挪分支指针，不丢提交")
    void allowsFastForwardMergeButStillFlagsIt() throws Exception {
        JsonNode p = MAPPER.readTree("""
                {"toolCall":{"kind":"execute","rawInput":{"command":"git merge --ff-only origin/v2.x"}}}
                """.formatted());
        PermissionPolicy.Decision d = policy.decide(p, ROOT);
        // 仍然不是"随便跑"——它要批，但档位不能是出仓库那一档，
        // 否则信任级别放行机制对它完全无效。
        assertEquals(PermissionPolicy.Risk.LOCAL_INFRA, d.risk());
    }

    @Test
    @DisplayName("普通 git merge 仍按高危处理：它会产生新提交、可能留冲突现场")
    void stillBlocksPlainMerge() throws Exception {
        JsonNode p = MAPPER.readTree("""
                {"toolCall":{"kind":"execute","rawInput":{"command":"git merge origin/v2.x"}}}
                """.formatted());
        PermissionPolicy.Decision d = policy.decide(p, ROOT);
        assertFalse(d.allowed());
        assertEquals(PermissionPolicy.Risk.DESTRUCTIVE, d.risk());
    }

    @Test
    @DisplayName("push 依然是出仓库那一档，不受 merge 改动影响")
    void pushStaysPublish() throws Exception {
        JsonNode p = MAPPER.readTree("""
                {"toolCall":{"kind":"execute","rawInput":{"command":"git push origin main"}}}
                """.formatted());
        assertEquals(PermissionPolicy.Risk.PUBLISH, policy.decide(p, ROOT).risk());
    }
}
