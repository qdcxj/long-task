package com.example.longassets.agent;

/**
 * 任务步骤执行状态
 */
public enum StepStatus {
    PENDING,
    PLANNED,
    DECOMPOSING,
    EXECUTING,
    DONE,
    FAILED,
    SKIPPED
}
