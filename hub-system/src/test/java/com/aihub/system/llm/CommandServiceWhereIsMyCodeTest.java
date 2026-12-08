package com.aihub.system.llm;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「我的代码在哪儿」这一档意图判定。
 *
 * <p><b>来历</b>：用户问「当前代码改动在哪个分支」，规则判不出来，
 * 模型复核判成了 CREATE_TASK —— 于是又开了一张工单，派个 Agent 去 git 里查，
 * 而 {@code hub_task.branch_name} / {@code commit_sha} / {@code merge_status}
 * 三列里本来就写着答案。用户的评价是「问我一个问题又开一个工单给我回答」。
 *
 * <p>所以这组用例守两个方向：
 * <ul>
 *   <li><b>该答的答</b>：真的在问"代码在哪"，必须判 QUERY。</li>
 *   <li><b>该干的还得干</b>：「开个新分支改登录」「把 dev 合并到 master」
 *       里同样有「分支」「合并」，但那是要动手的活 —— 判成查询就变成
 *       "回一段概况、什么也没做"，用户以为派下去了，这种静默失败比报错难查。</li>
 * </ul>
 */
class CommandServiceWhereIsMyCodeTest {

    private final CommandService service = new CommandService(null, null, null, null, null);

    @Test
    @DisplayName("问代码在哪儿：判 QUERY，不派人")
    void whereIsMyCodeIsAQuery() {
        for (String s : new String[]{
                "当前代码改动在哪个分支",
                "它改在哪个分支上",
                "这次改动在什么分支",
                "合并没有",
                "合并了吗",
                "提交了吗",
                "提交没有",
                "推到哪了"
        }) {
            assertEquals(CommandService.Intent.QUERY, service.detect(s).intent(),
                    "应判为查询（答案就在库里，不该派人）：" + s
                            + "，实际原因：" + service.detect(s).reason());
        }
    }

    @Test
    @DisplayName("要动手的活不能被「分支/合并/提交」这几个词抢成查询")
    void branchWordsInImperativesStayWork() {
        // 这里断言的是"不能是 QUERY"，而不是"必须是 CREATE_TASK"。
        //
        // 差别很实在：判成 CHAT 时消息还会进模型，模型手上有 dispatch_agent，
        // 它自己可以决定派人；而判成 QUERY 会直接返回一段现成的任务概况，
        // **模型根本没机会看到这句话**，于是"开个新分支改登录"变成
        // "任务概况：共 12 个…"，什么也没发生，用户以为派下去了。
        // 所以新规则的红线是"不许把它降级成查询"，而不是"必须自己认出这是派活"。
        for (String s : new String[]{
                "开个新分支改登录",
                "把 dev 合并到 master",
                "提交一下代码",
                "帮我建一个分支叫 feature-login"
        }) {
            CommandService.IntentResult r = service.detect(s);
            assertNotEquals(CommandService.Intent.QUERY, r.intent(),
                    "判成查询会让这句话进不了模型，等于静默吞掉：" + s + "，实际原因：" + r.reason());
        }
    }

    @Test
    @DisplayName("只在有疑问标记时才判查询：光说「分支」两个字不够")
    void bareBranchWordIsNotAQuery() {
        // 没有疑问标记、也没有动作词 —— 既不派活也不当查询，按聊天处理。
        // 判成 QUERY 会让它回一段通用任务概况，答非所问。
        CommandService.IntentResult r = service.detect("分支");
        assertEquals(CommandService.Intent.CHAT, r.intent(), "实际原因：" + r.reason());
    }

    @Test
    @DisplayName("原因里写清是哪条规则命中的，便于在日志里复盘")
    void reasonExplainsTheRule() {
        CommandService.IntentResult r = service.detect("当前代码改动在哪个分支");
        assertTrue(r.reason().contains("问代码在哪儿"), "实际原因：" + r.reason());
    }
}
