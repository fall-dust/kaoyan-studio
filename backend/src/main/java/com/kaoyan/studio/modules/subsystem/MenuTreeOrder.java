package com.kaoyan.studio.modules.subsystem;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 菜单树移动纯函数校验：检查目标父级存在、同空间、不成环（与数据库解耦便于单测）。 */
public final class MenuTreeOrder {
    private MenuTreeOrder() {}

    /**
     * @param movingId 待移动节点
     * @param newParentId 新父级（null 表示移到根级）
     * @param nodeSubsystem 全量（或相关）节点的 id -> subsystemId
     * @param parentById 当前父级关系 id -> parentId
     * @param overrides 本次批量移动中的覆盖关系 id -> newParentId（调用方可预先填入）
     */
    public static void validateMove(Long movingId, Long newParentId,
                                    Map<Long, Long> nodeSubsystem,
                                    Map<Long, Long> parentById,
                                    Map<Long, Long> overrides) {
        if (movingId == null) throw new IllegalArgumentException("菜单 ID 不能为空");
        if (!nodeSubsystem.containsKey(movingId)) throw new IllegalArgumentException("菜单不存在：" + movingId);
        Map<Long, Long> effParent = new HashMap<>(parentById);
        if (overrides != null) effParent.putAll(overrides);
        effParent.put(movingId, newParentId);

        if (newParentId == null) return;
        if (!nodeSubsystem.containsKey(newParentId)) throw new IllegalArgumentException("父级菜单不存在：" + newParentId);
        if (!nodeSubsystem.get(movingId).equals(nodeSubsystem.get(newParentId))) {
            throw new IllegalArgumentException("菜单树拖拽仅支持在同一空间内移动，不可跨空间挂到其它菜单下");
        }

        Long cur = newParentId;
        for (int hop = 0; cur != null && hop < 200; hop++) {
            if (cur.equals(movingId)) throw new IllegalArgumentException("不能移动到自身或其子菜单下（会形成循环引用）");
            cur = effParent.get(cur);
        }
        if (cur != null) throw new IllegalArgumentException("菜单层级过深或存在环");
    }

    public static Map<Long, Long> mergeOverrides(List<Map<String, Object>> items) {
        Map<Long, Long> map = new HashMap<>();
        if (items == null) return map;
        for (Map<String, Object> it : items) {
            if (it == null || it.get("id") == null) continue;
            Long id = Long.valueOf(String.valueOf(it.get("id")));
            Object p = it.get("parentId");
            Long pid = (p == null || String.valueOf(p).isBlank() || "null".equals(String.valueOf(p))) ? null : Long.valueOf(String.valueOf(p));
            map.put(id, pid);
        }
        return map;
    }
}
