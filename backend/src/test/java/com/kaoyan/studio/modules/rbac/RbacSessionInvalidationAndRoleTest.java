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
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RbacSessionInvalidationAndRoleTest {
    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private RbacService newSpy(SysUserMapper um, SysRoleMapper rm, SysPermissionMapper pm) {
        RbacService s = spy(new RbacService(um, rm, pm, new BCryptPasswordEncoder(),
                mock(SessionRegistry.class), mock(SessionTracker.class),
                mock(BankService.class), mock(SubjectDictService.class)));
        doNothing().when(s).kickUser(anyString());
        return s;
    }

    private void callAs(String uid, String... auths) {
        List<SimpleGrantedAuthority> ga = java.util.Arrays.stream(auths).map(SimpleGrantedAuthority::new).toList();
        StudioPrincipal p = new StudioPrincipal(uid, "u_" + uid, "u_" + uid, "", true, List.of(auths));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(p, null, ga));
    }

    @Test
    void rolePermissionChangeKicksAffectedUsersAfterCommitOnly() {
        callAs("owner1", "system:admin");
        SysUserMapper um = mock(SysUserMapper.class);
        SysRoleMapper rm = mock(SysRoleMapper.class);
        SysPermissionMapper pm = mock(SysPermissionMapper.class);
        RbacService s = newSpy(um, rm, pm);

        SysRole r = new SysRole();
        r.setId(20L); r.setCode("CUSTOM_R"); r.setName("自定义"); r.setBuiltin(false);
        when(rm.selectById(20L)).thenReturn(r);
        when(pm.findPermCodesByRoleId(20L)).thenReturn(List.of("study:self"));
        when(rm.findUserIdsByRoleId(20L)).thenReturn(List.of("uA", "uB", "uA"));

        TransactionSynchronizationManager.initSynchronization();
        try {
            s.saveRole(20L, Map.of("permissionCodes", List.of("study:self", "ai:use")));
            verify(s, never()).kickUser(anyString());
            for (TransactionSynchronization ts : TransactionSynchronizationManager.getSynchronizations()) ts.afterCommit();
            verify(s, times(1)).kickUser("uA");
            verify(s, times(1)).kickUser("uB");
            verify(pm).addRolePerm(20L, "ai:use");
            verify(pm, times(2)).addRolePerm(eq(20L), anyString());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void deleteRoleBlocksBuiltinAndKicksBoundUsersAfterCommit() {
        callAs("owner1", "system:admin");
        SysUserMapper um = mock(SysUserMapper.class);
        SysRoleMapper rm = mock(SysRoleMapper.class);
        SysPermissionMapper pm = mock(SysPermissionMapper.class);
        RbacService s = newSpy(um, rm, pm);

        SysRole builtin = new SysRole();
        builtin.setId(2L); builtin.setCode("GATE"); builtin.setBuiltin(true);
        when(rm.selectById(2L)).thenReturn(builtin);
        assertThrows(BizException.class, () -> s.deleteRole(2L));
        verify(rm, never()).deleteById(anyLong());

        SysRole custom = new SysRole();
        custom.setId(21L); custom.setCode("TEMP"); custom.setBuiltin(false);
        when(rm.selectById(21L)).thenReturn(custom);
        when(rm.findUserIdsByRoleId(21L)).thenReturn(List.of("uZ"));

        TransactionSynchronizationManager.initSynchronization();
        try {
            s.deleteRole(21L);
            verify(s, never()).kickUser(anyString());
            for (TransactionSynchronization ts : TransactionSynchronizationManager.getSynchronizations()) ts.afterCommit();
            verify(s).kickUser("uZ");
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void nonSuperAdminCannotAssignPrivilegedCustomRoleOrModifyGate() {
        callAs("rmOnly", "role:manage");
        SysUserMapper um = mock(SysUserMapper.class);
        SysRoleMapper rm = mock(SysRoleMapper.class);
        SysPermissionMapper pm = mock(SysPermissionMapper.class);
        RbacService s = newSpy(um, rm, pm);

        SysRole adminRole = new SysRole();
        adminRole.setId(2L); adminRole.setCode("ADMIN"); adminRole.setBuiltin(true);
        // 构造一个自定义但带 user:manage 的角色
        SysRole risky = new SysRole();
        risky.setId(30L); risky.setCode("RISKY"); risky.setBuiltin(false);
        when(rm.selectBatchIds(anyCollection())).thenReturn(List.of(risky));
        when(pm.findPermCodesByRoleId(30L)).thenReturn(List.of("user:manage"));

        assertThrows(BizException.class, () -> {
            // 通过 updateUser 触发角色分配规则
            SysUser u = new SysUser(); u.setId("uT"); u.setUsername("plainuser"); u.setStatus("ACTIVE");
            when(um.selectById("uT")).thenReturn(u);
            when(rm.findRoleIdsByUserId("uT")).thenReturn(List.of(3L));
            s.updateUser("uT", Map.of("roleIds", List.of(3L, 30L)));
        });
        verify(rm, never()).clearUserRoles(anyString());

        callAs("owner1", "system:admin");
        SysRole gate = new SysRole();
        gate.setId(5L); gate.setCode("GATE"); gate.setBuiltin(true);
        when(rm.selectById(5L)).thenReturn(gate);
        assertThrows(BizException.class, () -> s.saveRole(5L, Map.of("name", "改名")));
    }

    @Test
    void gateMembershipCannotBeChangedViaApiEvenForSuperAdmin() {
        callAs("owner1", "system:admin");
        SysUserMapper um = mock(SysUserMapper.class);
        SysRoleMapper rm = mock(SysRoleMapper.class);
        SysPermissionMapper pm = mock(SysPermissionMapper.class);
        RbacService s = newSpy(um, rm, pm);

        SysRole gate = new SysRole(); gate.setId(2L); gate.setCode("GATE"); gate.setBuiltin(true);
        SysRole learner = new SysRole(); learner.setId(3L); learner.setCode("LEARNER"); learner.setBuiltin(true);
        when(rm.selectBatchIds(anyCollection())).thenReturn(List.of(learner, gate));
        SysUser u = new SysUser(); u.setId("uPlain"); u.setUsername("plainuser"); u.setStatus("ACTIVE");
        when(um.selectById("uPlain")).thenReturn(u);
        when(rm.findRoleIdsByUserId("uPlain")).thenReturn(List.of(3L));

        assertThrows(BizException.class, () -> s.updateUser("uPlain", Map.of("roleIds", List.of(2L, 3L))));
        verify(rm, never()).clearUserRoles(anyString());
    }
}
