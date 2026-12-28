package com.kaoyan.studio.modules.undo;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ViewDeleteMenuMatchTest {
    private final ObjectMapper om = new ObjectMapper();
    private final Set<Long> vids = Set.of(2L, 75L);
    private final Set<String> keys = Set.of("view-key-a", "2", "75");

    @Test
    void urlTakesPriorityOverViewIdAndViewKey() {
        // url 指向 75，虽然 viewId 和 view_key 指向 2，删除 2 不应误删，删除 75 才匹配
        String cfg = "{\"url\":\"/view/75?scope=math\",\"viewId\":2}";
        assertFalse(UndoService.menuMatchesView("PAGE", "view-key-a", cfg, Set.of(2L), Set.of("view-key-a", "2"), om));
        assertTrue(UndoService.menuMatchesView("PAGE", "view-key-a", cfg, vids, keys, om));
        // url 非空但不指向视图，不应回落匹配 view_key
        assertFalse(UndoService.menuMatchesView("PAGE", "view-key-a", "{\"url\":\"/bank-admin\"}", vids, keys, om));
    }

    @Test
    void viewIdBeatsViewKeyWhenUrlAbsent() {
        String cfg = "{\"viewId\":2}";
        assertTrue(UndoService.menuMatchesView("PAGE", "some-other-key", cfg, Set.of(2L), Set.of("some-other-key"), om));
        assertFalse(UndoService.menuMatchesView("PAGE", "view-key-a", "{\"viewId\":99}", Set.of(2L), Set.of("view-key-a", "99"), om));
    }

    @Test
    void fallsBackToViewKeyAndSkipsGroup() {
        assertTrue(UndoService.menuMatchesView("PAGE", "view-key-a", null, vids, keys, om));
        assertTrue(UndoService.menuMatchesView("PAGE", "75", "", vids, keys, om));
        assertTrue(UndoService.menuMatchesView("PAGE", "view-key-a", "{\"viewId\":\"abc\"}", vids, keys, om));
        assertFalse(UndoService.menuMatchesView("GROUP", "view-key-a", "{\"viewId\":2}", vids, keys, om));
        assertTrue(UndoService.menuMatchesView("PAGE", "ignored", "{\"url\":\"/menu-view/view-key-a\"}", vids, keys, om));
    }
}