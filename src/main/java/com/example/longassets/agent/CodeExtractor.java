package com.example.longassets.agent;

import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从 LLM 步骤产出里抽代码文件。
 *
 * 路径解析优先级（每个 block 逐个试，第一个命中的返回）：
 *  1. INLINE-COMMENT  block 内首 N 行的 5 种路径声明格式
 *  2. CONTEXT-BEFORE   围栏**上方** 200 字符内搜路径
 *  3. PACKAGE-CLASS    Java/Kotlin 专用（package + class）
 *  4. EXPORT-NAME      TS/JS：export class/function/const
 *  5. TYPE-NAME        任何 lang 的 class/interface/enum/object
 *  6. STEP-DESC        步骤描述里搜路径
 *  7. FALLBACK         generated/{stepId}-{idx}.{ext}  (绝不互相覆盖)
 */
@Slf4j
public class CodeExtractor {

    // 围栏代码块（支持 ``` 和 ~~~）
    private static final Pattern FENCE = Pattern.compile(
            "(?:`{3,}|~{3,})([a-zA-Z0-9_+\\-#.]*)\\s*\\n(.*?)(?:`{3,}|~{3,})",
            Pattern.DOTALL);

    // 首 5 行内的强路径声明（6 种格式，按顺序匹配）
    private static final List<PathHint> PATH_HINTS = List.of(
            new PathHint("FILE-COLON",  Pattern.compile("^\\s*//\\s*FILE\\s*:\\s*([\\w./\\-]+\\.[a-zA-Z0-9]+)\\s*$",   Pattern.MULTILINE | Pattern.CASE_INSENSITIVE)),
            new PathHint("AT-FILE",     Pattern.compile("^\\s*//\\s*@file\\s+([\\w./\\-]+\\.[a-zA-Z0-9]+)\\s*$",         Pattern.MULTILINE | Pattern.CASE_INSENSITIVE)),
            new PathHint("DOUBLESLASH", Pattern.compile("^\\s*//\\s*([\\w./\\-]+\\.[a-zA-Z0-9]+)\\s*$",                    Pattern.MULTILINE)),
            new PathHint("PYTHON",      Pattern.compile("^\\s*#\\s*(?:FILE\\s*:\\s*)?([\\w./\\-]+\\.[a-zA-Z0-9]+)\\s*$", Pattern.MULTILINE | Pattern.CASE_INSENSITIVE)),
            new PathHint("HTML-COMMENT",Pattern.compile("^\\s*<!--\\s*FILE\\s*:\\s*([\\w./\\-]+\\.[a-zA-Z0-9]+)\\s*-->\\s*$", Pattern.MULTILINE | Pattern.CASE_INSENSITIVE)),
            // 块内任意行的 // File: xxxx 或 # File: xxxx
            new PathHint("INLINE-LOOSE",Pattern.compile("(?m)^\\s*(?://|#|<!--)\\s*(?:File|FILE|file|@file|Path|PATH)\\s*[:=]\\s*([\\w./\\-]+\\.[a-zA-Z0-9]+)\\s*(?:-->)?\\s*$"))
    );

    // markdown 风格：`**File: path**` / `**Path: path**`
    private static final Pattern MD_BOLD_PATH = Pattern.compile(
            "\\*\\*(?:File|Path|文件|路径|路径为|文件为)\\s*[:：]?\\s*[`']?([\\w./\\-]+\\.[a-zA-Z0-9]+)[`']?\\*\\*");

    // markdown 标题：`### src/main.ts` 或 `## src/main.ts` 或 `# src/main.ts`
    private static final Pattern MD_HEADING_PATH = Pattern.compile(
            "(?m)^#{1,6}\\s+[`']?([\\w./\\-]+\\.[a-zA-Z0-9]+)[`']?\\s*$");

    // markdown 列表：`- src/main.ts` 或 `* src/main.ts` 或 `1. src/main.ts`
    private static final Pattern MD_LIST_PATH = Pattern.compile(
            "(?m)^\\s*(?:[-*+]\\s+|\\d+\\.\\s+)([`']?)([\\w./\\-]+\\.[a-zA-Z0-9]+)\\1\\s*$");

