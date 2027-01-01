package com.kaoyan.studio.modules.ai.run;

/**
 * 通用 AI 运行状态（方案 7.2）。
 *
 * <p>内部状态比用户可见的任务投影更细：DRAFT/PLANNING/WAITING_CONFIRM/WAITING_INPUT 都还在推进中，
 * CANCELLED 只保留内部审计，绝不进入用户「最近完成」列表。</p>
 */
public enum AiRunState {
    DRAFT,
    PLANNING,
    WAITING_CONFIRM,
    WAITING_INPUT,
    RUNNING,
    SUCCESS,
    FAILED,
    PARTIAL,
    CANCELLED;

    /** 是否终态（不再被 Worker 认领）。 */
    public boolean terminal() {
        return this == SUCCESS || this == FAILED || this == PARTIAL || this == CANCELLED;
    }

    /** 是否可被 Worker 认领推进（WAITING_CONFIRM 必须等用户，不属于可认领集合）。 */
    public boolean claimable() {
        return this == DRAFT || this == PLANNING || this == RUNNING;
    }

    /**
     * 映射到现有后台任务投影：只输出 RUNNING / SUCCESS / FAILED / PARTIAL。
     * CANCELLED 返回 null，表示不进入用户最近完成列表。
     */
    public String toTaskProjection() {
        return switch (this) {
            case SUCCESS -> "SUCCESS";
            case FAILED -> "FAILED";
            case PARTIAL -> "PARTIAL";
            case CANCELLED -> null;
            default -> "RUNNING";
        };
    }
}
