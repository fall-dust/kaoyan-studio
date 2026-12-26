package com.kaoyan.studio.modules.subsystem;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.subsystem.entity.MenuNode;
import com.kaoyan.studio.modules.subsystem.entity.Subsystem;
import com.kaoyan.studio.modules.subsystem.mapper.MenuNodeMapper;
import com.kaoyan.studio.modules.subsystem.mapper.SubsystemMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.stream.Collectors;

@Service
public class SubsystemService {
    private final SubsystemMapper subMapper;
    private final MenuNodeMapper menuMapper;
    private final JdbcTemplate jdbc;

    public SubsystemService(SubsystemMapper subMapper, MenuNodeMapper menuMapper, JdbcTemplate jdbc) {
        this.subMapper = subMapper;
        this.menuMapper = menuMapper;
        this.jdbc = jdbc;
    }

    public void updateById(Subsystem s) { subMapper.updateById(s); }

    public List<Subsystem> listVisible(String uid) {
        return subMapper.selectList(new LambdaQueryWrapper<Subsystem>()
                .and(w -> w.eq(Subsystem::getVisibility, "PUBLIC").or().eq(Subsystem::getUid, uid))
                .eq(Subsystem::getStatus, "ACTIVE")
                .orderByAsc(Subsystem::getSortOrder, Subsystem::getId));
    }

    public List<Subsystem> listAllAdmin() {
        return subMapper.selectList(new LambdaQueryWrapper<Subsystem>().orderByAsc(Subsystem::getSortOrder, Subsystem::getId));
    }

    @Transactional
    public Subsystem saveSubsystem(Subsystem body) {
        if (body.getId() != null) {
            Subsystem cur = subMapper.selectById(body.getId());
            if (cur != null) {
                if (body.getCode() == null || body.getCode().isBlank()) body.setCode(cur.getCode());
                if (body.getName() == null || body.getName().isBlank()) body.setName(cur.getName());
                if (body.getStatus() == null) body.setStatus(cur.getStatus());
                if (body.getVisibility() == null) body.setVisibility(cur.getVisibility());
                if (body.getIcon() == null) body.setIcon(cur.getIcon());
                if (body.getSortOrder() == null) body.setSortOrder(cur.getSortOrder());
                if (body.getParentId() == null) body.setParentId(cur.getParentId());
            }
        }
        if (body.getCode() == null || body.getCode().isBlank()) throw new BizException("子系统编码不能为空");
        if (body.getName() == null || body.getName().isBlank()) throw new BizException("子系统名称不能为空");
        if (body.getVisibility() == null) body.setVisibility("PUBLIC");
        if (body.getStatus() == null) body.setStatus("ACTIVE");
        if (body.getIcon() == null) body.setIcon("Folder");
        if (body.getSortOrder() == null) body.setSortOrder(100);
        if (body.getParentId() != null && Objects.equals(body.getParentId(), body.getId())) {
            throw new BizException("父级不能是自身");
        }
        subMapper.insertOrUpdate(body);
        body.setEnabled(null);
        return body;
    }

    @Transactional
    public void deleteSubsystem(Long id) {
        Subsystem s = subMapper.selectById(id);
        if (s == null) return;
        if ("global".equals(s.getCode())) throw new BizException("平台治理默认域不可删除");
        long children = subMapper.selectCount(new LambdaQueryWrapper<Subsystem>().eq(Subsystem::getParentId, id));
        if (children > 0) throw new BizException("请先移除或移动下级子系统再删除");
        menuMapper.delete(new LambdaQueryWrapper<MenuNode>().eq(MenuNode::getSubsystemId, id));
        subMapper.deleteById(id);
    }

    public List<Map<String, Object>> menuTree(Long subsystemId, boolean includeHidden) {
        LambdaQueryWrapper<MenuNode> q = new LambdaQueryWrapper<>();
        if (subsystemId != null) q.eq(MenuNode::getSubsystemId, subsystemId);
        else {
            List<Long> activeIds = subMapper.selectList(new LambdaQueryWrapper<Subsystem>()
                            .eq(Subsystem::getStatus, "ACTIVE")).stream()
                    .map(Subsystem::getId).collect(Collectors.toList());
            if (activeIds.isEmpty()) return new ArrayList<>();
            q.in(MenuNode::getSubsystemId, activeIds);
        }
        if (!includeHidden) q.eq(MenuNode::getHidden, false);
        q.orderByAsc(MenuNode::getSortOrder, MenuNode::getId);
        List<MenuNode> all = menuMapper.selectList(q);
        // 菜单项若指向某用户的私有视图，对非本人不可见（不在导航中泄露他人私有视图入口）
        String curUid = CurrentUser.uidOrNull();
        List<String> vks = all.stream().map(MenuNode::getViewKey).filter(k -> k != null && !k.isBlank()).distinct().toList();
        Set<String> hiddenViewKeys = new HashSet<>();
        if (curUid != null && !curUid.isBlank() && !vks.isEmpty()) {
            String in = "(" + String.join(",", vks.stream().map(x -> "?").toList()) + ")";
            for (Map<String, Object> row : jdbc.queryForList("SELECT view_key, scope_type, uid FROM studio_view_def WHERE view_key IN " + in, vks.toArray())) {
                if ("USER".equals(String.valueOf(row.get("scope_type"))) && !curUid.equals(String.valueOf(row.get("uid")))) {
                    hiddenViewKeys.add(String.valueOf(row.get("view_key")));
                }
            }
        }
        if (hiddenViewKeys.isEmpty()) return buildTree(all);
        List<MenuNode> visibleNodes = all.stream().filter(n -> n.getViewKey() == null || !hiddenViewKeys.contains(n.getViewKey())).collect(Collectors.toList());
        // 若某分组原本有子节点但子节点全部因私有视图被过滤，同步隐藏空壳分组
        Set<Long> childParentIds = all.stream().map(MenuNode::getParentId).filter(Objects::nonNull).collect(Collectors.toSet());
        Set<Long> remainParentIds = visibleNodes.stream().map(MenuNode::getParentId).filter(Objects::nonNull).collect(Collectors.toSet());
        Set<Long> emptyGroups = childParentIds.stream().filter(pid -> !remainParentIds.contains(pid)).collect(Collectors.toSet());
        if (!emptyGroups.isEmpty()) {
            visibleNodes = visibleNodes.stream().filter(n -> !emptyGroups.contains(n.getId())).collect(Collectors.toList());
        }
        return buildTree(visibleNodes);
    }

