package com.aihub.common;

import java.util.List;

/**
 * 项目清单口子：让"小明"知道自己手上有哪些项目。
 *
 * <p><b>为什么定义在 hub-common</b>：和 {@link MemoryRecaller} 同一个理由。
 * 调用方是 {@code hub-system}（拼 system prompt 时要列出项目），
 * 实现方是 {@code hub-project}（数据在 hub_project 表里）。
 * 接口放任一方都会造成循环依赖 —— hub-project 已经依赖 hub-common，
 * 若接口放 hub-project，hub-system 就得反过来依赖它，而 hub-system
 * 是最底层的身份模块，不该知道项目表长什么样。
 *
 * <p><b>这张口子补的是一个真实事故</b>：用户在微信里问"你知道 mgiot-pms
 * 项目吗"，小明答"我这边没有 mgiot-pms 的任何记录"。它没有说谎 ——
 * system prompt 里从头到尾就没有项目清单这一节，它确实不知道。
 * 一个 AI 研发总监不认识自己管的项目，这件事本身就说不过去。
 *
 * <p><b>为什么 digest() 直接返回拼好的文本而不是结构化数据</b>：
 * 提示词是有顺序、有取舍的表达（超长要截断、归档的不列、路径要显眼），
 * 这些判断属于"怎么把项目介绍给人看"，是 hub-project 的职责。
 * 让调用方拿结构体自己拼，等于把这段措辞逻辑复制到每个调用方。
 */
public interface ProjectDigest {

    /**
     * 拼好的项目清单文本，可直接追加到 system prompt。
     *
     * <p>没有任何项目时返回空串 —— 调用方据此决定不加这一节，
     * 而不是留一个空标题在提示词里。
     */
    String digest();

    /**
     * 某个用户看得到的项目清单（自己负责的 + 公共的）。
     *
     * <p>需求原话是「每个成员负责的项目不同」。如果所有人都拿到全量清单，
     * 成员的小明会以为 B 项目也是自己能派的，进而把一个改动开在别人的仓库里 ——
     * 而这正是项目归属要防的事。
     *
     * @param userId 系统用户 id；null 表示没有登录态（如 /v1 共享口令），
     *               此时按"公共项目"处理，不泄露任何人的私有项目
     */
    String digest(Long userId);

    /**
     * 当前 ACTIVE 的项目，供路由判"这句话说的是哪个项目"。
     *
     * <p>返回结构化数据而不是文本，因为路由需要拿名字和路径做匹配，
     * 而不是念给人听。
     */
    List<ProjectBrief> activeProjects();

    /** 某个用户能用的 ACTIVE 项目。口径与 {@link #digest(Long)} 一致。 */
    List<ProjectBrief> activeProjects(Long userId);

    /** 路由用的项目摘要。只带匹配与展示需要的字段，不把整张表搬过来。 */
    record ProjectBrief(Long id, String projectNo, String name,
                        String projectType, String localPath, String techStack) {
    }

    /** 空实现：没有 hub-project 模块时用它兜底，避免调用方处处判 null。 */
    ProjectDigest NONE = new ProjectDigest() {
        @Override
        public String digest() {
            return "";
        }

        @Override
        public String digest(Long userId) {
            return "";
        }

        @Override
        public List<ProjectBrief> activeProjects() {
            return List.of();
        }

        @Override
        public List<ProjectBrief> activeProjects(Long userId) {
            return List.of();
        }
    };
}