    // 围栏上方窗口里搜路径（保守：只接受 2+ 段路径）
    private static final Pattern CONTEXT_PATH = Pattern.compile(
            "(?<![`])\\b((?:[\\w][\\w\\-]*\\.)+[a-zA-Z0-9]{1,5})(?![`])");

    // 围栏上方窗口里搜带反引号包裹的路径
    private static final Pattern CONTEXT_PATH_BACKTICK = Pattern.compile(
            "`([\\w./\\-]+\\.[a-zA-Z0-9]+)`");

    // package / class / export
    private static final Pattern PACKAGE_DECL = Pattern.compile("package\\s+([\\w.]+)\\s*;");
    private static final Pattern TYPE_DECL = Pattern.compile(
            "(?:public\\s+)?(?:class|interface|enum|record|object|trait)\\s+(\\w+)");
    private static final Pattern EXPORT_DECL = Pattern.compile(
            "export\\s+(?:default\\s+)?(?:class|function|const|interface|type|enum|let|var)\\s+(\\w+)");

    // 步骤描述里搜路径
    private static final Pattern DESC_PATH = Pattern.compile(
            "(?<![`])\\b((?:[\\w][\\w\\-]*\\.)+[a-zA-Z0-9]{1,5})(?![`])");

    // lang 后缀映射
    private static final Map<String, String> LANG_EXT = Map.ofEntries(
            Map.entry("ts", "ts"), Map.entry("typescript", "ts"),
            Map.entry("js", "js"), Map.entry("javascript", "js"),
            Map.entry("vue", "vue"),
            Map.entry("java", "java"),
            Map.entry("kt", "kt"), Map.entry("kotlin", "kt"),
            Map.entry("py", "py"), Map.entry("python", "py"),
            Map.entry("json", "json"),
            Map.entry("yaml", "yml"), Map.entry("yml", "yml"),
            Map.entry("xml", "xml"),
            Map.entry("html", "html"),
            Map.entry("css", "css"), Map.entry("scss", "scss"), Map.entry("less", "less"),
            Map.entry("sh", "sh"), Map.entry("bash", "sh"), Map.entry("shell", "sh"),
            Map.entry("sql", "sql"),
            Map.entry("md", "md"), Map.entry("markdown", "md"),
            Map.entry("txt", "txt")
    );

    /** 抽 step result 里的所有代码块，返回 CodeFile 列表。 */
    public List<CodeFile> extract(String text, TaskStep step) {
        List<CodeFile> files = new ArrayList<>();
        if (text == null || text.isBlank()) return files;

        // 0. 去掉 <think>...</think> 块（MiniMax-M3 / 多数推理模型会在最前面塞思考过程）
        text = stripThink(text);

        log.info("[CODE EXTRACT] step={} textLen={} (after stripThink) preview=\"{}\"",
                step.getId(), text.length(), preview(text, 120));

        Matcher m = FENCE.matcher(text);
        int blockIdx = 0;
        int emptySkipped = 0;
        while (m.find()) {
            blockIdx++;
            String lang = m.group(1) == null ? "" : m.group(1).trim().toLowerCase();
            String code = m.group(2).trim();
            if (code.isEmpty()) {
                log.info("[CODE BLOCK {}] empty, skip", blockIdx);
                emptySkipped++;
                continue;
            }
            int fenceStart = m.start();
            CodeFile cf = resolvePath(code, lang, step, blockIdx, text, fenceStart);
            files.add(cf);
            log.info("[CODE BLOCK {}] lang={} -> relPath={} ({} bytes, src={}, type={}, pkg={})",
                    blockIdx, lang, cf.relPath(), code.length(),
                    cf.pathSource(), cf.typeName(), cf.pkg());
        }

        // 兜底：整段没有任何围栏 → 把整段当单文件（至少 LLM 输出能被保留）
        if (blockIdx == 0) {
            log.warn("[CODE EXTRACT] step={} 没有 ``` 或 ~~~ 围栏，把整段 result 当单文件兜底", step.getId());
            String lang = sniffLang(text);
            CodeFile cf = resolvePath(text.trim(), lang, step, 1, text, 0);
            files.add(cf);
            log.info("[CODE BLOCK 1-FALLBACK] lang={} -> relPath={} ({} bytes, src={})",
                    lang, cf.relPath(), text.length(), cf.pathSource());
        } else if (emptySkipped > 0) {
            log.info("[CODE EXTRACT] step={} 共 {} 个围栏，跳过 {} 个空的", step.getId(), blockIdx, emptySkipped);
        }

        return files;
    }

