package com.example.longassets.agent;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * Agent 执行请求
 */
@Data
public class AgentRequest {

    /** 用户目标/需求 */
    @NotBlank
    private String goal;

    /** 顶层计划步骤数量上限（默认 5；传给 LLM 让其生成不超过该数量的顶层步骤） */
    @Min(1)
    @Max(20)
    private Integer maxPlanSteps = 5;

    /** 最大拆解深度（默认 3） */
    @Min(1)
    @Max(8)
    private Integer maxDepth = 3;

    /** 反思/补全最大轮次（默认 5；填 1 表示「最多反思 1 次就不再补全，直接结束」） */
    @Min(1)
    @Max(20)
    private Integer maxReflectRounds = 5;

    /** 自定义系统提示（可选） */
    private String systemPrompt;

    /**
     * 项目上下文（可选）。用于让 execute.st 知道在给什么类型的项目写代码。
     * 留空时 Agent 会用 goal 兜底。
     * 例如：「Vue 3 + Vite 图片编辑器」「Spring Boot 后台」「Python 数据分析脚本」
     */
    private String projectContext;

    /**
     * 技术栈（可选）。多行字符串，逐条列出。
     * 留空时 Agent 会用「通用（不限具体技术栈）」兜底。
     * 例如：
     *   - 框架：Vue 3（Composition API + script setup）
     *   - 构建：Vite
     *   - 语言：TypeScript
     *   - 状态管理：Pinia
     *   - 包管理：pnpm
     */
    private String techStack;
}