    public List<MenuNode> menuMapperList(LambdaQueryWrapper<MenuNode> q) {
        List<MenuNode> all = menuMapper.selectList(q);
        String curUid = CurrentUser.uidOrNull();
        if (curUid == null || curUid.isBlank() || all.isEmpty()) return all;
        List<String> vks = all.stream().map(MenuNode::getViewKey).filter(k -> k != null && !k.isBlank()).distinct().toList();
        if (vks.isEmpty()) return all;
        Set<String> hiddenViewKeys = new HashSet<>();
        String in = "(" + String.join(",", vks.stream().map(x -> "?").toList()) + ")";
        for (Map<String, Object> row : jdbc.queryForList("SELECT view_key, scope_type, uid FROM studio_view_def WHERE view_key IN " + in, vks.toArray())) {
            if ("USER".equals(String.valueOf(row.get("scope_type"))) && !curUid.equals(String.valueOf(row.get("uid")))) {
                hiddenViewKeys.add(String.valueOf(row.get("view_key")));
            }
        }
        if (hiddenViewKeys.isEmpty()) return all;
        return all.stream().filter(n -> n.getViewKey() == null || !hiddenViewKeys.contains(n.getViewKey())).collect(Collectors.toList());
    }

    public List<Map<String, Object>> buildTree(List<MenuNode> all) {
        Map<Long, Map<String, Object>> byId = new LinkedHashMap<>();
        for (MenuNode n : all) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", n.getId());
            m.put("subsystemId", n.getSubsystemId());
            m.put("parentId", n.getParentId());
            m.put("title", n.getTitle());
            m.put("shortLabel", n.getShortLabel());
            m.put("icon", n.getIcon());
            m.put("viewKey", n.getViewKey());
            m.put("nodeType", n.getNodeType());
            m.put("hidden", n.getHidden());
            m.put("sortOrder", n.getSortOrder());
            m.put("config", n.getConfigJson());
            m.put("children", new ArrayList<Map<String, Object>>());
            byId.put(n.getId(), m);
        }
        List<Map<String, Object>> roots = new ArrayList<>();
        for (MenuNode n : all) {
            Map<String, Object> node = byId.get(n.getId());
            Map<String, Object> parent = n.getParentId() == null ? null : byId.get(n.getParentId());
            if (parent != null && !Objects.equals(parent.get("id"), node.get("id"))) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> children = (List<Map<String, Object>>) parent.get("children");
                children.add(node);
            } else {
                roots.add(node);
            }
        }
        return roots;
    }

    @Transactional
    public void saveMenuNode(MenuNode node) {
        if (node.getSubsystemId() == null) throw new BizException("菜单必须指定所属子系统");
        if (node.getTitle() == null || node.getTitle().isBlank()) throw new BizException("菜单标题不能为空");
        if (node.getNodeType() == null) node.setNodeType("PAGE");
        if (node.getHidden() == null) node.setHidden(false);
        if (node.getIcon() == null) node.setIcon("Circle");
        if (node.getSortOrder() == null) node.setSortOrder(0);
        if (node.getParentId() != null && Objects.equals(node.getParentId(), node.getId())) throw new BizException("父菜单不能是自身");
        menuMapper.insertOrUpdate(node);
    }

    @Transactional
    public void reorderMenus(Long subsystemId, List<Long> orderedIds) {
        int i = 0;
        for (Long mid : orderedIds) {
            MenuNode n = new MenuNode();
            n.setId(mid);
            n.setSortOrder(i++);
            menuMapper.updateById(n);
        }
    }

    @Transactional
    public void deleteMenuNode(Long id) {
        List<MenuNode> all = menuMapper.selectList(new LambdaQueryWrapper<MenuNode>().eq(MenuNode::getSubsystemId,
                menuMapper.selectById(id) == null ? -1L : menuMapper.selectById(id).getSubsystemId()));
        Set<Long> toDelete = new HashSet<>();
        toDelete.add(id);
        boolean changed = true;
        while (changed) {
            changed = false;
            for (MenuNode n : all) {
                if (n.getParentId() != null && toDelete.contains(n.getParentId()) && !toDelete.contains(n.getId())) {
                    toDelete.add(n.getId());
                    changed = true;
                }
            }
        }
        for (Long mid : toDelete) menuMapper.deleteById(mid);
    }
}