    /** 去掉 <think>...</think> / <thinking>...</thinking> / 【思考】... 块 */
    private static String stripThink(String text) {
        if (text == null) return null;
        String t = text;
        // 1) <think>...</think>
        t = t.replaceAll("(?is)<think\\s*>.*?</think\\s*>", "");
        // 2) <thinking>...</thinking>
        t = t.replaceAll("(?is)<thinking\\s*>.*?</thinking\\s*>", "");
        // 3) 单独成段的 "思考：" "分析：" 段落（一直到下一个二级标题或 code fence）
        t = t.replaceAll("(?im)^\\s*(?:思考|分析|推理|Thought|Analysis|Reasoning)\\s*[:：].*?(?=\\n\\s*\\n|\\n```|\\n~~~|\\Z)", "");
        return t.trim();
    }

    /** 路径解析：逐级回退，每级都会打日志 */
    private CodeFile resolvePath(String code, String lang, TaskStep step, int blockIdx,
                                  String fullText, int fenceStart) {
        // 1. 块内首 5 行各种 path hint
        for (PathHint hint : PATH_HINTS) {
            Matcher m = hint.pattern.matcher(code);
            if (m.find()) {
                String path = normalizePath(m.group(1));
                if (isValidPath(path)) {
                    return build(code, lang, path, "INLINE:" + hint.name, null, null);
                }
            }
        }

        // 2. 围栏上文 2000 字符里搜（取**最后**一个 —— 越接近 fence 越像当前文件）
        //    路径策略：markdown 标题 > markdown 加粗 > markdown 列表 > 反引号包裹 > 普通路径
        int ctxStart = Math.max(0, fenceStart - 2000);
        String before = fullText.substring(ctxStart, fenceStart);

        // 2a. markdown 标题 `### src/main.ts`
        String mdHeading = lastMatchGroup(before, MD_HEADING_PATH, 1);
        if (mdHeading != null && isValidPath(mdHeading)) {
            return build(code, lang, mdHeading, "CONTEXT:MD-HEADING", null, null);
        }
        // 2b. markdown 加粗 `**File: src/main.ts**`
        String mdBold = lastMatchGroup(before, MD_BOLD_PATH, 1);
        if (mdBold != null && isValidPath(mdBold)) {
            return build(code, lang, mdBold, "CONTEXT:MD-BOLD", null, null);
        }
        // 2c. markdown 列表 `- src/main.ts`
        String mdList = lastMatchGroup(before, MD_LIST_PATH, 2);
        if (mdList != null && isValidPath(mdList)) {
            return build(code, lang, mdList, "CONTEXT:MD-LIST", null, null);
        }
        // 2d. 反引号包裹 `src/main.ts`
        String ctxPathBt = lastMatchGroup(before, CONTEXT_PATH_BACKTICK, 1);
        if (ctxPathBt != null && isValidPath(ctxPathBt)) {
            return build(code, lang, ctxPathBt, "CONTEXT:BACKTICK", null, null);
        }
        // 2e. 普通路径（保守：2+ 段 + 短扩展名）
        String ctxPath = lastMatch(before, CONTEXT_PATH);
        if (ctxPath != null && isValidPath(ctxPath)) {
            return build(code, lang, ctxPath, "CONTEXT:PLAIN", null, null);
        }

        // 3. Java/Kotlin: package + class
        Matcher pm = PACKAGE_DECL.matcher(code);
        if (pm.find()) {
            String pkg = pm.group(1);
            Matcher tm = TYPE_DECL.matcher(code);
            if (tm.find()) {
                String typeName = tm.group(1);
                String path = pkg.replace('.', '/') + "/" + typeName + ".java";
                return build(code, lang, path, "PACKAGE-CLASS", typeName, pkg);
            }
        }

        // 4. export 声明
        Matcher em = EXPORT_DECL.matcher(code);
        if (em.find()) {
            String typeName = em.group(1);
            String ext = LANG_EXT.getOrDefault(lang, "ts");
            String path = "generated/" + camelToKebab(typeName) + "." + ext;
            return build(code, lang, path, "EXPORT-NAME", typeName, null);
        }

        // 5. 任何 lang 的 type 声明
        Matcher tm2 = TYPE_DECL.matcher(code);
        if (tm2.find()) {
            String typeName = tm2.group(1);
            String ext = LANG_EXT.getOrDefault(lang, "txt");
            String path = "generated/" + typeName + "." + ext;
            return build(code, lang, path, "TYPE-NAME", typeName, null);
        }

        // 6. 步骤描述里搜
        if (step.getDescription() != null) {
            String descPath = lastMatch(step.getDescription(), DESC_PATH);
            if (descPath != null && isValidPath(descPath)) {
                return build(code, lang, descPath, "STEP-DESC", null, null);
            }
        }

        // 7. 兜底（带 blockIdx 避免互相覆盖）
        String ext = LANG_EXT.getOrDefault(lang, "txt");
        String path = "generated/" + step.getId() + "-" + blockIdx + "." + ext;
        return build(code, lang, path, "FALLBACK", null, null);
    }

