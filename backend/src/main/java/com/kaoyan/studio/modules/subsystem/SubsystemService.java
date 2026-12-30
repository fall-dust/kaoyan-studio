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
                && ("PUBLIC".equals(s.getVisibility()) || uid.equals(s.getUid()));
        if (!visibleToMe) throw new BizException(403, "该空间对你不可见，无法设置隐藏");
        jdbc.update("INSERT INTO studio_user_space_pref(uid, subsystem_id, hidden) VALUES(?,?,?) " +
                        "ON DUPLICATE KEY UPDATE hidden=VALUES(hidden)", uid, id, hidden ? 1 : 0);
    }

    /**
     * 系统治理页的空间列表：公共空间（任何管理员可治理）+ 当前管理员自己的私人空间。
     * 其他用户的私人空间属于其个人资产，不能混入平台治理列表（也避免同名私人空间看起来像重复子系统）。
     */
    public List<Subsystem> listAllAdmin() {
        String uid = CurrentUser.uidOrNull();
        LambdaQueryWrapper<Subsystem> q = new LambdaQueryWrapper<Subsystem>()
                .orderByAsc(Subsystem::getSortOrder, Subsystem::getId);
        if (uid != null && !uid.isBlank()) {
            q.and(w -> w.eq(Subsystem::getVisibility, "PUBLIC").or().eq(Subsystem::getUid, uid));
        } else {
            q.eq(Subsystem::getVisibility, "PUBLIC");
        }
        return subMapper.selectList(q);
    }

    // ==================== 空间自建与归属权限（公开空间仅管理员可写；私人空间归 uid 本人） ====================

    public boolean isAdmin() { return guard.isAdmin(); }

    public boolean canWriteSpace(Long subsystemId) {
        if (subsystemId == null) return false;
        Subsystem s = subMapper.selectById(subsystemId);
        String uid = CurrentUser.uidOrNull();
        if (s == null || uid == null || uid.isBlank()) return false;
        // 公开空间仅管理员可写；私人空间只归 uid 本人（管理员也不例外）
        if ("PUBLIC".equals(s.getVisibility())) return guard.isAdmin();
        return uid.equals(s.getUid());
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

    /**
     * 空间名称防重（按可见命名空间，不做全局一刀切）：
     * - 公共空间对所有用户可见，因此 PUBLIC 名称需全局唯一（含他人私人空间，避免他人同时看到同名公共/私人空间）；
     * - 私人空间只对本人可见，不得与公共空间或本人其他私人空间同名，但允许不同用户的私人空间同名。
     */
    private void assertSpaceNameAvailable(String name, String visibility, String ownerUid, Long excludeId) {
        String nm = name == null ? "" : name.trim();
        long exclude = excludeId == null ? -1L : excludeId;
        Long cnt;
        if ("PUBLIC".equals(visibility)) {
            cnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_subsystem WHERE name=? AND id<>?", Long.class, nm, exclude);
        } else {
            cnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_subsystem WHERE name=? AND id<>? AND (visibility='PUBLIC' OR uid=?)",
                    Long.class, nm, exclude, ownerUid);
        }
        if (cnt != null && cnt > 0) {
            throw new BizException(409, "已存在同名空间「" + nm + "」，请换一个名称");
        }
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
        assertSpaceNameAvailable(name, vis, "PUBLIC".equals(vis) ? null : uid, null);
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
        boolean namespaceChanged = !Objects.equals(name, cur.getName()) || !Objects.equals(vis, cur.getVisibility())
                || !Objects.equals(newUid, cur.getUid());
        if (namespaceChanged) assertSpaceNameAvailable(name, vis, "PUBLIC".equals(vis) ? null : newUid, id);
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

    private static final String SCOPE_SYSTEM = "SYSTEM";
    private static final String SCOPE_USER = "USER";
    private static final com.fasterxml.jackson.databind.ObjectMapper MENU_JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private static final java.util.regex.Pattern VIEW_PATH_PATTERN =
            java.util.regex.Pattern.compile("(?:^|/)(?:view|menu-view)/([^/?#]+)");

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
        List<MenuNode> all = filterVisibleMenus(menuMapper.selectList(q), includeHidden);
        return buildTree(all);
    }

    private List<MenuNode> filterOtherPrivateSpaceMenus(List<MenuNode> all) {
        if (all == null || all.isEmpty()) return all;
        String uid = CurrentUser.uidOrNull();
        Set<Long> hiddenSubIds = new HashSet<>();
        for (Subsystem s : subMapper.selectList(new LambdaQueryWrapper<Subsystem>().ne(Subsystem::getVisibility, "PUBLIC"))) {
            if (s.getUid() == null || !s.getUid().equals(uid)) hiddenSubIds.add(s.getId());
        }
        if (hiddenSubIds.isEmpty()) return all;
        return all.stream().filter(n -> n.getSubsystemId() == null || !hiddenSubIds.contains(n.getSubsystemId())).collect(Collectors.toList());
    }

    /** 统一读过滤：空间可见 + 个人层仅本人可见 + 隐藏项按可管理范围放行 + 目标私有视图不泄露。树、扁平列表共用。 */
    private List<MenuNode> filterVisibleMenus(List<MenuNode> raw, boolean includeHidden) {
        List<MenuNode> all = filterOtherPrivateSpaceMenus(raw);
        String curUid = CurrentUser.uidOrNull();
        Map<Long, Subsystem> subMap = new HashMap<>();
        for (Subsystem s : subMapper.selectList(null)) subMap.put(s.getId(), s);

        List<MenuNode> scopeAndHidden = new ArrayList<>();
        for (MenuNode n : all) {
            if (isUserNode(n)) {
                if (curUid == null || !curUid.equals(n.getUid())) continue;
            }
            if (Boolean.TRUE.equals(n.getHidden())) {
                if (!includeHidden) continue;
                if (!isUserNode(n) && !canWriteSpaceWith(subMap, n.getSubsystemId(), curUid)) continue;
            }
            scopeAndHidden.add(n);
        }

        Map<Long, Map<String, Object>> viewById = new HashMap<>();
        Map<String, Map<String, Object>> viewByKey = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT id, view_key, scope_type, uid FROM studio_view_def")) {
            viewById.put(((Number) row.get("id")).longValue(), row);
            if (row.get("view_key") != null) viewByKey.put(String.valueOf(row.get("view_key")), row);
        }

        List<MenuNode> visibleNodes = new ArrayList<>();
        for (MenuNode n : scopeAndHidden) {
            if (isForeignPrivateViewNode(n, curUid, viewById, viewByKey)) continue;
            visibleNodes.add(n);
        }
        // 若某分组原本有可见子节点但子节点全部因私有目标视图被过滤，同步隐藏空壳分组（只在过滤后集合计算，不泄露他人个人节点存在）
        Set<Long> childParentIds = scopeAndHidden.stream().map(MenuNode::getParentId).filter(Objects::nonNull).collect(Collectors.toSet());
        Set<Long> remainParentIds = visibleNodes.stream().map(MenuNode::getParentId).filter(Objects::nonNull).collect(Collectors.toSet());
        Set<Long> emptyGroups = childParentIds.stream().filter(pid -> !remainParentIds.contains(pid)).collect(Collectors.toSet());
        if (!emptyGroups.isEmpty()) {
            visibleNodes = visibleNodes.stream().filter(n -> !emptyGroups.contains(n.getId())).collect(Collectors.toList());
        }
        visibleNodes.sort(MenuLayerPolicy.flatDisplayComparator());
        return visibleNodes;
    }

    public List<MenuNode> menuMapperList(LambdaQueryWrapper<MenuNode> q) {
        List<MenuNode> all = menuMapper.selectList(q);
        // 扁平列表（菜单管理、挂载选择、AI 清单）保留调用方可管理的隐藏项，由展示层自行跳过 hidden=true
        return filterVisibleMenus(all, true);
    }

    /** 供 AI 工作台等内部读取「当前登录用户实际可见的菜单节点」（不含隐藏项与他人个人项）。 */
    public List<MenuNode> listCurrentUserVisibleMenus() {
        return menuMapperList(new LambdaQueryWrapper<MenuNode>()).stream()
                .filter(n -> !Boolean.TRUE.equals(n.getHidden()))
                .collect(Collectors.toList());
    }

    private boolean canWriteSpaceWith(Map<Long, Subsystem> subMap, Long subsystemId, String curUid) {
        if (subsystemId == null) return false;
        Subsystem s = subMap.get(subsystemId);
        if (s == null || curUid == null || curUid.isBlank()) return false;
        if ("PUBLIC".equals(s.getVisibility())) return guard.isAdmin();
        return curUid.equals(s.getUid());
    }

    private boolean isUserNode(MenuNode n) {
        return MenuLayerPolicy.isUserNode(n);
    }

    private String scopeOf(MenuNode n) {
        return isUserNode(n) ? SCOPE_USER : SCOPE_SYSTEM;
    }

    private boolean isForeignPrivateViewNode(MenuNode n, String curUid,
                                             Map<Long, Map<String, Object>> viewById,
                                             Map<String, Map<String, Object>> viewByKey) {
        if ("GROUP".equals(n.getNodeType())) return false;
        // 兼容历史按 view_key 过滤私有视图的规则
        if (n.getViewKey() != null && !n.getViewKey().isBlank()) {
            Map<String, Object> vkRow = viewByKey.get(n.getViewKey());
            if (vkRow != null && isOtherUserView(vkRow, curUid)) return true;
        }
        Map<String, Object> target = resolveTargetViewMap(n, viewById, viewByKey);
        return target != null && isOtherUserView(target, curUid);
    }

    private boolean isOtherUserView(Map<String, Object> v, String curUid) {
        if (v == null || !SCOPE_USER.equals(String.valueOf(v.get("scope_type")))) return false;
        String owner = v.get("uid") == null ? "" : String.valueOf(v.get("uid"));
        return curUid == null || !curUid.equals(owner);
    }

    /** 与前端 AppShell.menuNodeToUrl 及 UndoService.menuMatchesView 一致：非空 cfg.url 优先，其次 cfg.viewId，最后 view_key。 */
    private Map<String, Object> resolveTargetViewMap(MenuNode n, Map<Long, Map<String, Object>> byId,
                                                     Map<String, Map<String, Object>> byKey) {
        if ("GROUP".equals(n.getNodeType())) return null;
        Map<String, Object> cfg = cfgMap(n.getConfigJson());
        Object urlObj = cfg.get("url");
        String url = urlObj == null ? "" : String.valueOf(urlObj).trim();
        if (!url.isEmpty()) {
            String path = url.split("[?#]", 2)[0];
            java.util.regex.Matcher mt = VIEW_PATH_PATTERN.matcher(path);
            if (!mt.find()) return null;
            String token = mt.group(1);
            if (token.matches("^\\d+$")) return byId.get(Long.valueOf(token));
            return byKey.get(token);
        }
        Object vidObj = cfg.get("viewId");
        if (vidObj != null && String.valueOf(vidObj).trim().matches("^\\d+(\\.0)?$")) {
            double d = Double.parseDouble(String.valueOf(vidObj));
            if (d > 0) return byId.get((long) d);
        }
        if (n.getViewKey() != null && !n.getViewKey().isBlank()) {
            Map<String, Object> row = byKey.get(n.getViewKey());
            if (row != null) return row;
            String vk = n.getViewKey().trim();
            if (vk.matches("^\\d+$")) return byId.get(Long.valueOf(vk));
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> cfgMap(Object raw) {
        if (raw instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) if (e.getKey() != null) out.put(String.valueOf(e.getKey()), e.getValue());
            return out;
        }
        if (raw instanceof String s && !s.isBlank()) {
            try {
                return MENU_JSON.readValue(s, new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() {});
            } catch (Exception ignored) {}
        }
        return new LinkedHashMap<>();
    }

    public List<Map<String, Object>> buildTree(List<MenuNode> all) {
        Map<Long, Map<String, Object>> byId = new LinkedHashMap<>();
        for (MenuNode n : all) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", n.getId());
            m.put("subsystemId", n.getSubsystemId());
            m.put("scopeType", scopeOf(n));
            m.put("uid", isUserNode(n) ? n.getUid() : null);
            m.put("parentId", n.getParentId());
            m.put("title", n.getTitle());
            m.put("shortLabel", n.getShortLabel());
            m.put("icon", n.getIcon());
            m.put("viewKey", n.getViewKey());
            m.put("nodeType", n.getNodeType());
            m.put("hidden", n.getHidden());
            m.put("sortOrder", n.getSortOrder());
            m.put("config", n.getConfigJson());
            m.put("configJson", n.getConfigJson());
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

    private void assertPersonalPermission() {
        String uid = CurrentUser.uid();
        if (uid.isBlank() || !guard.canUseLibrary()) {
            throw new BizException(403, "当前账号没有管理个人菜单的权限");
        }
    }

    private void assertSpaceVisibleForMount(Subsystem s, boolean requireActive) {
        String uid = CurrentUser.uidOrNull();
        boolean visible = s != null && uid != null
                && ("PUBLIC".equals(s.getVisibility()) || Objects.equals(s.getUid(), uid));
        if (!visible) throw new BizException(403, "目标空间对你不可见，不能挂载菜单");
        if (requireActive && !"ACTIVE".equals(s.getStatus())) {
            throw new BizException(400, "目标空间未处于启用状态，不能挂载个人菜单");
        }
    }

    /** 写入口校验目标视图可读性并返回规范化 view_key，保证私人视图权限不被菜单 URL 绕过，且能随删视图精确撤下。 */
    private String validateAndCanonicalViewKey(String nodeType, String viewKey, Object configJson) {
        String vk = viewKey != null && !viewKey.isBlank() ? viewKey.trim() : null;
        if ("GROUP".equals(nodeType)) return vk;
        MenuNode probe = new MenuNode();
        probe.setNodeType(nodeType);
        probe.setViewKey(vk);
        probe.setConfigJson(configJson);
        // 用统一优先级解析目标视图 ID（此处只需一次查询，直接按规则查库）
        Long targetId = resolveTargetViewIdStrict(probe);
        if (targetId == null) return vk;
        guard.assertViewReadable(targetId);
        Map<String, Object> v = guard.viewRow(targetId);
        return v.get("view_key") != null ? String.valueOf(v.get("view_key")) : String.valueOf(v.get("id"));
    }

    private Long resolveTargetViewIdStrict(MenuNode n) {
        Map<String, Object> cfg = cfgMap(n.getConfigJson());
        Object urlObj = cfg.get("url");
        String url = urlObj == null ? "" : String.valueOf(urlObj).trim();
        if (!url.isEmpty()) {
            String path = url.split("[?#]", 2)[0];
            java.util.regex.Matcher mt = VIEW_PATH_PATTERN.matcher(path);
            if (!mt.find()) return null; // 非视图路由的自定义功能链接，由目标页面自身权限保护
            String token = mt.group(1);
            if (token.matches("^\\d+$")) return Long.valueOf(token);
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT id FROM studio_view_def WHERE view_key=?", token);
            if (rows.isEmpty()) throw new BizException(400, "挂载目标视图不存在：" + token);
            return ((Number) rows.get(0).get("id")).longValue();
        }
        Object vidObj = cfg.get("viewId");
        if (vidObj != null && !String.valueOf(vidObj).isBlank()) {
            try {
                double d = Double.parseDouble(String.valueOf(vidObj));
                if (d > 0) return (long) d;
            } catch (NumberFormatException ignored) {}
            return null;
        }
        if (n.getViewKey() != null && !n.getViewKey().isBlank()) {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT id FROM studio_view_def WHERE view_key=?", n.getViewKey());
            if (!rows.isEmpty()) return ((Number) rows.get(0).get("id")).longValue();
            if (n.getViewKey().trim().matches("^\\d+$")) {
                Long lid = Long.valueOf(n.getViewKey().trim());
                List<Map<String, Object>> byId = jdbc.queryForList("SELECT id FROM studio_view_def WHERE id=?", lid);
                if (!byId.isEmpty()) return lid;
            }
        }
        return null;
    }

    @Transactional
    public MenuNode saveMenuNode(MenuNode node) {
        if (node.getSubsystemId() == null) throw new BizException("菜单必须指定所属空间");
        Subsystem sub = subMapper.selectById(node.getSubsystemId());
        if (sub == null) throw new BizException(404, "目标空间不存在");

        MenuNode exist = null;
        String scopeType;
        String ownerUid;
        if (node.getId() != null) {
            exist = menuMapper.selectById(node.getId());
            if (exist == null) throw new BizException(404, "菜单不存在");
            if (!Objects.equals(exist.getSubsystemId(), node.getSubsystemId())) {
                throw new BizException(403, "菜单所属空间不可变更，请在目标空间重新挂载");
            }
            scopeType = scopeOf(exist);
            ownerUid = exist.getUid();
            if (node.getScopeType() != null && !node.getScopeType().isBlank()
                    && !scopeType.equalsIgnoreCase(node.getScopeType().trim())) {
                throw new BizException(403, "不允许变更菜单的公共/个人归属类型");
            }
            if (SCOPE_USER.equals(scopeType)) {
                assertPersonalPermission();
                assertSpaceVisibleForMount(sub, false);
                if (!Objects.equals(exist.getUid(), CurrentUser.uid())) {
                    throw new BizException(403, "只能修改本人的个人菜单");
                }
            } else {
                assertSpaceWritable(exist.getSubsystemId());
            }
        } else {
            String reqScope = node.getScopeType() == null || node.getScopeType().isBlank()
                    ? SCOPE_SYSTEM : node.getScopeType().trim().toUpperCase();
            if (!SCOPE_SYSTEM.equals(reqScope) && !SCOPE_USER.equals(reqScope)) {
                throw new BizException(400, "菜单归属层只支持 SYSTEM（公共空间骨架）或 USER（个人菜单）");
            }
            scopeType = reqScope;
            if (SCOPE_USER.equals(scopeType)) {
                assertPersonalPermission();
                assertSpaceVisibleForMount(sub, true);
                ownerUid = CurrentUser.uid();
                if (node.getUid() != null && !node.getUid().isBlank() && !ownerUid.equals(node.getUid())) {
                    throw new BizException(403, "不能代其他用户创建个人菜单");
                }
            } else {
                assertSpaceWritable(node.getSubsystemId());
                ownerUid = null;
            }
        }

        if (node.getTitle() == null || node.getTitle().isBlank()) throw new BizException("菜单标题不能为空");
        String nodeType = node.getNodeType() == null || node.getNodeType().isBlank()
                ? (exist != null ? exist.getNodeType() : "PAGE") : node.getNodeType();
        if (!List.of("PAGE", "GROUP").contains(nodeType)) throw new BizException("菜单类型只支持 PAGE / GROUP");
        Boolean hidden = node.getHidden() != null ? node.getHidden() : (exist != null && Boolean.TRUE.equals(exist.getHidden()));
        String icon = node.getIcon() != null && !node.getIcon().isBlank() ? node.getIcon()
                : (exist != null && exist.getIcon() != null ? exist.getIcon() : "Circle");
        String shortLabel = node.getShortLabel() != null ? node.getShortLabel() : (exist != null ? exist.getShortLabel() : null);
        Object cfgObj = node.getConfigJson() != null ? node.getConfigJson() : (exist != null ? exist.getConfigJson() : null);

        Long parentId = node.getParentId();
        if (parentId != null && Objects.equals(parentId, node.getId())) throw new BizException("父菜单不能是自身");
        MenuNode parent = validateParentBelongsSameSubsystem(parentId, node.getSubsystemId());
        MenuLayerPolicy.validateParentScope(scopeType, ownerUid, parent);
        assertMenuAcyclicAgainstDb(node.getId(), parentId, node.getSubsystemId(), null);

        if ("PAGE".equals(nodeType) && node.getId() != null) {
            Integer childCnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_menu_node WHERE parent_id=?", Integer.class, node.getId());
            if (childCnt != null && childCnt > 0) throw new BizException("该分组下仍有 " + childCnt + " 个子菜单，请先移走子菜单后再改为页面菜单");
        }

        String canonicalVk = validateAndCanonicalViewKey(nodeType, node.getViewKey(), cfgObj);
        String cfgJsonStr = cfgObj == null ? null : (cfgObj instanceof String cs ? cs : toJson(cfgObj));

        // 个人挂载幂等：同一挂载请求号重复提交返回已存在节点，不产生重复菜单
        if (node.getId() == null && SCOPE_USER.equals(scopeType)) {
            Object ridObj = cfgMap(cfgObj).get("mountRequestId");
            String rid = ridObj == null ? "" : String.valueOf(ridObj).trim();
            if (!rid.isEmpty()) {
                List<Long> dup = jdbc.queryForList(
                        "SELECT id FROM studio_menu_node WHERE scope_type='USER' AND uid=? AND subsystem_id=? " +
                                "AND JSON_UNQUOTE(JSON_EXTRACT(config_json, '$.mountRequestId'))=? LIMIT 1",
                        Long.class, ownerUid, node.getSubsystemId(), rid.substring(0, Math.min(64, rid.length())));
                if (!dup.isEmpty()) {
                    node.setId(dup.get(0));
                    return menuMapper.selectById(dup.get(0));
                }
            }
        }

        Integer sortOrder;
        if (SCOPE_USER.equals(scopeType)) {
            if (exist != null) {
                sortOrder = node.getSortOrder() != null ? node.getSortOrder() : exist.getSortOrder();
            } else {
                // 个人层独立顺序：不取公共空间 sort_order 作基准
                Integer max = jdbc.queryForObject(
                        "SELECT MAX(sort_order) FROM studio_menu_node WHERE scope_type='USER' AND uid=? AND subsystem_id=? AND parent_id <=> ?",
                        Integer.class, ownerUid, node.getSubsystemId(), parentId);
                sortOrder = (max == null ? 0 : max) + 10;
            }
        } else {
            if (node.getSortOrder() != null) sortOrder = node.getSortOrder();
            else {
                Integer max = jdbc.queryForObject(
                        "SELECT MAX(sort_order) FROM studio_menu_node WHERE scope_type='SYSTEM' AND subsystem_id=? AND parent_id <=> ?",
                        Integer.class, node.getSubsystemId(), parentId);
                sortOrder = (max == null ? 0 : max) + 10;
            }
        }

        if (node.getId() == null) {
            jdbc.update("INSERT INTO studio_menu_node(subsystem_id, scope_type, uid, parent_id, title, short_label, icon, view_key, node_type, hidden, sort_order, config_json) " +
                            "VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                    node.getSubsystemId(), scopeType, ownerUid, parentId, node.getTitle().trim(), shortLabel, icon, canonicalVk, nodeType, hidden, sortOrder, cfgJsonStr);
            Long newId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            node.setId(newId);
        } else {
            // scope_type、uid、subsystem_id 一律不写更新语句；WHERE 再带 scope 防并发越界
            jdbc.update("UPDATE studio_menu_node SET parent_id=?, title=?, short_label=?, icon=?, view_key=?, node_type=?, hidden=?, sort_order=?, config_json=? " +
                            "WHERE id=? AND scope_type=?",
                    parentId, node.getTitle().trim(), shortLabel, icon, canonicalVk, nodeType, hidden, sortOrder, cfgJsonStr, exist.getId(), scopeType);
        }
        node.setScopeType(scopeType);
        node.setUid(ownerUid);
        node.setParentId(parentId);
        node.setViewKey(canonicalVk);
        node.setSortOrder(sortOrder);
        return menuMapper.selectById(node.getId());
    }

    private MenuNode validateParentBelongsSameSubsystem(Long parentId, Long subsystemId) {
        if (parentId == null) return null;
        MenuNode p = menuMapper.selectById(parentId);
        if (p == null) throw new BizException("父级菜单不存在：" + parentId);
        if (!Objects.equals(p.getSubsystemId(), subsystemId)) throw new BizException("父级菜单必须属于同一空间");
        if (!"GROUP".equals(p.getNodeType())) throw new BizException("视图或页面菜单下不能挂子菜单，请选择「分组」目录作为父级（或挂在空间根级）");
        return p;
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
        Map<Long, Long> ov = overrides != null ? overrides : Map.of();
        if (movingId != null) {
            subMap.put(movingId, subsystemId);
            try {
                MenuTreeOrder.validateMove(movingId, parentId, subMap, parentMap, ov);
            } catch (IllegalArgumentException e) {
                throw new BizException(e.getMessage());
            }
        } else {
            Long cur = parentId;
            Set<Long> seen = new HashSet<>();
            while (cur != null && seen.add(cur)) cur = parentMap.get(cur);
            if (cur != null) throw new BizException("父级菜单链存在循环");
            if (!subMap.containsKey(parentId) || !subMap.get(parentId).equals(subsystemId)) {
                validateParentBelongsSameSubsystem(parentId, subsystemId);
            }
        }
    }

    /** 公共排序接口只改 SYSTEM 公共骨架顺序，不碰任何个人挂载节点。 */
    @Transactional
    public void reorderMenus(Long subsystemId, List<Long> orderedIds) {
        assertSpaceWritable(subsystemId);
        if (orderedIds == null || orderedIds.isEmpty()) return;
        List<Long> ids = orderedIds.stream().distinct().toList();
        for (Long id : ids) {
            Map<String, Object> row = loadMenuScopeRow(id);
            if (row == null || !SCOPE_SYSTEM.equals(String.valueOf(row.get("scope_type")))
                    || !subsystemId.equals(((Number) row.get("subsystem_id")).longValue())) {
                throw new BizException(403, "公共菜单排序只能提交当前空间下的公共菜单节点");
            }
        }
        int ord = 10;
        for (Long mid : ids) {
            jdbc.update("UPDATE studio_menu_node SET sort_order=? WHERE id=? AND subsystem_id=? AND scope_type='SYSTEM'", ord, mid, subsystemId);
            ord += 10;
        }
    }

    /**
     * 拖拽/上下移持久化：USER 个人节点只认本人且只动个人层，SYSTEM 公共节点需空间写权限且只动公共层。
     * 先全量校验再统一写入，任何越权项都整批拒绝，不留半提交。
     */
    @Transactional
    public void moveMenuItems(List<Map<String, Object>> items) {
        if (items == null || items.isEmpty()) return;
        List<MenuNode> all = menuMapper.selectList(null);
        Map<Long, MenuNode> byId = new HashMap<>();
        Map<Long, Long> parentMap = new HashMap<>();
        Map<Long, Long> subMap = new HashMap<>();
        for (MenuNode n : all) {
            byId.put(n.getId(), n);
            parentMap.put(n.getId(), n.getParentId());
            subMap.put(n.getId(), n.getSubsystemId());
        }
        String curUid = CurrentUser.uid();

        Set<Long> seenIds = new HashSet<>();
        for (Map<String, Object> it : items) {
            if (it == null || it.get("id") == null) throw new BizException(400, "移动项缺少菜单 id");
            Long id = Long.valueOf(String.valueOf(it.get("id")));
            if (!seenIds.add(id)) throw new BizException(400, "同一菜单不能在一次移动中重复提交：" + id);
            MenuNode row = byId.get(id);
            if (row == null) throw new BizException(404, "菜单不存在：" + id);
            if (SCOPE_USER.equals(scopeOf(row))) {
                assertPersonalPermission();
                if (!curUid.equals(row.getUid())) throw new BizException(403, "只能移动本人的个人菜单");
            } else {
                assertSpaceWritable(row.getSubsystemId());
            }
        }

        Map<Long, Long> overrides = MenuTreeOrder.mergeOverrides(items);
        for (Map<String, Object> it : items) {
            Long id = Long.valueOf(String.valueOf(it.get("id")));
            MenuNode row = byId.get(id);
            Long pid = overrides.get(id);
            try {
                MenuTreeOrder.validateMove(id, pid, subMap, parentMap, overrides);
            } catch (IllegalArgumentException e) {
                throw new BizException(e.getMessage());
            }
            MenuNode parent = pid == null ? null : byId.get(pid);
            if (pid != null && (parent == null || !"GROUP".equals(parent.getNodeType()))) {
                throw new BizException("视图或页面菜单下不能挂子菜单，只能移到「分组」目录内或同级位置");
            }
            if (SCOPE_USER.equals(scopeOf(row))) {
                MenuLayerPolicy.validateParentScope(SCOPE_USER, curUid, parent);
            } else {
                MenuLayerPolicy.validateParentScope(SCOPE_SYSTEM, null, parent);
            }
        }

        // 先落所有移动项的 parent_id（仍按层加 SQL WHERE 保护），再按目标父级分组重排该层个人/公共顺序
        for (Map<String, Object> it : items) {
            Long id = Long.valueOf(String.valueOf(it.get("id")));
            Long pid = overrides.get(id);
            jdbc.update("UPDATE studio_menu_node SET parent_id=? WHERE id=? AND scope_type=?",
                    pid, id, scopeOf(byId.get(id)));
        }

        // 按 (scopeType, subsystemId, targetParentId) 分组整理顺序，补齐未在 payload 中的同层兄弟保持原有相对位置排后
        record GroupKey(String scope, Long subId, Long pid, String uid) {}
        Map<GroupKey, List<Long>> orderedPayload = new LinkedHashMap<>();
        for (Map<String, Object> it : items) {
            Long id = Long.valueOf(String.valueOf(it.get("id")));
            MenuNode row = byId.get(id);
            Long pid = overrides.get(id);
            GroupKey gk = new GroupKey(scopeOf(row), row.getSubsystemId(), pid, isUserNode(row) ? row.getUid() : null);
            orderedPayload.computeIfAbsent(gk, k -> new ArrayList<>()).add(id);
        }
        for (Map.Entry<GroupKey, List<Long>> e : orderedPayload.entrySet()) {
            GroupKey gk = e.getKey();
            List<Long> idsInOrder = new ArrayList<>(e.getValue());
            // 同组内按提交 sortOrder 排序（无 sortOrder 保持 payload 相对顺序）
            Map<Long, Integer> sortHint = new HashMap<>();
            for (Map<String, Object> it : items) {
                Long id = Long.valueOf(String.valueOf(it.get("id")));
                sortHint.put(id, it.get("sortOrder") != null ? Integer.valueOf(String.valueOf(it.get("sortOrder"))) : 0);
            }
            idsInOrder.sort(Comparator.comparingInt(id -> sortHint.getOrDefault(id, 0)));
            // 追加目标父级下未出现在本批 payload 的现有同层兄弟，防止部分提交覆盖顺序时出现重复序号
            Set<Long> inBatch = new HashSet<>(idsInOrder);
            List<MenuNode> unmentioned = new ArrayList<>();
            for (MenuNode n : all) {
                if (inBatch.contains(n.getId())) continue;
                if (!gk.scope().equals(scopeOf(n)) || !Objects.equals(gk.subId(), n.getSubsystemId())) continue;
                if (SCOPE_USER.equals(gk.scope()) && !Objects.equals(gk.uid(), n.getUid())) continue;
                Long effPid = overrides.containsKey(n.getId()) ? overrides.get(n.getId()) : n.getParentId();
                if (!Objects.equals(effPid, gk.pid())) continue;
                unmentioned.add(n);
            }
            unmentioned.sort(Comparator.comparing((MenuNode n) -> n.getSortOrder() == null ? 0 : n.getSortOrder()).thenComparing(MenuNode::getId));
            for (MenuNode n : unmentioned) idsInOrder.add(n.getId());

            int ord = 10;
            for (Long id : idsInOrder) {
                if (SCOPE_USER.equals(gk.scope())) {
                    jdbc.update("UPDATE studio_menu_node SET sort_order=? WHERE id=? AND scope_type='USER' AND uid=?", ord, id, gk.uid());
                } else {
                    jdbc.update("UPDATE studio_menu_node SET sort_order=? WHERE id=? AND scope_type='SYSTEM'", ord, id);
                }
                ord += 10;
            }
        }
    }

    private Map<String, Object> loadMenuScopeRow(Long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, subsystem_id, scope_type, uid FROM studio_menu_node WHERE id=?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Transactional
    public void deleteMenuNode(Long id) {
        MenuNode target = menuMapper.selectById(id);
        if (target == null) return;
        String curUid = CurrentUser.uid();
        boolean userNode = isUserNode(target);
        if (userNode) {
            assertPersonalPermission();
            if (!curUid.equals(target.getUid())) throw new BizException(403, "只能删除本人的个人菜单");
        } else {
            assertSpaceWritable(target.getSubsystemId());
        }

        List<MenuNode> all = menuMapper.selectList(new LambdaQueryWrapper<MenuNode>().eq(MenuNode::getSubsystemId, target.getSubsystemId()));
        Set<Long> candidateIds = new HashSet<>();
        candidateIds.add(id);
        boolean changed = true;
        while (changed) {
            changed = false;
            for (MenuNode n : all) {
                if (n.getParentId() != null && candidateIds.contains(n.getParentId()) && !candidateIds.contains(n.getId())) {
                    candidateIds.add(n.getId());
                    changed = true;
                }
            }
        }

        List<Long> toDelete = new ArrayList<>();
        List<Long> nonOwnedSurvivors = new ArrayList<>();
        for (MenuNode n : all) {
            if (!candidateIds.contains(n.getId())) continue;
            if (userNode) {
                // 个人分组按契约只含本人个人节点；若发现历史异常跨归属子节点，绝不越权删除，提升到被删节点父级
                if (isUserNode(n) && curUid.equals(n.getUid())) toDelete.add(n.getId());
                else nonOwnedSurvivors.add(n.getId());
            } else {
                // 删除公共分组只清理 SYSTEM 公共节点；异常挂在下面的 USER 个人节点保留并提升，不误伤他人
                if (!isUserNode(n)) toDelete.add(n.getId());
                else nonOwnedSurvivors.add(n.getId());
            }
        }
        if (!nonOwnedSurvivors.isEmpty()) {
            String marks = String.join(",", Collections.nCopies(nonOwnedSurvivors.size(), "?"));
            List<Object> args = new ArrayList<>();
            args.add(null);
            args.addAll(nonOwnedSurvivors);
            jdbc.update("UPDATE studio_menu_node SET parent_id=? WHERE id IN (" + marks + ")", args.toArray());
        }
        for (Long mid : toDelete) {
            if (userNode) jdbc.update("DELETE FROM studio_menu_node WHERE id=? AND scope_type='USER' AND uid=?", mid, curUid);
            else jdbc.update("DELETE FROM studio_menu_node WHERE id=? AND scope_type='SYSTEM'", mid);
        }
    }
}


