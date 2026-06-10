package com.example.longassets.agent;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.io.FileOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 递归拆解 + 反思迭代 Agent
 *
 * 主循环：
 *   1) plan()           根据目标生成顶层步骤
 *   2) executeTree()    递归执行：每个步骤先判断是否需要更细拆解，是则拆解后递归，否则直接执行
 *   3) reflect()        反思已执行产出，识别差距
 *   4) 若有补全步骤，将其并入树并回到 2)；否则结束
 *
 * 每次状态变更通过 Sinks.Many 推送给 Controller，SSE 实时回传。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TaskDecompositionAgent {

    private final ChatClient chatClient;
    private final Map<String, String> promptTemplates;

    /** 代码打包输出目录（在 application.yml 里配置：agent.output-dir） */
    @Value("${agent.output-dir:${user.home}/agent-output}")
    private String outputDir;

    /**
     * 异步执行任务并以 Flux 形式推送事件。
     */
    public Flux<AgentEvent> run(AgentRequest request) {
        Sinks.Many<AgentEvent> sink = Sinks.many().unicast().onBackpressureBuffer();

        // 3 个独立参数，分别控制 3 个阶段；外部不传则取字段默认值
        int rawMaxPlanSteps = request.getMaxPlanSteps() == null ? 5 : request.getMaxPlanSteps();
        int rawMaxDepth = request.getMaxDepth() == null ? 3 : request.getMaxDepth();
        int rawMaxReflectRounds = request.getMaxReflectRounds() == null ? 5 : request.getMaxReflectRounds();

        // 防御性夹紧后置为 final（lambda 捕获要求 effectively final）
        final int maxPlanSteps = Math.max(1, Math.min(rawMaxPlanSteps, 20));
        final int maxDepth = Math.max(0, Math.min(rawMaxDepth, 8));
        final int maxReflectRounds = Math.max(1, Math.min(rawMaxReflectRounds, 20));

        log.info("[AGENT START] goal=\"{}\" maxPlanSteps={} maxDepth={} maxReflectRounds={}",
                request.getGoal(), maxPlanSteps, maxDepth, maxReflectRounds);

        AtomicInteger iteration = new AtomicInteger(0);

        // 用于统计耗时（只用于日志/SSE 输出，不再作为终止条件）
        final long startedAt = System.currentTimeMillis();

        // 顶层步骤容器（可被反思补全步骤追加）
        final List<TaskStep> rootSteps = new ArrayList<>();
        final Map<String, TaskStep> allSteps = new HashMap<>(); // id -> step，便于补全追加

        Thread worker = new Thread(() -> {
            try {
                // 防御：Integer 字段如果 Jackson 反序列化后是 null（JSON 显式传 null），
                // Map.of 会 NPE。用 HashMap 兜底（已经不需要支持 null 的语义了）
                Map<String, Object> taskStartData = new HashMap<>();
                taskStartData.put("maxPlanSteps", maxPlanSteps);
                taskStartData.put("maxDepth", maxDepth);
                taskStartData.put("maxReflectRounds", maxReflectRounds);

                emit(sink, AgentEvent.builder()
                        .type(AgentEvent.EventType.TASK_START)
                        .content("开始处理目标: " + request.getGoal())
                        .data(taskStartData)
                        .build());

                // 阶段 1：顶层规划（受 maxPlanSteps 控制）
                List<TaskStep> initial = plan(request.getGoal(), maxPlanSteps, sink);
                register(initial, null, 0, allSteps);
                rootSteps.addAll(initial);

                boolean goalAchieved = false;
                String abortReason = null;
                while (!goalAchieved) {
                    int it = iteration.incrementAndGet();

                    // 闸 1：反思轮次上限（不接总时间，只按 maxReflectRounds 计数）
                    if (it > maxReflectRounds) {
                        abortReason = "已达最大反思轮次 " + maxReflectRounds;
                        log.info("[AGENT BREAK] iter={} > maxReflectRounds={}", it, maxReflectRounds);
                        emit(sink, AgentEvent.builder()
                                .type(AgentEvent.EventType.REFLECT_END)
                                .iteration(it - 1)
                                .content(abortReason + "，停止反思。")
                                .build());
                        break;
                    }

                    log.info("[AGENT LOOP] iter={}/{} (1-based, ≤{} 才会进入)",
                            it, maxReflectRounds, maxReflectRounds);

                    // 阶段 2：执行整棵树（受 maxDepth 控制递归深度）
                    executeTree(rootSteps, allSteps, sink, request, it, 0, maxDepth);

                    // 阶段 3：反思
                    // ReflectResult reflect = reflect(request.getGoal(), rootSteps, it, maxReflectRounds, sink);
                    // if (reflect.achieved || reflect.supplements.isEmpty()) {
                    //     goalAchieved = true;
                    //     emit(sink, AgentEvent.builder()
                    //             .type(AgentEvent.EventType.REFLECT_END)
                    //             .iteration(it)
                    //             .content("目标已达成。")
                    //             .build());
                    // } else {
                    //     List<TaskStep> newSteps = attachSupplement(reflect.supplements, rootSteps, allSteps, it, sink);
                    //     if (newSteps.isEmpty()) {
                    //         goalAchieved = true;
                    //     }
                    // }
                }

                long totalElapsed = System.currentTimeMillis() - startedAt;
                log.info("[AGENT END] totalIter={} rootSteps={} totalSteps={} elapsed={}ms abortReason={}",
                        iteration.get(), rootSteps.size(), allSteps.size(), totalElapsed, abortReason);

                emit(sink, AgentEvent.builder()
                        .type(AgentEvent.EventType.TASK_END)
                        .iteration(iteration.get())
                        .content("任务结束。共执行根步骤 " + rootSteps.size() + " 个，累计步骤 "
                                + allSteps.size() + " 个，耗时 " + totalElapsed + "ms。"
                                + (abortReason == null ? "" : "（" + abortReason + "）"))
                        .data(taskEndData(rootSteps, allSteps, totalElapsed, abortReason, iteration.get()))
                        .build());

                // 阶段 4：打包生成的代码（仅在确实有产出时执行）
                packageGeneratedCode(request.getGoal(), allSteps, sink);

                sink.tryEmitComplete();
            } catch (Exception e) {
                log.error("Agent 运行异常", e);
                emit(sink, AgentEvent.builder()
                        .type(AgentEvent.EventType.ERROR)
                        .content("Agent 异常: " + e.getMessage())
                        .build());
                sink.tryEmitComplete();
            }
        }, "task-decomposition-agent");
        worker.setDaemon(true);
        worker.start();

        return sink.asFlux();
    }

    // ============================================================
    // 阶段 1：顶层规划
    // ============================================================
    private List<TaskStep> plan(String goal, int maxPlanSteps, Sinks.Many<AgentEvent> sink) {
        emit(sink, AgentEvent.builder()
                .type(AgentEvent.EventType.PLAN_START)
                .content("正在分析目标并制定计划（最多 " + maxPlanSteps + " 步）...")
                .build());

        String tpl = promptTemplates.get("plan");
        String rendered = renderTemplate(tpl, Map.of(
                "goal", nullToEmpty(goal),
                "maxPlanSteps", maxPlanSteps
        ));
        String resp = chatClient.prompt()
                .user(u -> u.text(rendered))
                .call()
                .content();

        // === 把 LLM 每次 plan 的原始响应 + 解析结果全部打印到控制台 ===
        log.info("[PLAN LLM RAW RESPONSE]\n{}", resp);
        log.info("[PLAN LLM RAW LEN] chars={}", resp == null ? 0 : resp.length());

        List<Map<String, Object>> raw = JsonExtractor.parseArray(resp);
        log.info("[PLAN PARSED] rawJsonArray size={} items={}", raw.size(), raw);

        List<TaskStep> steps = new ArrayList<>();
        for (Map<String, Object> item : raw) {
            steps.add(TaskStep.builder()
                    .id("r-" + UUID.randomUUID().toString().substring(0, 6))
                    .depth(0)
                    .description(String.valueOf(item.getOrDefault("description", "")))
                    .expectedOutput(String.valueOf(item.getOrDefault("expectedOutput", "")))
                    .status(StepStatus.PLANNED)
                    .build());
        }
        log.info("[PLAN STEPS BUILT] count={} steps={}", steps.size(), steps);

        // === 硬性约束：LLM 不管生成多少步，输出严格 ≤ maxPlanSteps ===
        final int originalCount = steps.size();
        if (steps.size() > maxPlanSteps) {
            log.warn("[PLAN TRIM] LLM 生成 {} 步 > maxPlanSteps={}，硬截断到 {} 步",
                    steps.size(), maxPlanSteps, maxPlanSteps);
            steps = new ArrayList<>(steps.subList(0, maxPlanSteps));
        } else {
            log.info("[PLAN OK] LLM 生成 {} 步，maxPlanSteps={}（未触顶）",
                    steps.size(), maxPlanSteps);
        }

        emit(sink, AgentEvent.builder()
                .type(AgentEvent.EventType.PLAN_END)
                .content("已生成 " + steps.size() + " 个顶层步骤"
                        + (originalCount > maxPlanSteps
                            ? "（LLM 原始 " + originalCount + " 步，已截断到上限 " + maxPlanSteps + "）"
                            : "（上限 " + maxPlanSteps + "）"))
                .data(planEndData(steps, maxPlanSteps, originalCount, resp))
                .build());
        return steps;
    }

    // ============================================================
    // 阶段 2：递归执行（拆解判定 + 执行）
    // ============================================================
    private void executeTree(List<TaskStep> steps,
                             Map<String, TaskStep> allSteps,
                             Sinks.Many<AgentEvent> sink,
                             AgentRequest req,
                             int iteration,
                             int currentDepth,
                             int maxDepth) {

        for (TaskStep step : steps) {
            if (step.getStatus() == StepStatus.DONE || step.getStatus() == StepStatus.SKIPPED) {
                continue; // 已完成（补全阶段重入时跳过）
            }

            emit(sink, AgentEvent.builder()
                    .type(AgentEvent.EventType.STEP_START)
                    .stepId(step.getId())
                    .depth(step.getDepth())
                    .iteration(iteration)
                    .description(step.getDescription())
                    .content("[深度 " + step.getDepth() + "] " + step.getDescription())
                    .build());

            try {
                boolean needDecomp = decideDecompose(step, currentDepth, maxDepth, sink);
                step.setNeedsDecomposition(needDecomp);

                if (needDecomp && currentDepth < maxDepth) {
                    step.setStatus(StepStatus.DECOMPOSING);
                    List<TaskStep> children = decompose(step, sink);
                    for (TaskStep c : children) {
                        c.setParentId(step.getId());
                        c.setDepth(currentDepth + 1);
                        allSteps.put(c.getId(), c);
                    }
                    step.setChildren(children);

                    emit(sink, AgentEvent.builder()
                            .type(AgentEvent.EventType.DECOMPOSE_END)
                            .stepId(step.getId())
                            .depth(step.getDepth())
                            .iteration(iteration)
                            .content("已拆解为 " + children.size() + " 个子步骤。")
                            .build());

                    // 递归执行子步骤
                    executeTree(children, allSteps, sink, req, iteration, currentDepth + 1, maxDepth);
                } else {
                    if (needDecomp && currentDepth >= maxDepth) {
                        emit(sink, AgentEvent.builder()
                                .type(AgentEvent.EventType.DECOMPOSE_END)
                                .stepId(step.getId())
                                .depth(step.getDepth())
                                .iteration(iteration)
                                .content("已达最大拆解深度 " + maxDepth + "，直接执行。")
                                .build());
                    }
                    executeStep(step, allSteps, sink, req, iteration, currentDepth);
                }
            } catch (Exception stepErr) {
                // 单个 step 出错（LLM 超时 / 网络抖动）不能让整棵树挂掉
                log.error("[STEP FAILED] step={} reason={}", step.getId(), stepErr.toString());
                step.setStatus(StepStatus.FAILED);
                step.setResult("FAILED: " + stepErr.getMessage());
                emit(sink, AgentEvent.builder()
                        .type(AgentEvent.EventType.ERROR)
                        .stepId(step.getId())
                        .depth(step.getDepth())
                        .iteration(iteration)
                        .content("step 异常已捕获，继续: " + stepErr.getMessage())
                        .build());
            }

            emit(sink, AgentEvent.builder()
                    .type(AgentEvent.EventType.STEP_END)
                    .stepId(step.getId())
                    .depth(step.getDepth())
                    .iteration(iteration)
                    .description(step.getDescription())
                    .content("步骤完成 -> " + step.getStatus())
                    .build());
        }
    }

    private boolean decideDecompose(TaskStep step, int depth, int maxDepth, Sinks.Many<AgentEvent> sink) {
        emit(sink, AgentEvent.builder()
                .type(AgentEvent.EventType.DECOMPOSE_CHECK)
                .stepId(step.getId())
                .depth(step.getDepth())
                .description(step.getDescription())
                .content("判断是否需要拆解...")
                .build());

        if (depth >= maxDepth) {
            step.setDecompositionReason("已达到最大拆解深度");
            return false;
        }

        String tpl = promptTemplates.get("decompose-check");
        String parentContext = step.getParentId() == null ? "(顶层目标)" : "父步骤: " + step.getId();
        String rendered = renderTemplate(tpl, Map.of(
                "depth", depth,
                "maxDepth", maxDepth,
                "description", nullToEmpty(step.getDescription()),
                "expectedOutput", nullToEmpty(step.getExpectedOutput()),
                "parentContext", parentContext
        ));
        String resp = chatClient.prompt()
                .user(u -> u.text(rendered))
                .call()
                .content();

        Map<String, Object> obj = JsonExtractor.parseObject(resp);
        boolean need = Boolean.TRUE.equals(obj.get("needsDecomposition"));
        String reason = String.valueOf(obj.getOrDefault("reason", ""));
        step.setDecompositionReason(reason);
        return need;
    }

    private List<TaskStep> decompose(TaskStep step, Sinks.Many<AgentEvent> sink) {
        emit(sink, AgentEvent.builder()
                .type(AgentEvent.EventType.DECOMPOSE_START)
                .stepId(step.getId())
                .depth(step.getDepth())
                .description(step.getDescription())
                .content("正在拆解步骤...")
                .build());

        String tpl = promptTemplates.get("decompose");
        String rendered = renderTemplate(tpl, Map.of(
                "description", nullToEmpty(step.getDescription()),
                "expectedOutput", nullToEmpty(step.getExpectedOutput()),
                "reason", nullToEmpty(step.getDecompositionReason()),
                "depth", step.getDepth(),
                "childDepth", step.getDepth() + 1
        ));
        String resp = chatClient.prompt()
                .user(u -> u.text(rendered))
                .call()
                .content();

        List<Map<String, Object>> raw = JsonExtractor.parseArray(resp);
        List<TaskStep> children = new ArrayList<>();
        for (Map<String, Object> item : raw) {
            children.add(TaskStep.builder()
                    .id(step.getId() + "-" + UUID.randomUUID().toString().substring(0, 4))
                    .parentId(step.getId())
                    .depth(step.getDepth() + 1)
                    .description(String.valueOf(item.getOrDefault("description", "")))
                    .expectedOutput(String.valueOf(item.getOrDefault("expectedOutput", "")))
                    .status(StepStatus.PLANNED)
                    .build());
        }
        return children;
    }

    private void executeStep(TaskStep step,
                             Map<String, TaskStep> allSteps,
                             Sinks.Many<AgentEvent> sink,
                             AgentRequest req,
                             int iteration,
                             int currentDepth) {
        step.setStatus(StepStatus.EXECUTING);

        String tpl = promptTemplates.get("execute");
        String context = collectContext(step, allSteps);

        // projectContext：留空 → 兜底用 goal
        String projectContext = nullToEmpty(req.getProjectContext());
        if (projectContext.isEmpty()) projectContext = nullToEmpty(req.getGoal());

        // techStack：留空 → 兜底用「通用」
        String techStack = nullToEmpty(req.getTechStack());
        if (techStack.isEmpty()) {
            techStack = "- 不限具体技术栈（按步骤描述自动选择最合适的语言/框架/库）\n"
                      + "- 优先选择主流、稳定、社区活跃的方案\n"
                      + "- 代码风格遵循该语言社区的主流约定";
        }

        String rendered = renderTemplate(tpl, Map.of(
                "description", nullToEmpty(step.getDescription()),
                "expectedOutput", nullToEmpty(step.getExpectedOutput()),
                "context", nullToEmpty(context),
                "projectContext", projectContext,
                "techStack", techStack
        ));
        log.info("[EXECUTE prompt after render, step={}]\n{}", step.getId(), truncate(rendered, 600));

        emit(sink, AgentEvent.builder()
                .type(AgentEvent.EventType.EXECUTE_START)
                .stepId(step.getId())
                .depth(step.getDepth())
                .iteration(iteration)
                .description(step.getDescription())
                .content("开始执行...")
                .data(Map.of(
                        "prompt", truncate(rendered, 1200),
                        "description", nullToEmpty(step.getDescription()),
                        "expectedOutput", nullToEmpty(step.getExpectedOutput()),
                        "context", nullToEmpty(context)
                ))
                .build());

        StringBuilder buf = new StringBuilder();
        log.info("[STREAM BEGIN] step={} depth={} iter={} desc=\"{}\"",
                step.getId(), step.getDepth(), iteration, truncate(step.getDescription(), 80));
        chatClient.prompt()
                .user(u -> u.text(rendered))
                .stream()
                .content()
                .doOnNext(chunk -> {
                    buf.append(chunk);
                    log.info("[STREAM step={}] {}", step.getId(), chunk);
                    emit(sink, AgentEvent.builder()
                            .type(AgentEvent.EventType.EXECUTE_DELTA)
                            .stepId(step.getId())
                            .depth(step.getDepth())
                            .iteration(iteration)
                            .content(chunk)
                            .build());
                })
                .doOnComplete(() -> {
                    step.setResult(buf.toString());
                    step.setStatus(StepStatus.DONE);
                    log.info("[STREAM END] step={} totalLen={} preview=\"{}\"",
                            step.getId(), buf.length(), truncate(buf.toString(), 200));
                    emit(sink, AgentEvent.builder()
                            .type(AgentEvent.EventType.EXECUTE_END)
                            .stepId(step.getId())
                            .depth(step.getDepth())
                            .iteration(iteration)
                            .content("执行完成。")
                            .build());
                })
                .doOnError(err -> {
                    step.setStatus(StepStatus.FAILED);
                    step.setResult("FAILED: " + err.getMessage());
                    log.error("[STREAM ERROR] step={} receivedLen={} err={}",
                            step.getId(), buf.length(), err.toString());
                    emit(sink, AgentEvent.builder()
                            .type(AgentEvent.EventType.ERROR)
                            .stepId(step.getId())
                            .depth(step.getDepth())
                            .iteration(iteration)
                            .content("执行失败: " + err.getMessage())
                            .build());
                })
                .blockLast();
    }

    // ============================================================
    // 阶段 3：反思
    // ============================================================
    private ReflectResult reflect(String goal,
                                  List<TaskStep> rootSteps,
                                  int iteration,
                                  int maxReflectRounds,
                                  Sinks.Many<AgentEvent> sink) {
        emit(sink, AgentEvent.builder()
                .type(AgentEvent.EventType.REFLECT_START)
                .iteration(iteration)
                .content("正在反思产出是否完整...")
                .build());

        String executed = renderExecuted(rootSteps);
        log.info("[REFLECT] iter={} executedLen={} promptLen={}",
                iteration, executed.length(), executed.length() + 600);
        String tpl = promptTemplates.get("reflect");
        String rendered = renderTemplate(tpl, Map.of(
                "goal", nullToEmpty(goal),
                "executedSteps", nullToEmpty(executed),
                "iteration", iteration,
                "maxReflectRounds", maxReflectRounds
        ));
        log.info("[REFLECT prompt after render, iter={}]\n{}",
                iteration, rendered.length() > 800 ? rendered.substring(0, 800) + "...(truncated)" : rendered);

        String resp;
        try {
            resp = chatClient.prompt()
                    .user(u -> u.text(rendered))
                    .call()
                    .content();
        } catch (Exception e) {
            // reflect 阶段超时/失败不应该让整个 agent 挂掉，降级为「未达成、无补全」，让上层自然结束或再迭代
            log.error("[REFLECT FAILED] iter={} reason={}", iteration, e.toString());
            emit(sink, AgentEvent.builder()
                    .type(AgentEvent.EventType.REFLECT_END)
                    .iteration(iteration)
                    .content("反思调用失败: " + e.getMessage())
                    .data(reflectErrorData(e.getMessage()))
                    .build());
            return new ReflectResult(false, List.of());
        }

        Map<String, Object> obj = JsonExtractor.parseObject(resp);
        boolean achieved = Boolean.TRUE.equals(obj.get("achieved"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> supplements = (List<Map<String, Object>>) obj.getOrDefault("supplementSteps", List.of());

        // 防御：obj.get("gaps") 在 LLM 返回 "gaps": null 时会拿到 null，
        // 而 Map.of(...) 不接受 null value，会抛 NPE。用 HashMap 兜底。
        Object gapsVal = obj.get("gaps");
        if (gapsVal == null) gapsVal = List.of();

        Map<String, Object> reflectData = new HashMap<>();
        reflectData.put("achieved", achieved);
        reflectData.put("gaps", gapsVal);

        emit(sink, AgentEvent.builder()
                .type(AgentEvent.EventType.REFLECT_END)
                .iteration(iteration)
                .content(achieved ? "已达成目标" : "发现 " + supplements.size() + " 个待补全步骤")
                .data(reflectData)
                .build());
        return new ReflectResult(achieved, supplements);
    }

    private List<TaskStep> attachSupplement(List<Map<String, Object>> supplements,
                                            List<TaskStep> rootSteps,
                                            Map<String, TaskStep> allSteps,
                                            int iteration,
                                            Sinks.Many<AgentEvent> sink) {
        List<TaskStep> created = new ArrayList<>();
        for (Map<String, Object> item : supplements) {
            TaskStep s = TaskStep.builder()
                    .id("sup-" + iteration + "-" + UUID.randomUUID().toString().substring(0, 4))
                    .depth(0)
                    .description(String.valueOf(item.getOrDefault("description", "")))
                    .expectedOutput(String.valueOf(item.getOrDefault("expectedOutput", "")))
                    .status(StepStatus.PLANNED)
                    .build();
            rootSteps.add(s);
            allSteps.put(s.getId(), s);
            created.add(s);
        }
        if (!created.isEmpty()) {
            emit(sink, AgentEvent.builder()
                    .type(AgentEvent.EventType.SUPPLEMENT_STEPS)
                    .iteration(iteration)
                    .content("追加 " + created.size() + " 个补全步骤")
                    .data(Map.of("steps", created))
                    .build());
        }
        return created;
    }

    // ============================================================
    // 工具方法
    // ============================================================
    /** 构造 TASK_END 的 data：abortReason 可能为 null，必须用支持 null 的 Map */
    private static Map<String, Object> taskEndData(List<TaskStep> rootSteps,
                                                    Map<String, TaskStep> allSteps,
                                                    long totalElapsed,
                                                    String abortReason,
                                                    int iteration) {
        Map<String, Object> m = new HashMap<>();
        m.put("rootSteps", rootSteps);
        m.put("totalSteps", allSteps.size());
        m.put("elapsedMs", totalElapsed);
        m.put("abortReason", abortReason); // 可能为 null
        m.put("iteration", iteration);
        return m;
    }

    /** 构造 reflect 异常时的 data：errorMsg 可能为 null，必须用支持 null 的 Map */
    private static Map<String, Object> reflectErrorData(String errorMsg) {
        Map<String, Object> m = new HashMap<>();
        m.put("achieved", false);
        m.put("gaps", List.of());
        m.put("error", errorMsg == null ? "" : errorMsg);
        return m;
    }

    private static Map<String, Object> planEndData(List<TaskStep> steps, int maxPlanSteps,
                                                    int originalCount, String llmRaw) {
        // 用 HashMap 而不是 Map.of：防御 llmRaw 等字段可能为 null
        Map<String, Object> m = new HashMap<>();
        m.put("steps", steps);
        m.put("maxPlanSteps", maxPlanSteps);
        m.put("originalCount", originalCount);
        m.put("trimmed", originalCount > maxPlanSteps);
        m.put("llmRaw", llmRaw == null ? "" : llmRaw);
        return m;
    }

    /**
     * 将模板中的 &lt;name&gt; 占位符替换为 vars 中对应的值。
     * 绕开 Spring AI 内置的 PromptTemplate / StringTemplate 渲染，
     * 避免在某些版本下占位符未被替换就被发送给 LLM 的问题。
     */
    private String renderTemplate(String template, Map<String, Object> vars) {
        if (template == null || template.isEmpty()) return "";
        String result = template;
        if (vars != null) {
            for (Map.Entry<String, Object> entry : vars.entrySet()) {
                String placeholder = "<" + entry.getKey() + ">";
                String value = entry.getValue() == null ? "" : String.valueOf(entry.getValue());
                result = result.replace(placeholder, value);
            }
        }
        return result;
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…(truncated)";
    }

    // ============================================================
    // 代码块抽取已抽到 CodeExtractor 类；本类只负责编排（leaf 过滤 + dedup + 写盘 + zip）
    // ============================================================

    /**
     * 把所有 DONE 步骤的 result 里的代码块抽取出来，写入临时目录，打 zip，保存到 outputDir。
     * 关键：保证 zip 永远打得出来。即使 0 个代码块，也至少包含 README + 原始 LLM 输出。
     * 失败不抛出 —— SSE 推送 ERROR 事件即可，避免影响主流程结束。
     */
    private void packageGeneratedCode(String goal,
                                      Map<String, TaskStep> allSteps,
                                      Sinks.Many<AgentEvent> sink) {
        try {
            log.info("[CODE PKG START] outputDir={} allSteps={}", outputDir, allSteps.size());

            Path baseDir = Paths.get(outputDir).toAbsolutePath();
            Files.createDirectories(baseDir);

            String timestamp = LocalDateTime.now()
                    .format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
            String slug = slugify(goal);
            String dirName = timestamp + (slug.isEmpty() ? "" : "-" + slug);
            Path workDir = baseDir.resolve(dirName);
            Files.createDirectories(workDir);

            // === 1. 收集 leaf DONE 步骤 ===
            List<TaskStep> leafDones = new ArrayList<>();
            for (TaskStep step : allSteps.values()) {
                if (step.getStatus() != StepStatus.DONE) continue;
                if (step.getChildren() != null && !step.getChildren().isEmpty()) {
                    log.info("[CODE SKIP PARENT] step={} 有 {} 个子步骤，跳过父级 result",
                            step.getId(), step.getChildren().size());
                    continue;
                }
                leafDones.add(step);
            }
            log.info("[CODE COLLECT] leafDones={} / allSteps={}",
                    leafDones.size(), allSteps.size());

            // === 2. 抽代码块 ===
            CodeExtractor extractor = new CodeExtractor();
            Map<String, CodeFile> dedupMap = new LinkedHashMap<>();
            int totalBlocks = 0;
            for (TaskStep step : leafDones) {
                String result = step.getResult();
                if (result == null || result.isBlank()) {
                    log.info("[CODE SKIP EMPTY] step={} status=DONE but result is empty", step.getId());
                    continue;
                }
                log.info("[CODE STEP] step={} desc=\"{}\" resultLen={} preview=\"{}\"",
                        step.getId(),
                        truncate(step.getDescription(), 60),
                        result.length(),
                        truncate(result, 200));
                List<CodeFile> cfs = extractor.extract(result, step);
                totalBlocks += cfs.size();
                for (CodeFile cf : cfs) {
                    CodeFile prev = dedupMap.get(cf.relPath());
                    if (prev == null || cf.content().length() > prev.content().length()) {
                        if (prev != null) {
                            log.info("[CODE DEDUP] {} v1({}b) -> v2({}b) [step {} -> {}]",
                                    cf.relPath(), prev.content().length(), cf.content().length(),
                                    prev.pathSource(), step.getId());
                        }
                        dedupMap.put(cf.relPath(), cf);
                    }
                }
            }
            log.info("[CODE DEDUP DONE] totalBlocks={} uniquePaths={}", totalBlocks, dedupMap.size());

            // === 3. 写盘 ===
            for (CodeFile cf : dedupMap.values()) {
                Path filePath = workDir.resolve(cf.relPath());
                Path parent = filePath.getParent();
                if (parent != null) Files.createDirectories(parent);
                Files.writeString(filePath, cf.content());
                log.info("[CODE WRITE] {} ({} bytes, src={})",
                        filePath, cf.content().length(), cf.pathSource());
            }

            // === 4. 兜底：抽不到任何代码块时，把每个 step 的原始 LLM 输出原样存到 notes/，
            //         这样 zip 永远打得出来，用户能看到 LLM 实际说了什么 ===
            if (dedupMap.isEmpty()) {
                log.warn("[CODE PKG FALLBACK] 0 个代码块被抽出，转储每个 step 的原始 LLM 输出到 notes/");
                Path notesDir = workDir.resolve("notes");
                Files.createDirectories(notesDir);
                int dumped = 0;
                for (TaskStep step : leafDones) {
                    String result = step.getResult();
                    if (result == null || result.isBlank()) continue;
                    // 安全的文件名：stepId 可能含特殊字符
                    String safeId = step.getId().replaceAll("[^a-zA-Z0-9._-]", "_");
                    Path noteFile = notesDir.resolve(safeId + ".md");
                    String header = "# Step: " + step.getId() + "\n\n"
                                  + "**Description:** " + nullToEmpty(step.getDescription()) + "\n\n"
                                  + "**Expected Output:** " + nullToEmpty(step.getExpectedOutput()) + "\n\n"
                                  + "**Raw LLM Output (auto-dumped because no code blocks were extracted):**\n\n";
                    Files.writeString(noteFile, header + result);
                    log.info("[CODE DUMP] {} ({} bytes)", noteFile, result.length());
                    dumped++;
                }
                // 再写一个 INDEX.md 汇总所有 step
                Path indexFile = workDir.resolve("notes").resolve("INDEX.md");
                StringBuilder idx = new StringBuilder("# All Step Results\n\n");
                for (TaskStep step : leafDones) {
                    idx.append("## ").append(step.getId()).append("\n\n");
                    idx.append("- **Description:** ").append(nullToEmpty(step.getDescription())).append("\n");
                    idx.append("- **Status:** ").append(step.getStatus()).append("\n");
                    idx.append("- **Result Length:** ")
                       .append(step.getResult() == null ? 0 : step.getResult().length()).append(" bytes\n\n");
                }
                Files.writeString(indexFile, idx.toString());
                log.info("[CODE DUMP] INDEX.md ({} steps)", leafDones.size());
            }

            // === 5. README ===
            Path readme = workDir.resolve("README.md");
            Files.writeString(readme,
                    "# " + (goal == null ? "" : goal) + "\n\n"
                            + "- 生成时间：" + timestamp + "\n"
                            + "- 累计步骤：" + allSteps.size() + "\n"
                            + "- 叶子 DONE 步骤：" + leafDones.size() + "\n"
                            + "- 抽取代码块：" + totalBlocks + "\n"
                            + "- 去重后文件数：" + dedupMap.size() + "\n\n"
                            + (dedupMap.isEmpty()
                                ? "> ⚠️ 未能从 LLM 输出中抽取出结构化代码块，原始输出已转储到 `notes/`。\n"
                                : "")
                            + "由 TaskDecompositionAgent 自动生成。\n");

            // === 6. 打 zip（永远打） ===
            Path zipPath = baseDir.resolve(dirName + ".zip");
            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipPath.toFile()))) {
                final Path root = workDir;
                Files.walk(root)
                        .filter(p -> !Files.isDirectory(p))
                        .sorted()
                        .forEach(p -> {
                            try {
                                String entryName = root.relativize(p).toString().replace('\\', '/');
                                zos.putNextEntry(new ZipEntry(entryName));
                                Files.copy(p, zos);
                                zos.closeEntry();
                            } catch (Exception ex) {
                                throw new RuntimeException("zip 写入失败: " + p, ex);
                            }
                        });
            }

            long zipSize = Files.size(zipPath);
            log.info("[CODE PKG DONE] zipPath={} zipSize={} fileCount={} totalBlocks={}",
                    zipPath, zipSize, dedupMap.size(), totalBlocks);

            deleteRecursively(workDir);

            // 把最终文件列表塞到 data 里，UI 能直接看
            List<String> finalPaths = new ArrayList<>(dedupMap.keySet());
            Map<String, Object> data = new HashMap<>();
            data.put("zipPath", zipPath.toString());
            data.put("fileCount", dedupMap.size());
            data.put("zipSize", zipSize);
            data.put("skipped", false);
            data.put("files", finalPaths);
            data.put("totalBlocks", totalBlocks);
            data.put("leafDones", leafDones.size());
            data.put("outputDir", outputDir);

            String msg = "已打包到 " + zipPath
                    + "（" + formatSize(zipSize) + "），"
                    + dedupMap.size() + " 个代码文件，"
                    + totalBlocks + " 个代码块，"
                    + leafDones.size() + " 个叶子步骤。";
            if (dedupMap.isEmpty()) {
                msg += "  ⚠️ 未抽到结构化代码，zip 里只有 notes/ 下的原始 LLM 输出。";
            }

            emit(sink, AgentEvent.builder()
                    .type(AgentEvent.EventType.CODE_PACKAGED)
                    .content(msg)
                    .data(data)
                    .build());
        } catch (Exception e) {
            log.error("打包代码失败", e);
            emit(sink, AgentEvent.builder()
                    .type(AgentEvent.EventType.ERROR)
                    .content("代码打包失败（已忽略）: " + e.getMessage())
                    .build());
        }
    }

    /** 简单 slug：保留中英文/数字，连续非字母数字字符替换为 - */
    private static String slugify(String s) {
        if (s == null || s.isBlank()) return "";
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            if (Character.isLetterOrDigit(c) || c == '-' || c == '_') {
                sb.append(c);
            } else {
                if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '-') sb.append('-');
            }
        }
        String out = sb.toString();
        if (out.length() > 30) out = out.substring(0, 30);
        if (out.endsWith("-")) out = out.substring(0, out.length() - 1);
        return out;
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        return String.format("%.2f MB", bytes / 1024.0 / 1024.0);
    }

    private static void deleteRecursively(Path dir) {
        try {
            if (!Files.exists(dir)) return;
            Files.walk(dir)
                    .sorted(Comparator.reverseOrder())
                    .forEach(p -> {
                        try { Files.deleteIfExists(p); } catch (Exception ignore) {}
                    });
        } catch (Exception ignore) {}
    }

    /** 一个抽取出来的代码文件。pathSource 标记路径从哪种策略来的，方便排查 */
    // CodeFile 已抽到独立文件 CodeFile.java，本类直接用

    private void register(List<TaskStep> steps, String parentId, int depth, Map<String, TaskStep> allSteps) {
        for (TaskStep s : steps) {
            s.setParentId(parentId);
            s.setDepth(depth);
            allSteps.put(s.getId(), s);
            if (s.getChildren() != null && !s.getChildren().isEmpty()) {
                register(s.getChildren(), s.getId(), depth + 1, allSteps);
            }
        }
    }

    private String collectContext(TaskStep step, Map<String, TaskStep> allSteps) {
        StringBuilder sb = new StringBuilder();
        if (step.getParentId() != null) {
            TaskStep p = allSteps.get(step.getParentId());
            if (p != null) {
                sb.append("父步骤: ").append(p.getDescription()).append("\n");
                if (p.getResult() != null) {
                    sb.append("父步骤产出: ").append(abbreviate(p.getResult(), 500)).append("\n");
                }
            }
        }
        return sb.toString();
    }

    private String renderExecuted(List<TaskStep> rootSteps) {
        StringBuilder sb = new StringBuilder();
        walk(rootSteps, sb, 0);
        return sb.toString();
    }

    private void walk(List<TaskStep> steps, StringBuilder sb, int depth) {
        for (TaskStep s : steps) {
            sb.append("  ".repeat(Math.max(0, depth)))
                    .append("- [").append(s.getId()).append("] depth=").append(s.getDepth())
                    .append(" status=").append(s.getStatus()).append("\n")
                    .append("  ".repeat(Math.max(0, depth + 1)))
                    .append("描述: ").append(s.getDescription()).append("\n")
                    .append("  ".repeat(Math.max(0, depth + 1)))
                    .append("预期: ").append(s.getExpectedOutput() == null ? "" : s.getExpectedOutput()).append("\n");
            if (s.getResult() != null) {
                sb.append("  ".repeat(Math.max(0, depth + 1)))
                        .append("产出: ").append(abbreviate(s.getResult(), 200)).append("\n");
            }
            if (s.getChildren() != null && !s.getChildren().isEmpty()) {
                walk(s.getChildren(), sb, depth + 1);
            }
        }
    }

    private String abbreviate(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max) + "...(truncated)" : s;
    }

    private void emit(Sinks.Many<AgentEvent> sink, AgentEvent event) {
        sink.tryEmitNext(event);
    }

    private record ReflectResult(boolean achieved, List<Map<String, Object>> supplements) {}
}
