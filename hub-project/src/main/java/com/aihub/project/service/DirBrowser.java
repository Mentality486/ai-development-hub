package com.aihub.project.service;

import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;

/**
 * 给「注册项目」的目录选择器用：列出一个目录下的子目录。
 *
 * <p><b>为什么只允许看 home 之下</b>：这个接口的用途是挑项目目录，不是文件管理器。
 * 如果从 {@code /} 起浏览，任何有 {@code project:view} 的人都能顺着把
 * {@code /etc}、{@code /root}、别人的 home 枚举一遍 —— 项目可见性和操作系统
 * 可见性是两件事，不该因为"能看项目列表"就顺带拿到"能看整个文件系统"。
 * 用户真要往别处放，直接在输入框里手打路径即可（那条路只走
 * {@link WslPath#normalize}，不受这里限制）。
 *
 * <p><b>为什么只列目录不列文件</b>：选的是"项目根目录"，列出文件只会让
 * 几百个 class 文件把对话框刷满，反而找不到目标。
 */
@Service
public class DirBrowser {

    /** 一次最多返回多少个子目录。超大目录（如 node_modules 上层）不截断会卡住浏览器。 */
    private static final int MAX_ENTRIES = 500;

    /**
     * 浏览起点。默认用户主目录；用 {@code aihub.browseRoot} 可改，
     * 方便把项目都放在 {@code /data/projects} 这类位置的机器。
     */
    private final Path root;

    public DirBrowser(@org.springframework.beans.factory.annotation.Value("${aihub.browse-root:}") String browseRoot) {
        String home = System.getProperty("user.home", "/root");
        String configured = browseRoot == null ? "" : browseRoot.strip();
        this.root = Path.of(configured.isEmpty() ? home : configured).toAbsolutePath().normalize();
    }

    /**
     * 列目录。
     *
     * @param raw 要看的目录；空 = 从根（{@link #root}）开始
     * @return {@code path} 当前目录、{@code parent} 上级（已在根时是 null）、
     *         {@code root} 浏览根、{@code dirs} 子目录列表、{@code message} 需要说明的情况
     */
    public Map<String, Object> browse(String raw) {
        Path dir = (raw == null || raw.isBlank()) ? root : Path.of(raw.strip()).toAbsolutePath().normalize();

        // 越界检查放在列目录之前：越界就该直接拒绝，而不是先读到内容再判断
        if (!dir.startsWith(root)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "只能浏览 " + root + " 之下的目录。要给项目换位置，"
                            + "请在路径框里直接输入完整路径，或调整后端的 aihub.browse-root 配置。");
        }
        if (!Files.exists(dir)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "目录不存在：" + dir);
        }
        if (!Files.isDirectory(dir)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "这是一个文件，不是目录：" + dir);
        }

        List<Map<String, Object>> dirs = new ArrayList<>();
        boolean truncated = false;
        try (Stream<Path> s = Files.list(dir)) {
            // 注意必须包一层 new ArrayList：Stream.toList() 返回的是不可变列表，
            // 直接对它 sort 会抛 UnsupportedOperationException（这个坑当场踩过一次）
            List<Path> children = new ArrayList<>(s.toList());
            // 先按名字排序再截断，否则截断结果随文件系统返回顺序变，看起来像"目录偶尔少了几个"
            children.sort(Comparator.comparing(p -> p.getFileName().toString().toLowerCase()));
            for (Path child : children) {
                if (dirs.size() >= MAX_ENTRIES) {
                    truncated = true;
                    break;
                }
                if (!Files.isDirectory(child)) {
                    continue;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", child.getFileName().toString());
                item.put("path", child.toString());
                // 前端据此打「已经是 Git 仓库」的标记 —— 用户一眼就能看出
                // 哪个目录可以直接注册、哪个还需要先克隆
                item.put("git", Files.exists(child.resolve(".git")));
                dirs.add(item);
            }
        } catch (IOException e) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "读不了目录 " + dir + "（" + e.getMessage() + "）");
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("path", dir.toString());
        out.put("parent", dir.equals(root) ? null : dir.getParent().toString());
        out.put("root", root.toString());
        out.put("dirs", dirs);
        if (truncated) {
            out.put("message", "目录太多，只显示前 " + MAX_ENTRIES + " 个。请直接输入路径。");
        }
        return out;
    }
}
