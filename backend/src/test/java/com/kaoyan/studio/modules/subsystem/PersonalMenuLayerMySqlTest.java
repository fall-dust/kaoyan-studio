package com.kaoyan.studio.modules.subsystem;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.bank.SubjectDictService;
import com.kaoyan.studio.modules.paper.ViewService;
import com.kaoyan.studio.modules.paper.entity.ViewDef;
import com.kaoyan.studio.modules.subsystem.entity.MenuNode;
import com.kaoyan.studio.modules.subsystem.entity.Subsystem;
import com.kaoyan.studio.modules.undo.UndoService;
import com.kaoyan.studio.security.StudioPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实 MySQL 下的个人菜单层边界回归：隔离、越权零副作用、同层排序隔离、删卷撤回恢复。
 * 运行前确保已备份 studio_menu_node；测试会在 @BeforeEach/@AfterEach 前后核对 SYSTEM 公共骨架逐行未变。
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "KAOYAN_RUN_DB_TESTS", matches = "true")
class PersonalMenuLayerMySqlTest {

    private static final String U1 = "u_mxzx3q0dxs";       // 真实普通账号 user1（LEARNER）
    private static final String U2 = "t_menu_layer_u2";    // 测试第二普通账号
    private static final String ADMIN = "t_menu_layer_admin"; // 测试管理员账号（不依赖预设空间的历史 uid 归属）

    @Autowired SubsystemService subsystemService;
    @Autowired SubjectDictService subjectDictService;
    @Autowired ViewService viewService;
    @Autowired UndoService undoService;
    @Autowired JdbcTemplate jdbc;

