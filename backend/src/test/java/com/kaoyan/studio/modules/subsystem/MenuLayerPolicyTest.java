package com.kaoyan.studio.modules.subsystem;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.subsystem.entity.MenuNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MenuLayerPolicyTest {

    private static MenuNode node(long id, String scope, String uid, Integer sortOrder) {
        MenuNode n = new MenuNode();
        n.setId(id);
        n.setSubsystemId(1L);
        n.setScopeType(scope);
        n.setUid(uid);
        n.setSortOrder(sortOrder);
        n.setNodeType("GROUP");
        return n;
    }

    @Test
    void personalNodeOnlyUnderRootOrOwnPersonalGroup() {
        assertDoesNotThrow(() -> MenuLayerPolicy.validateParentScope("USER", "u1", null));
        assertDoesNotThrow(() -> MenuLayerPolicy.validateParentScope("USER", "u1", node(10, "USER", "u1", 10)));

        MenuNode sharedGroup = node(20, "SYSTEM", null, 10);
        BizException crossShared = assertThrows(BizException.class,
                () -> MenuLayerPolicy.validateParentScope("USER", "u1", sharedGroup));
        assertEquals(403, crossShared.getCode());

        MenuNode otherGroup = node(30, "USER", "u2", 10);
        assertThrows(BizException.class, () -> MenuLayerPolicy.validateParentScope("USER", "u1", otherGroup));

        assertThrows(BizException.class, () ->
                MenuLayerPolicy.validateParentScope("SYSTEM", null, node(40, "USER", "u1", 10)));
        assertDoesNotThrow(() -> MenuLayerPolicy.validateParentScope("SYSTEM", null, sharedGroup));
    }

    @Test
    void displayOrderPutsPublicSkeletonBeforePersonalRegardlessOfSortNumbers() {
        List<MenuNode> list = new ArrayList<>(List.of(
                node(5, "USER", "u1", 10),
                node(2, "SYSTEM", null, 20),
                node(1, "SYSTEM", null, 10),
                node(6, "USER", "u1", 20)
        ));
        list.sort(MenuLayerPolicy.flatDisplayComparator());
        assertEquals(List.of(1L, 2L, 5L, 6L), list.stream().map(MenuNode::getId).toList());
    }

    @Test
    void personalOwnershipNeverConfusedWithSystemRowCarryingStaleUid() {
        MenuNode systemWithStaleUid = node(1, "SYSTEM", "u1", 10);
        assertFalse(MenuLayerPolicy.isUserNode(systemWithStaleUid));
        assertFalse(MenuLayerPolicy.isOwnedPersonal(systemWithStaleUid, "u1"));
        assertTrue(MenuLayerPolicy.isOwnedPersonal(node(2, "USER", "u1", 10), "u1"));
    }
}
