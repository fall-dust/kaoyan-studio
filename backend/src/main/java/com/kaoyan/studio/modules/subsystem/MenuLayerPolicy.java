package com.kaoyan.studio.modules.subsystem;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.subsystem.entity.MenuNode;

import java.util.Comparator;

/**
 * 双层菜单纯规则：SYSTEM 公共骨架在前，USER 个人挂载在后；个人层不进入公共分组，公共层不进入个人分组。
 * 不依赖 Spring / 数据库，便于直接单测并复用于服务端读写校验。
 */
final class MenuLayerPolicy {
    static final String SYSTEM = "SYSTEM";
    static final String USER = "USER";

    private MenuLayerPolicy() {}

    static boolean isUserScope(String scopeType) {
        return USER.equals(scopeType);
    }

    static boolean isUserNode(MenuNode n) {
        return n != null && USER.equals(n.getScopeType());
    }

    static boolean isOwnedPersonal(MenuNode n, String uid) {
        return isUserNode(n) && uid != null && !uid.isBlank() && uid.equals(n.getUid());
    }

    static int layerRank(MenuNode n) {
        return isUserNode(n) ? 1 : 0;
    }

    /** 树/列表统一顺序：同子系统内公共层在前、个人层在后，各层内部按 sortOrder、id。 */
    static Comparator<MenuNode> flatDisplayComparator() {
        return Comparator
                .comparing(MenuNode::getSubsystemId, Comparator.nullsLast(Long::compareTo))
                .thenComparingInt(MenuLayerPolicy::layerRank)
                .thenComparing(n -> n.getSortOrder() == null ? 0 : n.getSortOrder())
                .thenComparing(MenuNode::getId, Comparator.nullsLast(Long::compareTo));
    }

    /**
     * 校验父级层级合法性（父级存在性与 nodeType=GROUP 由调用方校验）。
     * USER 个人节点父级仅允许 null 或同 uid 的 USER 个人节点；SYSTEM 公共节点父级不能是 USER 个人节点。
     */
    static void validateParentScope(String nodeScope, String nodeUid, MenuNode parent) {
        if (parent == null) return;
        boolean parentUser = USER.equals(parent.getScopeType());
        if (USER.equals(nodeScope)) {
            if (!parentUser || parent.getUid() == null || !parent.getUid().equals(nodeUid)) {
                throw new BizException(403, "个人菜单只能挂在空间根级（我的挂载区）或本人的个人分组下，不能挂入公共分组");
            }
        } else if (parentUser) {
            throw new BizException(403, "公共菜单骨架不能挂到个人分组下");
        }
    }
}