    private Long spaceId;
    private Long sharedGroupId;
    private List<Map<String, Object>> systemRowsBefore;
    private final List<String> batchCodes = new ArrayList<>();

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        spaceId = jdbc.queryForObject("SELECT id FROM studio_subsystem WHERE code='408' AND status='ACTIVE' LIMIT 1", Long.class);
        assertNotNull(spaceId, "需要存在预设 408 空间");
        List<Long> groups = jdbc.queryForList("SELECT id FROM studio_menu_node WHERE subsystem_id=? AND node_type='GROUP' AND parent_id IS NULL AND scope_type='SYSTEM' ORDER BY sort_order LIMIT 1", Long.class, spaceId);
        sharedGroupId = groups.isEmpty() ? null : groups.get(0);
        systemRowsBefore = systemRows();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        jdbc.update("DELETE FROM studio_menu_node WHERE scope_type='USER' AND (uid IN (?, ?) OR title LIKE '菜单边界测试%')", U1, U2);
        jdbc.update("DELETE FROM studio_menu_node WHERE title LIKE '菜单边界测试%'");
        jdbc.update("DELETE FROM studio_view_def WHERE name LIKE '菜单边界测试%' AND uid IN (?, ?)", U1, U2);
        jdbc.update("DELETE FROM studio_subsystem WHERE name LIKE '菜单边界测试空间%'");
        jdbc.update("DELETE FROM studio_user_subject WHERE name LIKE '菜单边界测试科目%'");
        jdbc.update("DELETE FROM studio_user_subject WHERE uid IN (?, ?)", U2, ADMIN);
        for (String bc : batchCodes) {
            jdbc.update("DELETE FROM studio_undo_batch WHERE batch_code=?", bc);
        }
        assertEquals(systemRowsBefore, systemRows(), "任何测试结束后预设空间的 SYSTEM 公共菜单必须逐行零变化");
    }

    private List<Map<String, Object>> systemRows() {
        return jdbc.queryForList("SELECT id, subsystem_id, parent_id, title, short_label, icon, view_key, node_type, hidden, sort_order, CAST(config_json AS CHAR) AS cfg " +
                "FROM studio_menu_node WHERE scope_type='SYSTEM' ORDER BY id");
    }

    private void asUser(String uid, String... extraAuths) {
        List<String> auths = new ArrayList<>(List.of("library:own", "content:read", "study:self"));
        auths.addAll(List.of(extraAuths));
        StudioPrincipal principal = new StudioPrincipal(uid, "t_" + uid, "测试账号", "", true, auths);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }

    private void asAdmin() {
        // 预设公共空间的 uid 本来就为 NULL（公共空间不属于任何个人），管理员身份用独立测试账号表达
        asUser(ADMIN, "system:admin");
    }

    private MenuNode personalMenu(String title, Long subId, Long parentId, String viewKey, Object cfg) {
        MenuNode m = new MenuNode();
        m.setTitle(title);
        m.setSubsystemId(subId);
        m.setScopeType("USER");
        m.setParentId(parentId);
        m.setViewKey(viewKey);
        m.setNodeType(viewKey != null || cfg != null ? "PAGE" : "GROUP");
        m.setConfigJson(cfg);
        m.setHidden(false);
        return m;
    }

    private ViewDef newPrivateView(String suffix, String ownerUid) {
        ViewDef v = new ViewDef();
        v.setName("菜单边界测试卷" + suffix);
        v.setSubsystemId(spaceId);
        v.setConfigJson(Map.of("purpose", "fixed"));
        ViewDef saved;
        asUser(ownerUid);
        saved = viewService.saveView(v);
        assertEquals("USER", saved.getScopeType());
        assertEquals(ownerUid, saved.getUid());
        return saved;
    }

    private static void collectIds(List<Map<String, Object>> nodes, Set<Long> out) {
        for (Map<String, Object> n : nodes) {
            out.add(((Number) n.get("id")).longValue());
            Object ch = n.get("children");
            if (ch instanceof List<?> l) {
                List<Map<String, Object>> sub = new ArrayList<>();
                for (Object o : l) if (o instanceof Map<?, ?> m) {
                    Map<String, Object> cast = new LinkedHashMap<>();
                    for (var e : m.entrySet()) cast.put(String.valueOf(e.getKey()), e.getValue());
                    sub.add(cast);
                }
                collectIds(sub, out);
            }
        }
    }

    private boolean treeContains(long menuId, String forUid) {
        if (forUid != null) asUser(forUid);
        Set<Long> ids = new HashSet<>();
        collectIds(subsystemService.menuTree(spaceId, false), ids);
        return ids.contains(menuId);
    }

    @Test
    void mountInPresetSpaceIsIsolatedPerUserAndIdempotent() {
        ViewDef view = newPrivateView("隔离A", U1);
        asUser(U1);
        String rid = UUID.randomUUID().toString();
        MenuNode saved = subsystemService.saveMenuNode(personalMenu(
                "菜单边界测试挂载A", spaceId, null, null,
                Map.of("viewId", view.getId(), "mountRequestId", rid)));

        assertNotNull(saved.getId());
        assertEquals("USER", saved.getScopeType());
        assertEquals(U1, saved.getUid());
        assertNull(saved.getParentId());
        assertEquals(view.getViewKey(), saved.getViewKey(), "仅传 cfg.viewId 时也要规范化 view_key 供删视图清理与过滤使用");
        assertNotNull(saved.getSortOrder());
        assertEquals(10, saved.getSortOrder(), "个人层从独立序号起步，不取公共 sort_order 基准");

        // 同一 mountRequestId 超时重试不重复插入
        MenuNode retry = subsystemService.saveMenuNode(personalMenu(
                "菜单边界测试挂载A-重试", spaceId, null, null,
                Map.of("viewId", view.getId(), "mountRequestId", rid)));
        assertEquals(saved.getId(), retry.getId());

        // 本人可见；另一个普通用户与管理员（非本人）都不在其菜单树、扁平列表与 AI 菜单清单中看到
        assertTrue(treeContains(saved.getId(), null));
        Set<Long> u2Tree = new HashSet<>();
        asUser(U2);
        collectIds(subsystemService.menuTree(spaceId, false), u2Tree);
        assertFalse(u2Tree.contains(saved.getId()));
        assertTrue(subsystemService.menuMapperList(null).stream().noneMatch(n -> n.getId().equals(saved.getId())));
        assertTrue(subsystemService.listCurrentUserVisibleMenus().stream().noneMatch(n -> n.getId().equals(saved.getId())));

        asAdmin();
        Set<Long> adminTree = new HashSet<>();
        collectIds(subsystemService.menuTree(spaceId, false), adminTree);
        assertFalse(adminTree.contains(saved.getId()), "管理员公共管理视角也不混入个人挂载入口");

        // 菜单跳转解析：本人点击可解析到本人私有视图（canView），他人直接请求私有视图 ID 被拒（验证目标视图访问权未放大）
        asUser(U2);
        BizException forbidden = assertThrows(BizException.class, () -> viewService.getByIdOrKey(view.getId(), null));
        assertEquals(403, forbidden.getCode());

        // 视图列表的挂载摘要只统计调用方可见菜单，不泄露他人个人菜单标题
        asUser(U2);
        List<Map<String, Object>> u2Views = viewService.listViewsRich(null);
        assertTrue(u2Views.isEmpty());
        asUser(U1);
        List<Map<String, Object>> u1Views = viewService.listViewsRich(null);
        assertTrue(u1Views.stream().anyMatch(v -> String.valueOf(v.getOrDefault("menuSummary", "")).contains("菜单边界测试挂载A")));
    }

    @Test
    void adminGovernanceListExcludesOtherUsersPrivateSpaces() {
        // 普通用户 user1 自建私人空间
        asUser(U1);
        Subsystem body = new Subsystem();
        body.setName("菜单边界测试空间U1私人");
        body.setVisibility("PRIVATE");
        Subsystem u1Space = subsystemService.createSpace(body);
        assertNotNull(u1Space.getId());
        assertEquals("PRIVATE", u1Space.getVisibility());
        assertEquals(U1, u1Space.getUid());

        // 管理员（408 空间所有者）只应看到公共空间 + 自己的私人空间，不能混入 user1 的私人空间
        asAdmin();
        List<Subsystem> adminList = subsystemService.listAllAdmin();
        assertTrue(adminList.stream().anyMatch(x -> "PUBLIC".equals(x.getVisibility())), "治理列表仍应包含公共空间");
        assertTrue(adminList.stream().noneMatch(x -> u1Space.getId().equals(x.getId())), "系统治理列表不应混入他人私人空间");
        assertFalse(subsystemService.canWriteSpace(u1Space.getId()), "管理员不能写他人私人空间");
        assertEquals(403, assertThrows(BizException.class, () -> subsystemService.deleteSpace(u1Space.getId())).getCode());
        assertEquals(403, assertThrows(BizException.class, () -> subsystemService.setSpaceHidden(u1Space.getId(), true)).getCode());
        // 管理员读菜单同样不能看到他人私人空间的菜单
        assertTrue(subsystemService.menuTree(u1Space.getId(), false).isEmpty());
        assertTrue(subsystemService.menuMapperList(null).stream().noneMatch(n -> u1Space.getId().equals(n.getSubsystemId())));

        // 管理员自建私人空间仍应出现在治理列表并可管理
        Subsystem ownBody = new Subsystem();
        ownBody.setName("菜单边界测试空间管理员私人");
        ownBody.setVisibility("PRIVATE");
        Subsystem ownSpace = subsystemService.createSpace(ownBody);
        assertTrue(subsystemService.listAllAdmin().stream().anyMatch(x -> ownSpace.getId().equals(x.getId())));
        assertTrue(subsystemService.canWriteSpace(ownSpace.getId()));
    }

    @Test
    void privilegeEscalationAndCrossOwnerOperationsRejectedWithZeroSideEffects() {
        ViewDef v1 = newPrivateView("权限A", U1);
        ViewDef v2 = newPrivateView("权限B", U2);

        // 1) 普通用户在公共 408 创建 SYSTEM 骨架拒绝
        MenuNode systemAttempt = new MenuNode();
        systemAttempt.setSubsystemId(spaceId);
        systemAttempt.setScopeType("SYSTEM");
        systemAttempt.setTitle("菜单边界测试公共越权");
        systemAttempt.setNodeType("GROUP");
        asUser(U1);
        assertEquals(403, assertThrows(BizException.class, () -> subsystemService.saveMenuNode(systemAttempt)).getCode());

        // 2) 代他人创建 USER 节点 / 篡改既有 USER 归属拒绝
        MenuNode forgedUid = personalMenu("菜单边界测试伪造uid", spaceId, null, null, null);
        forgedUid.setUid(U2);
        assertEquals(403, assertThrows(BizException.class, () -> subsystemService.saveMenuNode(forgedUid)).getCode());

        // 3) 通过菜单挂载或 URL 间接引用他人私有研习卷拒绝
        MenuNode mountOtherUrl = personalMenu("菜单边界测试挂他人卷", spaceId, null, null, Map.of("url", "/view/" + v2.getId()));
        assertEquals(403, assertThrows(BizException.class, () -> subsystemService.saveMenuNode(mountOtherUrl)).getCode());

        // 4) 个人菜单挂进公共分组或他人个人分组拒绝
        if (sharedGroupId != null) {
            MenuNode inShared = personalMenu("菜单边界测试入公共组", spaceId, sharedGroupId, v1.getViewKey(), Map.of("viewId", v1.getId()));
            assertEquals(403, assertThrows(BizException.class, () -> subsystemService.saveMenuNode(inShared)).getCode());
        }

        // 5) 本人个人分组与菜单，他人不能改、删、移动；混合批次含越权项整批拒绝且零落库
        MenuNode group = subsystemService.saveMenuNode(personalMenu("菜单边界测试个人组A", spaceId, null, null, null));
        assertEquals(U1, group.getUid());
        MenuNode child = subsystemService.saveMenuNode(personalMenu("菜单边界测试组内页", spaceId, group.getId(), v1.getViewKey(), Map.of("viewId", v1.getId())));

        asUser(U2);
        MenuNode renameOther = personalMenu("被篡改标题", spaceId, group.getId(), child.getViewKey(), child.getConfigJson());
        renameOther.setId(child.getId());
        assertEquals(403, assertThrows(BizException.class, () -> subsystemService.saveMenuNode(renameOther)).getCode());
        assertEquals(403, assertThrows(BizException.class, () -> subsystemService.deleteMenuNode(group.getId())).getCode());

        MenuNode u2Own = subsystemService.saveMenuNode(personalMenu("菜单边界测试U2项", spaceId, null, null, null));
        MenuNode u1OwnGroup = group;
        assertEquals(403, assertThrows(BizException.class, () -> subsystemService.moveMenuItems(List.of(
                Map.of("id", u2Own.getId(), "parentId", u1OwnGroup.getId(), "sortOrder", 10),
                mapOf("id", child.getId(), "parentId", null, "sortOrder", 10)
        ))).getCode());

        // 确认 A 的子节点 parent_id 未因混合批次前半段合法而变化
        Long parentAfter = jdbc.queryForObject("SELECT parent_id FROM studio_menu_node WHERE id=?", Long.class, child.getId());
        assertEquals(group.getId(), parentAfter);

        // 6) 普通用户不能调公共排序接口
        Long someSystemId = jdbc.queryForObject("SELECT id FROM studio_menu_node WHERE subsystem_id=? AND scope_type='SYSTEM' ORDER BY sort_order LIMIT 1", Long.class, spaceId);
        assertEquals(403, assertThrows(BizException.class, () -> subsystemService.reorderMenus(spaceId, List.of(someSystemId))).getCode());

        // 7) 管理员普通菜单保存也不能把公共骨架或他人个人项串层；公共排序接口拒绝混入 USER 节点
        asAdmin();
        assertEquals(403, assertThrows(BizException.class, () -> subsystemService.reorderMenus(spaceId, List.of(group.getId()))).getCode());
    }

    @Test
    void personalSortingAndMovingOnlyTouchPersonalLayer() {
        asUser(U1);
        MenuNode m1 = subsystemService.saveMenuNode(personalMenu("菜单边界测试排1", spaceId, null, null, null));
        MenuNode m2 = subsystemService.saveMenuNode(personalMenu("菜单边界测试排2", spaceId, null, null, null));
        assertEquals(10, m1.getSortOrder());
        assertEquals(20, m2.getSortOrder());

        subsystemService.moveMenuItems(Arrays.asList(
                mapOf("id", m2.getId(), "parentId", null, "sortOrder", 10),
                mapOf("id", m1.getId(), "parentId", null, "sortOrder", 20)
        ));
        assertEquals(10, jdbc.queryForObject("SELECT sort_order FROM studio_menu_node WHERE id=?", Integer.class, m2.getId()));
        assertEquals(20, jdbc.queryForObject("SELECT sort_order FROM studio_menu_node WHERE id=?", Integer.class, m1.getId()));

        // 扁平查询结果中所有 SYSTEM 节点排在 USER 节点之前，个人根级顺序为 m2, m1
        List<MenuNode> visible = subsystemService.menuMapperList(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<MenuNode>().eq(MenuNode::getSubsystemId, spaceId));
        boolean seenUser = false;
        List<Long> personalRootOrder = new ArrayList<>();
        for (MenuNode n : visible) {
            if ("USER".equals(n.getScopeType())) {
                seenUser = true;
                if (n.getParentId() == null && (n.getId().equals(m1.getId()) || n.getId().equals(m2.getId()))) personalRootOrder.add(n.getId());
            } else {
                assertFalse(seenUser, "USER 个人节点之后不应再出现 SYSTEM 公共节点");
            }
        }
        assertEquals(List.of(m2.getId(), m1.getId()), personalRootOrder);

        // 个人菜单也不能靠 moveMenuItems 移入公共分组
        if (sharedGroupId != null) {
            assertEquals(403, assertThrows(BizException.class, () -> subsystemService.moveMenuItems(List.of(
                    mapOf("id", m1.getId(), "parentId", sharedGroupId, "sortOrder", 10)
            ))).getCode());
        }

        // 删除个人分组只清理本人个人子树，不触碰其他个人菜单或公共菜单
        MenuNode grp = subsystemService.saveMenuNode(personalMenu("菜单边界测试待删个人组", spaceId, null, null, null));
        ViewDef sortView = newPrivateView("排序用卷", U1);
        asUser(U1);
        MenuNode inGrp = subsystemService.saveMenuNode(personalMenu("菜单边界测试组内子项", spaceId, grp.getId(), sortView.getViewKey(), Map.of("viewId", sortView.getId())));
        subsystemService.deleteMenuNode(grp.getId());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM studio_menu_node WHERE id IN (?, ?)", Integer.class, grp.getId(), inGrp.getId()).intValue());
        assertNotNull(jdbc.queryForObject("SELECT id FROM studio_menu_node WHERE id=?", Long.class, m1.getId()));
    }

    @Test
    void deletePrivateViewRemovesPersonalMountsAndUndoRestoresScopeAndUid() {
        ViewDef view = newPrivateView("撤回A", U1);
        asUser(U1);
        MenuNode grp = subsystemService.saveMenuNode(personalMenu("菜单边界测试撤回个人组", spaceId, null, null, null));
        MenuNode rootMount = subsystemService.saveMenuNode(personalMenu("菜单边界测试撤回根入口", spaceId, null, null, Map.of("url", "/view/" + view.getId())));
        MenuNode grpMount = subsystemService.saveMenuNode(personalMenu("菜单边界测试撤回组内入口", spaceId, grp.getId(), view.getViewKey(), Map.of("viewId", view.getId())));

        Map<String, Object> preview = undoService.preview("VIEW_DELETE", Map.of("ids", List.of(view.getId())));
        String bc = String.valueOf(preview.get("batchCode"));
        batchCodes.add(bc);
        undoService.execute(bc);

        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM studio_view_def WHERE id=?", Integer.class, view.getId()).intValue());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM studio_menu_node WHERE id IN (?, ?)", Integer.class, rootMount.getId(), grpMount.getId()).intValue());
        assertNotNull(jdbc.queryForObject("SELECT id FROM studio_menu_node WHERE id=?", Long.class, grp.getId()));

        undoService.undo(bc);
        assertEquals(U1, jdbc.queryForObject("SELECT uid FROM studio_view_def WHERE id=?", String.class, view.getId()));
        Map<String, Object> r1 = jdbc.queryForMap("SELECT scope_type, uid, parent_id, subsystem_id FROM studio_menu_node WHERE id=?", rootMount.getId());
        assertEquals("USER", r1.get("scope_type"));
        assertEquals(U1, r1.get("uid"));
        assertEquals(spaceId, ((Number) r1.get("subsystem_id")).longValue());
        Map<String, Object> r2 = jdbc.queryForMap("SELECT scope_type, uid, parent_id FROM studio_menu_node WHERE id=?", grpMount.getId());
        assertEquals("USER", r2.get("scope_type"));
        assertEquals(U1, r2.get("uid"));
        assertEquals(grp.getId(), ((Number) r2.get("parent_id")).longValue());

        assertTrue(treeContains(rootMount.getId(), null));
    }

    @Test
    void spaceNameUniquenessIsScopedToVisibleNamespace() {
        // 管理员建公共空间
        asAdmin();
        Subsystem pub = new Subsystem();
        pub.setName("菜单边界测试空间公共A");
        pub.setVisibility("PUBLIC");
        Subsystem pubSaved = subsystemService.createSpace(pub);
        assertNotNull(pubSaved.getId());
        assertEquals("PUBLIC", pubSaved.getVisibility());

        // 普通用户不能建与公共空间同名的私人空间
        asUser(U1);
        Subsystem dupPub = new Subsystem();
        dupPub.setName("菜单边界测试空间公共A");
        dupPub.setVisibility("PRIVATE");
        assertEquals(409, assertThrows(BizException.class, () -> subsystemService.createSpace(dupPub)).getCode());

        // 本人不能建第二个同名私人空间
        Subsystem privB = new Subsystem();
        privB.setName("菜单边界测试空间私人B");
        privB.setVisibility("PRIVATE");
        Subsystem savedB = subsystemService.createSpace(privB);
        assertNotNull(savedB.getId());
        Subsystem dupB = new Subsystem();
        dupB.setName("菜单边界测试空间私人B");
        dupB.setVisibility("PRIVATE");
        assertEquals(409, assertThrows(BizException.class, () -> subsystemService.createSpace(dupB)).getCode());

        // 改名为已有空间名称同样拒绝，且零副作用
        Subsystem renameBody = new Subsystem();
        renameBody.setName("菜单边界测试空间公共A");
        assertEquals(409, assertThrows(BizException.class, () -> subsystemService.updateSpace(savedB.getId(), renameBody)).getCode());
        assertEquals("菜单边界测试空间私人B", jdbc.queryForObject("SELECT name FROM studio_subsystem WHERE id=?", String.class, savedB.getId()));

        // 不同用户的私人空间允许同名
        asUser(U2);
        Subsystem otherUserSameName = new Subsystem();
        otherUserSameName.setName("菜单边界测试空间私人B");
        otherUserSameName.setVisibility("PRIVATE");
        Subsystem savedOther = subsystemService.createSpace(otherUserSameName);
        assertEquals(U2, savedOther.getUid());

        // 公共空间名称全局唯一：管理员也不能建与别人私人空间同名的公共空间
        asAdmin();
        Subsystem pubDupOtherPrivate = new Subsystem();
        pubDupOtherPrivate.setName("菜单边界测试空间私人B");
        pubDupOtherPrivate.setVisibility("PUBLIC");
        assertEquals(409, assertThrows(BizException.class, () -> subsystemService.createSpace(pubDupOtherPrivate)).getCode());
    }

    @Test
    void publicSpaceBoundSubjectBlocksDeletionEvenWithLegacyCreatorUid() {
        asAdmin();
        String adminUid = ADMIN;
        String code = "s_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String pubName = "菜单边界测试空间公共引用";
        String privName = "菜单边界测试空间我的引用";
        jdbc.update("INSERT INTO studio_subsystem(code,name,icon,visibility,uid,status,sort_order,settings_json,deletable) VALUES(?,?,?,?,?,?,?,?,?)",
                "sp_t_" + code.substring(2, 8), pubName, "Folder", "PUBLIC", adminUid, "ACTIVE", 999, "{\"env\":{\"scope\":\"" + code + "\"}}", 1);
        jdbc.update("INSERT INTO studio_user_subject(uid,code,name,tag_type,sort_order) VALUES(?,?,?,?,?)",
                adminUid, code, "菜单边界测试科目公共引用", "info", 999);
        try {
            // 公共空间绑定科目：用户不得自行删除（需管理员把空间改为私有后释放）
            Map<String, Object> row = subjectDictService.manageList().stream()
                    .filter(x -> code.equals(String.valueOf(x.get("code")))).findFirst().orElseThrow();
            assertEquals(Boolean.FALSE, row.get("canDelete"), "公共空间绑定的科目应阻断用户删除");
            assertEquals(Boolean.TRUE, row.get("boundByPublicSpace"));
            assertTrue(((List<?>) row.get("publicSpaceRefs")).contains(pubName));
            assertEquals(0, ((Number) row.get("mySpaceCount")).intValue(), "公共空间不计入本人私有空间引用");
            assertTrue(String.valueOf(row.get("deleteBlockReasons")).contains(pubName));

            // 本人私有空间引用另行阻断
            jdbc.update("INSERT INTO studio_subsystem(code,name,icon,visibility,uid,status,sort_order,settings_json,deletable) VALUES(?,?,?,?,?,?,?,?,?)",
                    "sp_p_" + code.substring(2, 8), privName, "Folder", "PRIVATE", adminUid, "ACTIVE", 1000, "{\"env\":{\"scope\":\"" + code + "\"}}", 1);
            Map<String, Object> row2 = subjectDictService.manageList().stream()
                    .filter(x -> code.equals(String.valueOf(x.get("code")))).findFirst().orElseThrow();
            assertEquals(Boolean.FALSE, row2.get("canDelete"));
            assertEquals(1, ((Number) row2.get("mySpaceCount")).intValue());
            assertTrue(String.valueOf(row2.get("deleteBlockReasons")).contains(privName));

            // 公共空间改为私有后不再阻断（私有空间不属于当前用户，故不构成个人引用）
            jdbc.update("UPDATE studio_subsystem SET visibility='PRIVATE', uid='someone_else' WHERE code=?", "sp_t_" + code.substring(2, 8));
            jdbc.update("DELETE FROM studio_subsystem WHERE code=?", "sp_p_" + code.substring(2, 8));
            Map<String, Object> row3 = subjectDictService.manageList().stream()
                    .filter(x -> code.equals(String.valueOf(x.get("code")))).findFirst().orElseThrow();
            assertEquals(Boolean.TRUE, row3.get("canDelete"), "公共空间改为私有后，科目应恢复可删除");
        } finally {
            jdbc.update("DELETE FROM studio_subsystem WHERE code IN (?, ?)", "sp_t_" + code.substring(2, 8), "sp_p_" + code.substring(2, 8));
        }
    }

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }
}

