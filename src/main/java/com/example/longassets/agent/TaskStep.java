package com.example.longassets.agent;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * 任务步骤（树形结构，支持递归拆解）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TaskStep {

    /** 步骤唯一 ID（用于树形路径追踪） */
    private String id;

    /** 父步骤 ID，根步骤为 null */
    private String parentId;

    /** 当前层级（0 为顶层） */
    private int depth;

    /** 步骤描述 */
    private String description;

    /** 预期产出/可验证的结果 */
    private String expectedOutput;

    /** 执行结果 */
    private String result;

    /** 状态 */
    private StepStatus status;

    /** 是否需要进一步拆解 */
    private boolean needsDecomposition;

    /** 拆解原因 */
    private String decompositionReason;

    /** 子步骤 */
    @Builder.Default
    private List<TaskStep> children = new ArrayList<>();
}
