package com.aihub.system.tool;

import com.aihub.common.ToolBox;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 小明手上的工具清单与分发。
 *
 * <p>它自己实现联网的三个能力（搜索 / 抓网页 / 天气），并把
 * {@code dispatch_agent} 这类"要别的模块才做得了"的工具委托出去 ——
 * 后者由 {@code hub-channel} 提供（那边要认项目、要建任务）。
 *
 * <p><b>为什么委托清单是 {@code List<ToolBox>} 而不是直接注入某个具体类</b>：
 * hub-system 不能依赖 hub-channel（会成环）。Spring 会把所有实现 {@code ToolBox}
 * 的 bean 注进来，hub-system 不需要知道它们是谁、在哪个模块。
 * 没有实现时列表为空，对话行为与改造前完全一致 —— 这是刻意的降级。
 *
 * <p><b>为什么委托是"每次用的时候才去问"而不是构造时收集一次</b>：
 * {@code ObjectProvider} 在构造器里求值会提前初始化别的模块的 bean，
 * 而这个类本身也是 {@code ToolBox} —— 一旦对方反过来依赖 hub-system，
 * 就会在启动时撞上循环依赖。改成 {@code tools()} / {@code execute()} 里按需取，
 * 那时所有 bean 都已就绪，且每次取到的都是最新集合。
 *
 * <p><b>为什么标 {@code @Primary}</b>：{@code ToolBox} 有好几个实现（我自己，
 * 加上 hub-channel 里的派活工具）。{@code CommandService} 用
 * {@code ObjectProvider#getIfAvailable()} 取"唯一的那个"，两个实现时会抛
 * {@code NoUniqueBeanDefinitionException}（实测：一开口就报
 * "expected single matching bean but found 2: agentToolBox,dispatchTool"，
 * 整条对话直接失败）。把聚合器标成 primary，取到的永远是能看见全部工具的那一个 ——
 * 其他实现在我这里被 {@code orderedStream()} 收集进去，不丢。
 */
@Component
@org.springframework.context.annotation.Primary
public class AgentToolBox implements ToolBox {

    private static final Logger log = LoggerFactory.getLogger(AgentToolBox.class);

    private final WebTools web;

    /** 其他模块提供的工具（派活等）。按需解析，见类注释。 */
    private final ObjectProvider<ToolBox> others;

    /**
     * 代理配置。默认沿用 {@code aihub.git.proxy} —— 与「注册项目时从远程拉取」
     * 共用同一个，避免用户面对"git 能 clone 但搜不到东西"这种解释不清的问题。
     * 想单独换可以设 {@code hub.tool.proxy}。
     */
    private final String proxy;

    public AgentToolBox(WebTools web,
                        ObjectProvider<ToolBox> others,
                        @Value("${hub.tool.proxy:${aihub.git.proxy:}}") String proxy) {
        this.web = web;
        this.others = others;
        this.proxy = proxy;
    }

    /** 除自己以外的所有工具来源。 */
    private List<ToolBox> delegates() {
        List<ToolBox> out = new ArrayList<>();
        others.orderedStream()
                .filter(b -> !(b instanceof AgentToolBox))
                .forEach(out::add);
        return out;
    }

    @Override
    public List<ToolSpec> tools() {
        List<ToolSpec> all = new ArrayList<>();
        all.add(new ToolSpec("web_search",
                "搜索互联网，返回标题、网址和摘要。"
                        + "凡是你的训练数据里没有的、实时的、需要联网才能知道的事（新闻、"
                        + "某产品最新版本、某个报错的解法、某个公司或项目的信息），都先调这个。"
                        + "不要凭空回答，也不要先问用户「需要我查吗」。",
                """
                {"type":"object","properties":{
                  "query":{"type":"string","description":"搜索关键词，像在浏览器里输入的那样"}
                },"required":["query"]}"""));
        all.add(new ToolSpec("fetch_url",
                "打开一个具体网址，读取网页正文。已经用 web_search 找到链接、"
                        + "或者用户直接给了网址时用它。返回纯文本，已去掉 HTML 标签。",
                """
                {"type":"object","properties":{
                  "url":{"type":"string","description":"完整网址，必须以 http:// 或 https:// 开头"}
                },"required":["url"]}"""));
        all.add(new ToolSpec("weather",
                "查某个城市当前的天气。用户问天气时直接调这个，不要说自己没有联网能力。",
                """
                {"type":"object","properties":{
                  "city":{"type":"string","description":"城市名，中文或拼音都行，如 常州 / Changzhou"}
                },"required":["city"]}"""));
        for (ToolBox d : delegates()) {
            all.addAll(d.tools());
        }
        return all;
    }

    @Override
    public String execute(String name, String arguments) {
        long start = System.currentTimeMillis();
        String result;
        try {
            result = route(name, arguments);
        } catch (RuntimeException e) {
            // 工具内部异常绝不能让对话挂掉 —— 把原因交给模型，让它自己决定怎么说
            log.warn("工具 {} 执行异常：{}", name, e.getMessage());
            result = "工具「" + name + "」执行出错：" + e.getMessage();
        }
        log.info("工具 {} 完成，耗时 {}ms，返回 {} 字", name,
                System.currentTimeMillis() - start, result == null ? 0 : result.length());
        // 结果也打出来。只记长度的话，出了问题（比如派活被拦）要反复重跑才能看到
        // 模型到底收到了什么 —— 而模型接下来怎么回答，完全取决于这段话。
        log.info("工具 {} 返回内容：{}", name, result);
        return result == null ? "（工具没有返回内容）" : result;
    }

    private String route(String name, String arguments) {
        JsonNode args = web.json(arguments);
        if (name == null) {
            return "没有指定工具名。";
        }
        switch (name) {
            case "web_search":
                return web.search(WebTools.str(args, "query"), proxy);
            case "fetch_url":
                return web.fetch(WebTools.str(args, "url"), proxy);
            case "weather":
                return web.weather(WebTools.str(args, "city"), proxy);
            default:
                // 交给其他模块（派活等）。找不到才算真出错 —— 模型可能幻觉出不存在的工具名
                for (ToolBox d : delegates()) {
                    for (ToolSpec s : d.tools()) {
                        if (s.name().equals(name)) {
                            return d.execute(name, arguments);
                        }
                    }
                }
                return "没有叫「" + name + "」的工具。可用的有："
                        + String.join("、", tools().stream().map(ToolSpec::name).toList());
        }
    }
}
