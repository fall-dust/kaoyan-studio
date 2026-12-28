package com.kaoyan.studio.modules.subsystem;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MenuTreeOrderTest {
    private Map<Long, Long> sub() { return Map.of(1L, 1L, 2L, 1L, 3L, 1L, 4L, 1L, 5L, 2L); }
    private Map<Long, Long> parents() {
        Map<Long, Long> m = new HashMap<>();
        m.put(2L, 1L); m.put(3L, 2L); m.put(4L, null); m.put(5L, null); m.put(1L, null);
        return m;
    }

    @Test
    void moveToRootAndReorderAllowed() {
        assertDoesNotThrow(() -> MenuTreeOrder.validateMove(3L, null, sub(), parents(), Map.of()));
    }

    @Test
    void selfOrDescendantCycleRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> MenuTreeOrder.validateMove(1L, 1L, sub(), parents(), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> MenuTreeOrder.validateMove(1L, 3L, sub(), parents(), Map.of()));
    }

    @Test
    void crossSpaceOrMissingParentRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> MenuTreeOrder.validateMove(2L, 5L, sub(), parents(), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> MenuTreeOrder.validateMove(2L, 999L, sub(), parents(), Map.of()));
    }

    @Test
    void batchOverridesSeeCombinedState() {
        // 批量中 4 先被挂到 1 下，随后若再把 1 挂到 4 下（原图 1 与 4 各自是根），必须结合 overrides 判出 1->4->1 环
        Map<String, Object> a = new HashMap<>(); a.put("id", 4L); a.put("parentId", 1L);
        Map<Long, Long> overrides = MenuTreeOrder.mergeOverrides(List.of(a));
        assertThrows(IllegalArgumentException.class,
                () -> MenuTreeOrder.validateMove(1L, 4L, sub(), parents(), overrides));
        // 若只移动其中一个且方向不成环，则允许
        assertDoesNotThrow(() -> MenuTreeOrder.validateMove(4L, 1L, sub(), parents(), Map.of(4L, 1L)));
    }
}
