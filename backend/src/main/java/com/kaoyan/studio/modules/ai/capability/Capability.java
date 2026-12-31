package com.kaoyan.studio.modules.ai.capability;

import java.util.List;
import java.util.Map;

/**
 * AI 能力描述：一条能力 = 一个「用户本来就能在界面上完成的操作」。
 * 铁律：能力不是特权通道——perms 与 HTTP 接口同款权限码，executor 内部调用既有 Service，
 * 复用同一套 @PreAuthorize 语义、OwnershipGuard 归属校验与撤回批次。
 *
 * @param key      能力键（如 menu.reorder）
 * @param title    中文短名（给用户看）
 * @param desc     一句话说明（给模型看）
 * @param perms    任一满足即可（空列表 = 仅需登录，如本人数据只读）
 * @param risk     0=只读 1=本人小改 2=破坏性/影响面大 3=管理级
 * @param params   参数契约：name -> 类型（string/number/bool/array/object，后缀 ! 表示必填）
 * @param executor 实际执行
 * @param reviewer 可选：预览 reviewer（返回影响面摘要，用于 L2 确认卡）
 */
public record Capability(
        String key,
        String title,
        String desc,
        List<String> perms,
        int risk,
        Map<String, String> params,
        Executor executor,
        Reviewer reviewer) {

    public interface Executor {
        Object execute(Map<String, Object> args);
    }

    public interface Reviewer {
        Map<String, Object> review(Map<String, Object> args);
    }

    public boolean needConfirm() {
        return risk >= 2;
    }

    /** 参数契约的人类可读摘要，供提示词清单使用。 */
    public String paramsBrief() {
        if (params.isEmpty()) return "无参数";
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : params.entrySet()) {
            if (!sb.isEmpty()) sb.append(", ");
            sb.append(e.getKey()).append(':').append(e.getValue().replace("!", "")).append(e.getValue().endsWith("!") ? "(必填)" : "");
        }
        return sb.toString();
    }
}