    private CodeFile build(String code, String lang, String path, String source,
                            String typeName, String pkg) {
        return new CodeFile(path, typeName, pkg, lang, code, source);
    }

    private static String normalizePath(String raw) {
        if (raw == null) return null;
        return raw.replace('\\', '/').trim();
    }

    private static boolean isValidPath(String path) {
        if (path == null || path.isEmpty()) return false;
        if (path.startsWith("/") || path.startsWith("~")) return false;
        if (path.contains("..")) return false;
        int lastDot = path.lastIndexOf('.');
        if (lastDot < 0 || lastDot == path.length() - 1) return false;
        // 必须至少有 1 段目录或文件名
        if (!path.contains("/") && !path.contains(".")) return false;
        // 拒绝明显噪音（被 regex 误匹配的纯数字/单字符）
        if (path.length() < 3) return false;
        return true;
    }

    /** 取一段文本里匹配 pattern 的**最后一个**结果（越靠后越相关） */
    private static String lastMatch(String text, Pattern p) {
        if (text == null) return null;
        Matcher m = p.matcher(text);
        String last = null;
        while (m.find()) {
            String cand = normalizePath(m.group(1));
            if (isValidPath(cand)) last = cand;
        }
        return last;
    }

    /** 同 lastMatch，但显式指定捕获组下标（用于多组正则，比如 markdown 列表有 3 个 group） */
    private static String lastMatchGroup(String text, Pattern p, int groupIdx) {
        if (text == null) return null;
        Matcher m = p.matcher(text);
        String last = null;
        while (m.find()) {
            try {
                String cand = normalizePath(m.group(groupIdx));
                if (isValidPath(cand)) last = cand;
            } catch (Exception ignore) {}
        }
        return last;
    }

    private static String sniffLang(String text) {
        if (text == null) return "txt";
        if (text.contains("<template>") || text.contains("<script setup")) return "vue";
        if (text.contains("package ") && text.contains("class ")) return "java";
        if (text.contains("def ") && text.contains(":")) return "py";
        if (text.contains("import ") && text.contains("from ")) return "ts";
        return "txt";
    }

    private static String camelToKebab(String s) {
        if (s == null || s.isEmpty()) return s;
        return s.replaceAll("([a-z0-9])([A-Z])", "$1-$2").toLowerCase();
    }

    private static String preview(String s, int max) {
        if (s == null) return "";
        s = s.replace('\n', ' ').replace('\r', ' ');
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private record PathHint(String name, Pattern pattern) {}
}
