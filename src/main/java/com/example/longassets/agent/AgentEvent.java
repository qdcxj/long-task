package com.example.longassets.agent;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.Map;

/**
 * Agent 流式事件 - 透传给前端用于渲染进度
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AgentEvent {

    /** 事件类型 */
    private EventType type;

    /** 事件发生时间戳 */
    @Builder.Default
    private long timestamp = Instant.now().toEpochMilli();

    /** 当前迭代轮次（反思循环计数） */
    private int iteration;

    /** 当前步骤（树形路径 ID） */
    private String stepId;

    /** 步骤深度 */
    private int depth;

    /** 步骤描述 */
    private String description;

    /** 文本内容/思考过程 */
    private String content;

    /** 结构化附加数据 */
    private Map<String, Object> data;

    public enum EventType {
        /** 任务开始 */
        TASK_START,
        /** 计划生成中/完成 */
        PLAN_START,
        PLAN_END,
        /** 步骤开始/完成 */
        STEP_START,
        STEP_END,
        /** 判断是否需要拆解 */
        DECOMPOSE_CHECK,
        DECOMPOSE_START,
        DECOMPOSE_END,
        /** 执行步骤 */
        EXECUTE_START,
        EXECUTE_DELTA,
        EXECUTE_END,
        /** 反思与补全 */
        REFLECT_START,
        REFLECT_END,
        /** 新增补全步骤 */
        SUPPLEMENT_STEPS,
        /** 任务完成/失败 */
        TASK_END,
        /** 代码打包中/完成 */
        CODE_PACKAGE_START,
        CODE_PACKAGED,
        ERROR
    }
}
