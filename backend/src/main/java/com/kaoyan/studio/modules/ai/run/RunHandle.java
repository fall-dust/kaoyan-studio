package com.kaoyan.studio.modules.ai.run;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 统一运行句柄（方案 7.1）：所有新通用任务对外只暴露这一份视图，
 * 精讲 / 每日一句 / 知识索引仍走各自专用 DAG，不强迫重写。
 *
 * @param runId       运行 id
 * @param kind        注册场景键（模型不能自造）
 * @param uid         归属者
 * @param state       内部状态
 * @param projection  后台任务中心投影状态（CANCELLED 为 null）
 * @param progress    0-100
 * @param currentStep 当前步骤键
 * @param resultRef   结果定位（如 note:123），不复制正文
 * @param error       脱敏错误
 * @param version     schemaVersion，Worker 不认识则不执行
 * @param partial     是否有不可完全撤销的剩余影响
 */
public record RunHandle(long runId, String kind, String uid, AiRunState state, String projection,
                        int progress, String currentStep, String resultRef, String error,
                        int version, boolean partial) {

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("runId", runId);
        m.put("kind", kind);
        m.put("uid", uid);
        m.put("state", state.name());
        if (projection != null) m.put("projection", projection);
        m.put("progress", progress);
        if (currentStep != null) m.put("currentStep", currentStep);
        if (resultRef != null) m.put("resultRef", resultRef);
        if (error != null) m.put("error", error);
        m.put("version", version);
        m.put("partial", partial);
        return m;
    }
}
