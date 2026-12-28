package com.kaoyan.studio.modules.subsystem;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.subsystem.entity.MenuNode;
import com.kaoyan.studio.modules.subsystem.entity.Subsystem;
import com.kaoyan.studio.modules.subsystem.mapper.MenuNodeMapper;
import com.kaoyan.studio.modules.subsystem.mapper.SubsystemMapper;
import com.kaoyan.studio.security.OwnershipGuard;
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
    private final OwnershipGuard guard;

    public SubsystemService(SubsystemMapper subMapper, MenuNodeMapper menuMapper, JdbcTemplate jdbc, OwnershipGuard guard) {
        this.subMapper = subMapper;
        this.menuMapper = menuMapper;
        this.jdbc = jdbc;
        this.guard = guard;
    }

    public void updateById(Subsystem s) { subMapper.updateById(s); }

    public List<Subsystem> listVisible(String uid) {
        List<Subsystem> list = subMapper.selectList(new LambdaQueryWrapper<Subsystem>()
                .and(w -> w.eq(Subsystem::getVisibility, "PUBLIC").or().eq(Subsystem::getUid, uid))
                .eq(Subsystem::getStatus, "ACTIVE")
                .orderByAsc(Subsystem::getSortOrder, Subsystem::getId));
        Set<Long> hiddenIds = new HashSet<>();
        if (uid != null && !uid.isBlank() && !list.isEmpty()) {
            hiddenIds.addAll(jdbc.queryForList("SELECT subsystem_id FROM studio_user_space_pref WHERE uid=? AND hidden=1", Long.class, uid));
        }
        for (Subsystem s : list) s.setHiddenByMe(hiddenIds.contains(s.getId()));
        return list;
    }

    /** 个人空间轨隐藏/恢复：只对本人显示偏好生效，空间与菜单数据不动，其他用户不受影响 */
    @Transactional
    public void setSpaceHidden(Long id, boolean hidden) {
        String uid = CurrentUser.uid();
        Subsystem s = subMapper.selectById(id);
        if (s == null) throw new BizException(404, "空间不存在");
        boolean visibleToMe = "ACTIVE".equals(s.getStatus())
                && ("PUBLIC".equals(s.getVisibility()) || uid.equals(s.getUid()) || guard.isAdmin());
        if (!visibleToMe) throw new BizException(403, "该空间对你不可见，无法设置隐藏");
        jdbc.update("INSERT INTO studio_user_space_pref(uid, subsystem_id, hidden) VALUES(?,?,?) " +
                        "ON DUPLICATE KEY UPDATE hidden=VALUES(hidden)", uid, id, hidden ? 1 : 0);
    }

    public List<Subsystem> listAllAdmin() {
        return subMapper.selectList(new LambdaQueryWrapper<Subsystem>().orderByAsc(Subsystem::getSortOrder, Subsystem::getId));
    }

    // ==================== 空间自建与归属权限（公开空间仅管理员可写；私人空间归 uid 本人） ====================

    public boolean isAdmin() { return guard.isAdmin(); }

    public boolean canWriteSpace(Long subsystemId) {
        if (subsystemId == null) return false;
        if (guard.isAdmin()) return true;
        Subsystem s = subMapper.selectById(subsystemId);
        String uid = CurrentUser.uidOrNull();
        return s != null && uid != null && !uid.isBlank() && uid.equals(s.getUid());
    }

    public void assertSpaceWritable(Long subsystemId) {
        if (!canWriteSpace(subsystemId)) {
            throw new BizException(403, "只有空间所有者或管理员可以修改该空间及其菜单");
        }
    }

    private String normalizeCode(String raw) {
        String c = String.valueOf(raw).trim();
        if (!c.matches("^[A-Za-z0-9_-]{2,32}$")) {
            throw new BizException("空间编码需为 2-32 位字母、数字、下划线或短横线（如 english_01）");
        }
        return c;
    }

    private String generateUniqueCode() {
        for (int i = 0; i < 20; i++) {
            String c = "sp_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
            Long n = subMapper.selectCount(new LambdaQueryWrapper<Subsystem>().eq(Subsystem::getCode, c));
            if (n == null || n == 0) return c;
        }
        throw new BizException("空间编码生成冲突，请重试");
    }

    private boolean codeExists(String code) {
        Long n = subMapper.selectCount(new LambdaQueryWrapper<Subsystem>().eq(Subsystem::getCode, code));
        return n != null && n > 0;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> sanitizeSettings(Object raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (e.getKey() != null && !"env".equals(String.valueOf(e.getKey()))) {
                    out.put(String.valueOf(e.getKey()), e.getValue());
                }
            }
        }
        Map<String, Object> env = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> m && m.get("env") instanceof Map<?, ?> em) {
            for (Map.Entry<?, ?> e : em.entrySet()) {
                if (e.getKey() == null) continue;
                String k = String.valueOf(e.getKey()).trim();
                if (!k.matches("^[A-Za-z_][A-Za-z0-9_.-]{0,39}$")) {
                    throw new BizException("空间变量名不合法：" + k + "（需以字母或下划线开头，仅含字母数字_.-，不超过40字符）");
                }
                if (e.getValue() != null) {
                    String v = String.valueOf(e.getValue());
                    env.put(k, v.length() > 200 ? v.substring(0, 200) : v);
                }
                if (env.size() >= 50) break;
            }
        }
        out.put("env", env);
        return out;
    }

    private String toJson(Object obj) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(obj == null ? Map.of() : obj);
        } catch (Exception e) {
            throw new BizException("空间配置序列化失败");
        }
    }

    @Transactional
    public Subsystem createSpace(Subsystem body) {
        String uid = CurrentUser.uid();
        boolean admin = guard.isAdmin();
        String vis = admin && "PRIVATE".equalsIgnoreCase(String.valueOf(body.getVisibility())) ? "PRIVATE" : (admin ? "PUBLIC" : "PRIVATE");
        if (!admin) vis = "PRIVATE";
        String name = body.getName() != null ? body.getName().trim() : "";
        if (name.isEmpty()) throw new BizException("空间名称不能为空");
        if (name.length() > 50) name = name.substring(0, 50);
        String code = (body.getCode() != null && !body.getCode().isBlank()) ? normalizeCode(body.getCode()) : generateUniqueCode();
        if (codeExists(code)) throw new BizException("空间编码已存在：" + code + "，请换一个");
        String shortName = body.getShortName() != null ? body.getShortName().trim() : "";
        if (shortName.length() > 4) shortName = shortName.substring(0, 4);
        String icon = (body.getIcon() != null && !body.getIcon().isBlank()) ? body.getIcon() : "Folder";
        Integer maxSort = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order),0) FROM studio_subsystem", Integer.class);
        int sortOrder = body.getSortOrder() != null ? body.getSortOrder() : (maxSort != null ? maxSort + 10 : 100);
        String settingsJson = toJson(sanitizeSettings(body.getSettingsJson()));
        jdbc.update("INSERT INTO studio_subsystem(parent_id,code,name,short_name,icon,color,descr,visibility,uid,status,sort_order,settings_json) VALUES(NULL,?,?,?,?,?,?,?,?, 'ACTIVE', ?, ?)",
                code, name, shortName.isEmpty() ? null : shortName, icon, body.getColor(), body.getDescr(), vis, "PUBLIC".equals(vis) ? null : uid, sortOrder, settingsJson);
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        return subMapper.selectById(id);
    }

    @Transactional
    public Subsystem updateSpace(Long id, Subsystem body) {
        Subsystem cur = subMapper.selectById(id);
        if (cur == null) throw new BizException(404, "空间不存在");
        assertSpaceWritable(id);
        boolean admin = guard.isAdmin();
        String vis = cur.getVisibility();
        if (admin && body.getVisibility() != null && !body.getVisibility().isBlank()) {
            vis = "PUBLIC".equalsIgnoreCase(body.getVisibility()) ? "PUBLIC" : "PRIVATE";
        }
        if (!admin) vis = "PUBLIC".equalsIgnoreCase(cur.getVisibility()) ? cur.getVisibility() : "PRIVATE";
        String newUid = "PUBLIC".equals(vis) ? null : (cur.getUid() != null ? cur.getUid() : CurrentUser.uid());
        String name = (body.getName() != null && !body.getName().isBlank()) ? body.getName().trim() : cur.getName();
        if (name.length() > 50) name = name.substring(0, 50);
        String code = cur.getCode();
        if (body.getCode() != null && !body.getCode().isBlank() && !cur.getCode().equalsIgnoreCase(body.getCode().trim())) {
            code = normalizeCode(body.getCode());
            if (codeExists(code)) throw new BizException("空间编码已存在：" + code + "，请换一个");
        }
        String shortName = body.getShortName() != null ? body.getShortName().trim() : cur.getShortName();
        if (shortName != null && shortName.length() > 4) shortName = shortName.substring(0, 4);
        String icon = body.getIcon() != null && !body.getIcon().isBlank() ? body.getIcon() : cur.getIcon();
        Integer sortOrder = body.getSortOrder() != null ? body.getSortOrder() : cur.getSortOrder();
        Object rawSettings = body.getSettingsJson() != null ? body.getSettingsJson() : cur.getSettingsJson();
        String settingsJson = toJson(sanitizeSettings(rawSettings));
        String status = cur.getStatus();
        if (admin && body.getStatus() != null && List.of("ACTIVE", "DISABLED", "ARCHIVED").contains(body.getStatus())) {
            status = body.getStatus();
        }
        Subsystem patch = new Subsystem();
        patch.setId(id);
        patch.setCode(code);
        patch.setName(name);
        patch.setShortName(shortName);
        patch.setIcon(icon);
        patch.setVisibility(vis);
        patch.setUid(newUid);
        patch.setStatus(status);
        patch.setSortOrder(sortOrder);
        patch.setSettingsJson(sanitizeSettings(rawSettings));
        patch.setUpdatedAt(java.time.LocalDateTime.now());
        subMapper.updateById(patch);
        return subMapper.selectById(id);
    }

    @Transactional
    public void deleteSpace(Long id) {
        assertSpaceWritable(id);
        deleteSubsystem(id);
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
        if (Boolean.FALSE.equals(s.getDeletable())) throw new BizException("该空间受保护不可删除，如需收起可将其隐藏或停用");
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
        all = filterOtherPrivateSpaceMenus(all);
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

    private List<MenuNode> filterOtherPrivateSpaceMenus(List<MenuNode> all) {
        if (guard.isAdmin() || all == null || all.isEmpty()) return all;
        String uid = CurrentUser.uidOrNull();
        Set<Long> hiddenSubIds = new HashSet<>();
        for (Subsystem s : subMapper.selectList(new LambdaQueryWrapper<Subsystem>().ne(Subsystem::getVisibility, "PUBLIC"))) {
            if (s.getUid() == null || !s.getUid().equals(uid)) hiddenSubIds.add(s.getId());
        }
        if (hiddenSubIds.isEmpty()) return all;
        return all.stream().filter(n -> n.getSubsystemId() == null || !hiddenSubIds.contains(n.getSubsystemId())).collect(Collectors.toList());
    }

    public List<MenuNode> menuMapperList(LambdaQueryWrapper<MenuNode> q) {
        List<MenuNode> all = menuMapper.selectList(q);
        all = filterOtherPrivateSpaceMenus(all);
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
        assertSpaceWritable(node.getSubsystemId());
        if (node.getId() != null) {
            MenuNode exist = menuMapper.selectById(node.getId());
            if (exist == null) throw new BizException(404, "菜单不存在");
            if (!Objects.equals(exist.getSubsystemId(), node.getSubsystemId())) assertSpaceWritable(exist.getSubsystemId());
        }
        if (node.getTitle() == null || node.getTitle().isBlank()) throw new BizException("菜单标题不能为空");
        if (node.getNodeType() == null) node.setNodeType("PAGE");
        if (!List.of("PAGE", "GROUP").contains(node.getNodeType())) throw new BizException("菜单类型只支持 PAGE / GROUP");
        if (node.getHidden() == null) node.setHidden(false);
        if (node.getIcon() == null || node.getIcon().isBlank()) node.setIcon("Circle");
        String vk = node.getViewKey() != null && !node.getViewKey().isBlank() ? node.getViewKey().trim() : null;
        if (node.getParentId() != null && Objects.equals(node.getParentId(), node.getId())) throw new BizException("父菜单不能是自身");
        validateParentBelongsSameSubsystem(node.getParentId(), node.getSubsystemId());
        if ("PAGE".equals(node.getNodeType()) && node.getId() != null) {
            Integer childCnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_menu_node WHERE parent_id=?", Integer.class, node.getId());
            if (childCnt != null && childCnt > 0) throw new BizException("该分组下仍有 " + childCnt + " 个子菜单，请先移走子菜单后再改为页面菜单");
        }

        if (node.getId() == null) {
            assertMenuAcyclicAgainstDb(node.getId(), node.getParentId(), node.getSubsystemId(), null);
            if (node.getSortOrder() == null) {
                Integer max = jdbc.queryForObject("SELECT MAX(sort_order) FROM studio_menu_node WHERE subsystem_id=? AND parent_id <=> ?",
                        Integer.class, node.getSubsystemId(), node.getParentId());
                node.setSortOrder((max == null ? 0 : max) + 10);
            }
            node.setViewKey(vk);
            menuMapper.insert(node);
        } else {
            MenuNode cur = menuMapper.selectById(node.getId());
            if (cur == null) throw new BizException(404, "菜单不存在");
            assertMenuAcyclicAgainstDb(cur.getId(), node.getParentId(), node.getSubsystemId(), null);
            cur.setTitle(node.getTitle());
            if (node.getShortLabel() != null) cur.setShortLabel(node.getShortLabel());
            if (node.getIcon() != null) cur.setIcon(node.getIcon());
            if (node.getNodeType() != null) cur.setNodeType(node.getNodeType());
            if (node.getHidden() != null) cur.setHidden(node.getHidden());
            if (node.getSubsystemId() != null) cur.setSubsystemId(node.getSubsystemId());
            if (node.getSortOrder() != null) cur.setSortOrder(node.getSortOrder());
            if (node.getConfigJson() != null) cur.setConfigJson(node.getConfigJson());
            menuMapper.updateById(cur);
            // parent_id 与 view_key 允许显式置 NULL，必须走 JdbcTemplate 直写
            jdbc.update("UPDATE studio_menu_node SET parent_id=?, view_key=?, short_label=? WHERE id=?",
                    node.getParentId(), vk, node.getShortLabel() != null ? node.getShortLabel() : cur.getShortLabel(), cur.getId());
            node.setId(cur.getId());
        }
    }

    private void validateParentBelongsSameSubsystem(Long parentId, Long subsystemId) {
        if (parentId == null) return;
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT subsystem_id, node_type FROM studio_menu_node WHERE id=?", parentId);
        if (rows.isEmpty()) throw new BizException("父级菜单不存在：" + parentId);
        Long pSub = rows.get(0).get("subsystem_id") != null ? ((Number) rows.get(0).get("subsystem_id")).longValue() : null;
        if (!Objects.equals(pSub, subsystemId)) throw new BizException("父级菜单必须属于同一空间");
        if (!"GROUP".equals(rows.get(0).get("node_type"))) throw new BizException("视图或页面菜单下不能挂子菜单，请选择「分组」目录作为父级（或挂在空间根级）");
    }

    private void assertMenuAcyclicAgainstDb(Long movingId, Long parentId, Long subsystemId, Map<Long, Long> overrides) {
        if (parentId == null) return;
        Map<Long, Long> parentMap = new HashMap<>();
        Map<Long, Long> subMap = new HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT id, parent_id, subsystem_id FROM studio_menu_node")) {
            Long id = ((Number) r.get("id")).longValue();
            Object pid = r.get("parent_id");
            parentMap.put(id, pid == null ? null : ((Number) pid).longValue());
            subMap.put(id, ((Number) r.get("subsystem_id")).longValue());
        }
        subMap.putIfAbsent(subsystemId < 0 ? Long.MIN_VALUE : subsystemId, subsystemId);
        Map<Long, Long> ov = overrides != null ? overrides : Map.of();
        if (movingId != null) {
            subMap.put(movingId, subsystemId);
            try {
                MenuTreeOrder.validateMove(movingId, parentId, subMap, parentMap, ov);
            } catch (IllegalArgumentException e) {
                throw new BizException(e.getMessage());
            }
        } else {
            // 新建节点尚未入库，只需确认从 parentId 向上不会绕回自身（自环已由父级存在检查排除，父级链自身若有环一并拦截）
            Long cur = parentId;
            Set<Long> seen = new HashSet<>();
            while (cur != null && seen.add(cur)) cur = parentMap.get(cur);
            if (cur != null) throw new BizException("父级菜单链存在循环");
            if (!subMap.containsKey(parentId) || !subMap.get(parentId).equals(subsystemId)) {
                validateParentBelongsSameSubsystem(parentId, subsystemId);
            }
        }
    }

    @Transactional
    public void reorderMenus(Long subsystemId, List<Long> orderedIds) {
        assertSpaceWritable(subsystemId);
        int ord = 10;
        for (Long mid : orderedIds) {
            jdbc.update("UPDATE studio_menu_node SET sort_order=? WHERE id=? AND subsystem_id=?", ord, mid, subsystemId);
            ord += 10;
        }
    }

    /** 菜单树拖拽落点批量持久化：同时更新 parent_id 与同级 sort_order（含移到根级 parent_id=NULL），事务内防环与跨空间保护。 */
    @Transactional
    public void moveMenuItems(List<Map<String, Object>> items) {
        if (items == null || items.isEmpty()) return;
        Map<Long, Long> parentMap = new HashMap<>();
        Map<Long, Long> subMap = new HashMap<>();
        Map<Long, String> typeMap = new HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT id, parent_id, subsystem_id, node_type FROM studio_menu_node")) {
            Long id = ((Number) r.get("id")).longValue();
            Object pid = r.get("parent_id");
            parentMap.put(id, pid == null ? null : ((Number) pid).longValue());
            subMap.put(id, ((Number) r.get("subsystem_id")).longValue());
            typeMap.put(id, String.valueOf(r.get("node_type")));
        }
        Set<Long> touchedSubs = new HashSet<>();
        for (Map<String, Object> it : items) {
            Long id = Long.valueOf(String.valueOf(it.get("id")));
            if (subMap.containsKey(id)) touchedSubs.add(subMap.get(id));
        }
        for (Long sid : touchedSubs) assertSpaceWritable(sid);
        Map<Long, Long> overrides = MenuTreeOrder.mergeOverrides(items);
        for (Map<String, Object> it : items) {
            Long id = Long.valueOf(String.valueOf(it.get("id")));
            Long pid = overrides.get(id);
            if (pid != null && !"GROUP".equals(typeMap.get(pid))) {
                throw new BizException("视图或页面菜单下不能挂子菜单，只能移到「分组」目录内或同级位置");
            }
            try {
                MenuTreeOrder.validateMove(id, pid, subMap, parentMap, overrides);
            } catch (IllegalArgumentException e) {
                throw new BizException(e.getMessage());
            }
            Integer so = it.get("sortOrder") != null ? Integer.valueOf(String.valueOf(it.get("sortOrder"))) : 0;
            jdbc.update("UPDATE studio_menu_node SET parent_id=?, sort_order=? WHERE id=?", pid, so, id);
        }
    }

    @Transactional
    public void deleteMenuNode(Long id) {
        MenuNode target = menuMapper.selectById(id);
        if (target == null) return;
        assertSpaceWritable(target.getSubsystemId());
        List<MenuNode> all = menuMapper.selectList(new LambdaQueryWrapper<MenuNode>().eq(MenuNode::getSubsystemId, target.getSubsystemId()));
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
