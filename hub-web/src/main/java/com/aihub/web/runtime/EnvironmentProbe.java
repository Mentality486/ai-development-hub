package com.aihub.web.runtime;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 执行环境探测：把 JDK / Maven / Node / Git 的实际情况如实查出来。
 *
 * <p><b>为什么需要它</b>：需求要求按项目的 {@code jdkVersion} 注入 JAVA_HOME，
 * 而本机是双 JDK 共存（Hub 跑 21，明景 PMS 要 17）。任务失败时最常见的原因是
 * "JDK 17 其实没装"或"解析到的路径是个软链但目标是坏的"，这两种情况光看配置看不出来，
 * 必须真跑一次 {@code java -version} 才算数。
 *
 * <p>探测只看"实际能不能执行"，不看配置文件怎么写 —— 与 Agent 发现那条原则一致：
 * 有文件不等于能用，能用不等于版本对。
 */
@Component
public class EnvironmentProbe {

    private static final Logger log = LoggerFactory.getLogger(EnvironmentProbe.class);

    /** JDK 安装根目录，扫它找出所有已装的版本。 */
    private static final String JVM_DIR = "/usr/lib/jvm";

    private static final int TIMEOUT_SECONDS = 10;

    public Map<String, Object> probe() {
        Map<String, Object> m = new LinkedHashMap<>();

        Map<String, Object> java = new LinkedHashMap<>();
        java.put("defaultVersion", firstLine(run("java", "-version")));
        java.put("installed", listJdks());
        m.put("java", java);

        Map<String, Object> maven = new LinkedHashMap<>();
        maven.put("version", firstLine(run("mvn", "-v")));
        maven.put("settingsExists", Files.exists(
                Path.of(System.getProperty("user.home"), ".m2/settings.xml")));
        m.put("maven", maven);

        Map<String, Object> node = new LinkedHashMap<>();
        node.put("version", firstLine(run("node", "-v")));
        node.put("npmVersion", firstLine(run("npm", "-v")));
        m.put("node", node);

        Map<String, Object> git = new LinkedHashMap<>();
        git.put("version", firstLine(run("git", "--version")));
        git.put("userName", firstLine(run("git", "config", "--global", "user.name")));
        git.put("userEmail", firstLine(run("git", "config", "--global", "user.email")));
        m.put("git", git);

        return m;
    }

    /**
     * 列出 {@code /usr/lib/jvm} 下的 JDK。
     *
     * <p>每一项都真跑一次 {@code java -version}：目录存在不代表里面的 java 能执行
     * （实测见过残留的空目录和指向已删版本的软链）。
     */
    private List<Map<String, Object>> listJdks() {
        List<Map<String, Object>> list = new ArrayList<>();
        Path dir = Path.of(JVM_DIR);
        if (!Files.isDirectory(dir)) {
            return list;
        }
        try (Stream<Path> stream = Files.list(dir)) {
            stream.filter(Files::isDirectory).sorted().forEach(d -> {
                Path bin = d.resolve("bin/java");
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", d.getFileName().toString());
                item.put("path", d.toString());
                item.put("executable", Files.isExecutable(bin));
                if (Files.isExecutable(bin)) {
                    item.put("version", firstLine(run(bin.toString(), "-version")));
                }
                list.add(item);
            });
        } catch (IOException e) {
            log.warn("扫描 {} 失败: {}", JVM_DIR, e.getMessage());
        }
        return list;
    }

    /**
     * 按版本号找 JDK 路径。
     *
     * <p>匹配规则：目录名里包含 {@code -17} 这种片段，或 {@code java -version} 的输出里
     * 有 {@code "17.} 这种版本前缀。两条都试是因为目录命名不统一
     * （{@code java-17-openjdk-amd64}、{@code java-1.17.0-openjdk} 都见过）。
     *
     * @return 找到则返回 JAVA_HOME 路径，找不到返回 null（调用方应报错而不是瞎猜）
     */
    public String resolveJavaHome(String version) {
        if (version == null || version.isBlank()) {
            return null;
        }
        String v = version.trim();
        Path dir = Path.of(JVM_DIR);
        if (!Files.isDirectory(dir)) {
            return null;
        }
        try (Stream<Path> stream = Files.list(dir)) {
            return stream.filter(Files::isDirectory)
                    .filter(d -> Files.isExecutable(d.resolve("bin/java")))
                    .filter(d -> {
                        String name = d.getFileName().toString();
                        // 目录名匹配："-" + "17" 这种边界，避免 17 命中 java-170
                        if (name.contains("-" + v) || name.contains("." + v + ".")) {
                            return true;
                        }
                        String ver = firstLine(run(d.resolve("bin/java").toString(), "-version"));
                        return ver.contains("\"" + v + ".") || ver.contains(" " + v + ".");
                    })
                    .map(Path::toString)
                    .findFirst()
                    .orElse(null);
        } catch (IOException e) {
            log.warn("解析 JDK {} 失败: {}", v, e.getMessage());
            return null;
        }
    }

    // ---------------------------------------------------------------- 内部

    /** 跑一条命令，合并 stdout+stderr（java -version 是往 stderr 打的）。 */
    private String run(String... cmd) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!p.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return "(超时)";
            }
            String all = (out + "\n" + err).trim();
            return all.isEmpty() ? "(无输出)" : all;
        } catch (IOException e) {
            return "(不可用: " + e.getMessage() + ")";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "(被中断)";
        }
    }

    private String firstLine(String s) {
        if (s == null || s.isBlank()) {
            return "";
        }
        for (String line : s.split("\n")) {
            if (!line.isBlank()) {
                return line.trim();
            }
        }
        return "";
    }
}
