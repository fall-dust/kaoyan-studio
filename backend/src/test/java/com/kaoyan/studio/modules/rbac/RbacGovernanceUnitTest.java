package com.kaoyan.studio.modules.rbac;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.bank.BankService;
import com.kaoyan.studio.modules.bank.SubjectDictService;
import com.kaoyan.studio.modules.rbac.entity.SysRole;
import com.kaoyan.studio.modules.rbac.entity.SysUser;
import com.kaoyan.studio.modules.rbac.mapper.SysPermissionMapper;
import com.kaoyan.studio.modules.rbac.mapper.SysRoleMapper;
import com.kaoyan.studio.modules.rbac.mapper.SysUserMapper;
import com.kaoyan.studio.security.SessionTracker;
import com.kaoyan.studio.security.StudioPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RbacGovernanceUnitTest {
    private SysUserMapper userMapper;
    private SysRoleMapper roleMapper;
    private SysPermissionMapper permMapper;
    private RbacService service;
    private final PasswordEncoder encoder = new BCryptPasswordEncoder();

    @BeforeEach
    void setUp() {
        userMapper = mock(SysUserMapper.class);
        roleMapper = mock(SysRoleMapper.class);
        permMapper = mock(SysPermissionMapper.class);
        service = spy(new RbacService(userMapper, roleMapper, permMapper, encoder,
                mock(SessionRegistry.class), mock(SessionTracker.class),
                mock(BankService.class), mock(SubjectDictService.class)));
        doNothing().when(service).kickUser(anyString());
        lenient().when(roleMapper.findRoleCodesByUserId(anyString())).thenReturn(List.of("LEARNER"));
        lenient().when(permMapper.findPermCodesByRoleId(anyLong())).thenReturn(List.of());
        lenient().when(roleMapper.selectCount(any())).thenReturn(0L);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private void callAs(String uid, String username, String... auths) {
        List<SimpleGrantedAuthority> ga = new ArrayList<>();
        for (String a : auths) ga.add(new SimpleGrantedAuthority(a));
        StudioPrincipal p = new StudioPrincipal(uid, username, username, "", true, List.of(auths));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(p, null, ga));
    }

    private SysUser user(String id, String username, String status) {
        SysUser u = new SysUser();
        u.setId(id);
        u.setUsername(username);
        u.setDisplayName(username);
        u.setStatus(status);
        u.setPasswordHash(encoder.encode("OldPass123"));
        u.setFailedCount(0);
        return u;
    }

    private SysRole role(long id, String code, boolean builtin) {
        SysRole r = new SysRole();
        r.setId(id);
        r.setCode(code);
        r.setName(code);
        r.setBuiltin(builtin);
        return r;
    }

    @Test
    void userManageOnlyCannotBindOrUnbindRolesViaUpdateUser() {
        callAs("admin1", "admin1", "user:manage");
        when(userMapper.selectById("u2")).thenReturn(user("u2", "learner2", "ACTIVE"));
        when(roleMapper.findRoleIdsByUserId("u2")).thenReturn(List.of(3L));
        Map<String, Object> body = new HashMap<>();
        body.put("displayName", "新昵称");
        body.put("roleIds", List.of(3L, 2L));
        assertThrows(BizException.class, () -> service.updateUser("u2", body));
        verify(roleMapper, never()).clearUserRoles(anyString());
    }

    @Test
    void ownerRoleMembershipCannotBeGrantedOrRemovedThroughApi() {
        callAs("super1", "super1", "system:admin");
        SysRole owner = role(1L, "OWNER", true);
        when(roleMapper.selectById(1L)).thenReturn(owner);

        // 非 OWNER 用户被绑定 OWNER 角色
        when(userMapper.selectById("u2")).thenReturn(user("u2", "learner2", "ACTIVE"));
        when(roleMapper.findRoleIdsByUserId("u2")).thenReturn(List.of(3L));
        assertThrows(BizException.class, () -> service.updateUser("u2", Map.of("roleIds", List.of(3L, 1L))));

        // 已有 OWNER 角色的账号被解绑 OWNER
        when(userMapper.selectById("o2")).thenReturn(user("o2", "secondowner", "ACTIVE"));
        when(roleMapper.findRoleIdsByUserId("o2")).thenReturn(List.of(1L));
        assertThrows(BizException.class, () -> service.updateUser("o2", Map.of("roleIds", List.of(3L))));
        verify(roleMapper, never()).clearUserRoles(anyString());
    }

    @Test
    void ownerAccountsProtectedFromAdminResetDisable() {
        callAs("super1", "super1", "system:admin");
        SysUser ownerUser = user("o1", "owner", "ACTIVE");
        when(userMapper.selectById("o1")).thenReturn(ownerUser);
        when(roleMapper.findRoleCodesByUserId("o1")).thenReturn(List.of("OWNER"));
        when(roleMapper.findRoleIdsByUserId("o1")).thenReturn(List.of(1L));

        assertThrows(BizException.class,
                () -> service.updateUser("o1", Map.of("status", "DISABLED")));
        assertThrows(BizException.class,
                () -> service.resetPassword("o1", "NewPass1234"));
        verify(userMapper, never()).updateById(any(SysUser.class));
    }

    @Test
    void ownerRoleMatrixCannotBeEditedAndRoleCodeImmutable() {
        callAs("super1", "super1", "system:admin");
        SysRole owner = role(1L, "OWNER", true);
        SysRole admin = role(2L, "ADMIN", true);
        when(roleMapper.selectById(1L)).thenReturn(owner);
        when(roleMapper.selectById(2L)).thenReturn(admin);
        when(permMapper.selectList(any())).thenReturn(List.of());

        assertThrows(BizException.class,
                () -> service.saveRole(1L, Map.of("permissionCodes", List.of("ai:use"))));
        assertThrows(BizException.class,
                () -> service.saveRole(2L, Map.of("code", "SUPERADMIN", "name", "改名")));

        verify(roleMapper, never()).updateById(any(SysRole.class));
    }

    @Test
    void nonSuperAdminCannotTouchSuperOnlyPermissionsOrPrivilegedRoles() {
        callAs("rm1", "roleadmin", "role:manage");
        SysRole custom = role(10L, "REVIEWER", false);
        when(roleMapper.selectById(10L)).thenReturn(custom);

        assertThrows(BizException.class,
                () -> service.saveRole(10L, Map.of("permissionCodes", List.of("user:manage"))));
        assertThrows(BizException.class,
                () -> service.saveRole(10L, Map.of("permissionCodes", List.of("system:admin"))));

        when(permMapper.findPermCodesByRoleId(10L)).thenReturn(List.of("role:manage"));
        assertThrows(BizException.class,
                () -> service.saveRole(10L, Map.of("name", "审核员", "permissionCodes", List.of("role:manage"))));
        verify(roleMapper, never()).updateById(any(SysRole.class));
        verify(permMapper, never()).clearRolePerms(anyLong());
    }

    @Test
    void saveRoleValidatesPermissionCodesAndCannotForgeBuiltin() {
        callAs("super1", "super1", "system:admin");
        assertThrows(BizException.class, () -> service.saveRole(null,
                Map.of("code", "CUSTOM1", "name", "自定义", "permissionCodes", List.of("bogus:perm"))));

        SysRole created = role(99L, "REVIEWER", false);
        doAnswer(inv -> {
            SysRole arg = inv.getArgument(0);
            arg.setId(99L);
            return 1;
        }).when(roleMapper).insert(any(SysRole.class));

        service.saveRole(null, Map.of("code", "reviewer", "name", "审核员", "builtin", true,
                "permissionCodes", List.of("audit:read", "audit:read")));
        ArgumentCaptor<SysRole> cap = ArgumentCaptor.forClass(SysRole.class);
        verify(roleMapper).insert(cap.capture());
        assertFalse(Boolean.TRUE.equals(cap.getValue().getBuiltin()), "接口新建角色不得伪造成内置角色");
        assertEquals("REVIEWER", cap.getValue().getCode(), "角色编码统一大写规范化");
        verify(permMapper, times(1)).addRolePerm(eq(99L), eq("audit:read"));
    }

    @Test
    void duplicateRoleCodeRejectedBeforeInsert() {
        callAs("super1", "super1", "system:admin");
        when(roleMapper.selectCount(any())).thenReturn(1L);
        assertThrows(BizException.class, () -> service.saveRole(null,
                Map.of("code", "ADMIN", "name", "重复编码", "permissionCodes", List.of())));
        verify(roleMapper, never()).insert(any(SysRole.class));
    }

    @Test
    void createAndResetPasswordEnforceUnifiedPasswordPolicy() {
        callAs("super1", "super1", "user:manage", "system:admin");
        Map<String, Object> createBody = new HashMap<>();
        createBody.put("username", "newuser1");
        createBody.put("password", "123456");
        assertThrows(BizException.class, () -> service.createUser(createBody));
        verify(userMapper, never()).insert(any(SysUser.class));

        when(userMapper.selectById("u2")).thenReturn(user("u2", "learner2", "ACTIVE"));
        assertThrows(BizException.class, () -> service.resetPassword("u2", "abcdefgh"));
        assertThrows(BizException.class, () -> service.resetPassword("u2", "short1"));
        verify(userMapper, never()).updateById(any(SysUser.class));
    }

    @Test
    void resetPasswordBlankGeneratesStrongTemporaryPasswordAndMarksMustChange() {
        callAs("super1", "super1", "user:manage", "system:admin");
        SysUser target = user("u2", "learner2", "ACTIVE");
        when(userMapper.selectById("u2")).thenReturn(target);

        String beforeHash = target.getPasswordHash();
        service.resetPassword("u2", "");
        ArgumentCaptor<SysUser> cap = ArgumentCaptor.forClass(SysUser.class);
        verify(userMapper).updateById(cap.capture());
        SysUser saved = cap.getValue();
        assertEquals(Boolean.TRUE, saved.getMustChange());
        assertEquals("ACTIVE", saved.getStatus(), "重置密码不应改变账号启停状态");
        assertNotEquals(beforeHash, saved.getPasswordHash());
        assertFalse(encoder.matches("123456", saved.getPasswordHash()));
        assertFalse(encoder.matches("OldPass123", saved.getPasswordHash()));
    }

    @Test
    void unlockClearsLockWithoutReactivatingDisabledAccount() {
        callAs("super1", "super1", "user:manage", "system:admin");
        SysUser u = user("u2", "learner2", "DISABLED");
        u.setFailedCount(6);
        u.setLockedUntil(LocalDateTime.now().plusMinutes(10));
        when(userMapper.selectById("u2")).thenReturn(u);

        service.unlockUser("u2");
        verify(userMapper).clearLockById("u2");
        verify(userMapper, never()).updateById(any(SysUser.class));
    }

    @Test
    void disablingUserKicksActiveSessionsAfterCommitButUnchangedStatusDoesNotKick() {
        callAs("super1", "super1", "user:manage", "system:admin");
        SysUser u = user("u2", "learner2", "ACTIVE");
        when(userMapper.selectById("u2")).thenReturn(u);

        TransactionSynchronizationManager.initSynchronization();
        try {
            service.updateUser("u2", Map.of("status", "DISABLED"));
            verify(service, never()).kickUser(anyString());
            List<TransactionSynchronization> syncs = new ArrayList<>(TransactionSynchronizationManager.getSynchronizations());
            syncs.forEach(TransactionSynchronization::afterCommit);
            verify(service, times(1)).kickUser("u2");
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }

        u.setStatus("DISABLED");
        clearInvocations(service);
        service.updateUser("u2", Map.of("status", "DISABLED"));
        verify(service, never()).kickUser(anyString());
    }

    @Test
    void userManageNonSuperAdminCannotEditOwnerProfileOrUnlock() {
        callAs("adm1", "adm", "user:manage");
        SysUser ownerU = user("ownerUid", "owner", "ACTIVE");
        when(userMapper.selectById("ownerUid")).thenReturn(ownerU);
        when(roleMapper.findRoleCodesByUserId("ownerUid")).thenReturn(List.of("OWNER"));
        BizException ex1 = assertThrows(BizException.class,
                () -> service.updateUser("ownerUid", Map.of("displayName", "改名攻击")));
        assertEquals(403, ex1.getCode());
        verify(userMapper, never()).updateById(any(SysUser.class));
        BizException ex2 = assertThrows(BizException.class, () -> service.unlockUser("ownerUid"));
        assertEquals(403, ex2.getCode());
    }

    @Test
    void unlockClearsLockedUntilViaExplicitSql() {
        callAs("adm1", "adm", "user:manage");
        SysUser target = user("u100", "u100", "DISABLED");
        when(userMapper.selectById("u100")).thenReturn(target);
        service.unlockUser("u100");
        verify(userMapper).clearLockById("u100");
        verify(userMapper, never()).updateById(any(SysUser.class));
    }

    private void bindPrivilegedRoleTo(String uid, long rid, String permCode) {
        when(userMapper.selectById(uid)).thenReturn(user(uid, "target_" + uid, "ACTIVE"));
        when(roleMapper.findRoleIdsByUserId(uid)).thenReturn(List.of(rid));
        when(permMapper.findPermCodesByRoleId(rid)).thenReturn(List.of(permCode));
        when(roleMapper.findRoleCodesByUserId(uid)).thenReturn(List.of("CUSTOM_ADMIN"));
    }

    @Test
    void userManageOnlyCannotHijackOrDisableOrKickPrivilegedRoleAccount() {
        callAs("um1", "useradmin", "user:manage");
        bindPrivilegedRoleTo("admX", 88L, "system:admin");

        BizException exReset = assertThrows(BizException.class, () -> service.resetPassword("admX", null));
        assertEquals(403, exReset.getCode());
        BizException exDis = assertThrows(BizException.class, () -> service.updateUser("admX", Map.of("status", "DISABLED")));
        assertEquals(403, exDis.getCode());
        BizException exName = assertThrows(BizException.class, () -> service.updateUser("admX", Map.of("displayName", "hijacked")));
        assertEquals(403, exName.getCode());
        BizException exKick = assertThrows(BizException.class, () -> service.kickManagedUser("admX"));
        assertEquals(403, exKick.getCode());
        BizException exUnlock = assertThrows(BizException.class, () -> service.unlockUser("admX"));
        assertEquals(403, exUnlock.getCode());

        verify(userMapper, never()).updateById(any(SysUser.class));
        verify(userMapper, never()).clearLockById(anyString());
        verify(service, never()).kickUser("admX");
    }

    @Test
    void userManageOnlyAlsoBlockedForTargetsHoldingUserManageOrRoleManage() {
        callAs("um1", "useradmin", "user:manage");
        bindPrivilegedRoleTo("um2", 89L, "user:manage");
        assertEquals(403, assertThrows(BizException.class, () -> service.resetPassword("um2", "NewStrong123")).getCode());
        verify(userMapper, never()).updateById(any(SysUser.class));
    }

    @Test
    void superAdminCanMaintainNonOwnerPrivilegedRoleAccount() {
        callAs("super1", "owner", "system:admin", "user:manage");
        bindPrivilegedRoleTo("admX", 88L, "system:admin");
        service.resetPassword("admX", "BrandNewPass99");
        verify(userMapper).updateById(any(SysUser.class));
        service.unlockUser("admX");
        verify(userMapper, times(2)).clearLockById("admX");
    }

    @Test
    void roleManageCannotRemovePrivilegedRoleOrStripAllRoles() {
        callAs("rm1", "roleadmin", "role:manage");
        SysRole privRole = role(55L, "SUPER_X", false);
        when(roleMapper.selectBatchIds(anyCollection())).thenReturn(List.of(privRole));
        when(permMapper.findPermCodesByRoleId(55L)).thenReturn(List.of("system:admin"));
        when(userMapper.selectById("admX")).thenReturn(user("admX", "admX", "ACTIVE"));
        when(roleMapper.findRoleIdsByUserId("admX")).thenReturn(List.of(55L));

        BizException ex = assertThrows(BizException.class,
                () -> service.updateUser("admX", Map.of("roleIds", List.of())));
        assertEquals(403, ex.getCode());
        verify(roleMapper, never()).clearUserRoles(anyString());
        verify(userMapper, never()).updateById(any(SysUser.class));

        // 增删普通角色时不含高管码角色变动，仍允许
        SysRole normalRole = role(56L, "NORMAL_X", false);
        when(roleMapper.selectBatchIds(anyCollection())).thenReturn(List.of(privRole, normalRole));
        when(permMapper.findPermCodesByRoleId(56L)).thenReturn(List.of("audit:read"));
        service.updateUser("admX", Map.of("roleIds", List.of(55L, 56L)));
        verify(roleMapper).clearUserRoles("admX");
    }

    @Test
    void roleManageOnlyCannotChangeDisplayNameOrEmail() {
        callAs("rm1", "roleadmin", "role:manage");
        when(userMapper.selectById("u2")).thenReturn(user("u2", "learner2", "ACTIVE"));
        BizException ex = assertThrows(BizException.class,
                () -> service.updateUser("u2", Map.of("displayName", "改名攻击", "email", "a@b.com")));
        assertEquals(403, ex.getCode());
        verify(userMapper, never()).updateById(any(SysUser.class));
    }

    @Test
    void createUserDefaultsMustChangeTrueUnlessExplicitlyFalse() {
        callAs("um1", "useradmin", "user:manage");
        when(roleMapper.selectList(any())).thenReturn(List.of(role(3L, "LEARNER", true)));

        service.createUser(Map.of("username", "newadminmade", "password", "StrongPass123"));
        ArgumentCaptor<SysUser> cap = ArgumentCaptor.forClass(SysUser.class);
        verify(userMapper).insert(cap.capture());
        assertEquals(Boolean.TRUE, cap.getValue().getMustChange(), "管理员建号默认强制首登改密");

        Map<String, Object> body2 = new HashMap<>();
        body2.put("username", "explicitnoc");
        body2.put("password", "StrongPass123");
        body2.put("mustChange", false);
        service.createUser(body2);
        verify(userMapper, times(2)).insert(cap.capture());
        assertEquals(Boolean.FALSE, cap.getValue().getMustChange(), "显式传 mustChange=false 时尊重调用方");
    }
}

