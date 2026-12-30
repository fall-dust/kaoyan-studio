package com.kaoyan.studio.modules.rbac;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.bank.BankService;
import com.kaoyan.studio.modules.bank.SubjectDictService;
import com.kaoyan.studio.modules.rbac.entity.SysUser;
import com.kaoyan.studio.modules.rbac.mapper.SysPermissionMapper;
import com.kaoyan.studio.modules.rbac.mapper.SysRoleMapper;
import com.kaoyan.studio.modules.rbac.mapper.SysUserMapper;
import com.kaoyan.studio.security.SessionTracker;
import com.kaoyan.studio.security.StudioPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.core.session.SessionRegistry;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 用户管理「强制下次改密」开关：权限边界、所有者保护、变更后踢下线重登生效且不触发多余下线。 */
class RbacUserAdminMustChangeTest {
    private SysUserMapper userMapper;
    private SysRoleMapper roleMapper;
    private RbacService service;

    @BeforeEach
    void setUp() {
        userMapper = mock(SysUserMapper.class);
        roleMapper = mock(SysRoleMapper.class);
        SysPermissionMapper permMapper = mock(SysPermissionMapper.class);
        service = spy(new RbacService(userMapper, roleMapper, permMapper, new BCryptPasswordEncoder(),
                mock(SessionRegistry.class), mock(SessionTracker.class),
                mock(BankService.class), mock(SubjectDictService.class)));
        doNothing().when(service).kickUser(anyString());
        lenient().when(roleMapper.findRoleIdsByUserId(anyString())).thenReturn(List.of(3L));
        lenient().when(permMapper.findPermCodesByRoleId(anyLong())).thenReturn(List.of());
    }

    @AfterEach
    void tearDown() { SecurityContextHolder.clearContext(); }

    private void callAs(String... auths) {
        List<SimpleGrantedAuthority> ga = List.of(auths).stream().map(SimpleGrantedAuthority::new).toList();
        StudioPrincipal p = new StudioPrincipal("admin1", "admin1", "admin1", "", true, List.of(auths));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(p, null, ga));
    }

    private SysUser target(String id, String username, boolean mustChange) {
        SysUser u = new SysUser();
        u.setId(id); u.setUsername(username); u.setDisplayName(username);
        u.setStatus("ACTIVE"); u.setMustChange(mustChange);
        return u;
    }

    @Test
    void enableMustChangePersistsAndKicksForFreshPrincipal() {
        callAs("user:manage");
        SysUser u = target("u_target", "student1", false);
        when(userMapper.selectById("u_target")).thenReturn(u);

        service.updateUser("u_target", Map.of("mustChange", true));

        assertTrue(u.getMustChange());
        verify(userMapper).updateById(u);
        verify(service).kickUser("u_target");
    }

    @Test
    void unchangedMustChangeDoesNotKickUser() {
        callAs("user:manage");
        SysUser u = target("u_target", "student1", true);
        when(userMapper.selectById("u_target")).thenReturn(u);

        service.updateUser("u_target", Map.of("mustChange", true));

        verify(userMapper).updateById(u);
        verify(service, never()).kickUser(anyString());
    }

    @Test
    void roleManageOnlyCannotToggleMustChange() {
        callAs("role:manage");
        when(userMapper.selectById("u_target")).thenReturn(target("u_target", "student1", false));

        BizException ex = assertThrows(BizException.class,
                () -> service.updateUser("u_target", Map.of("mustChange", true)));
        assertEquals(403, ex.getCode());
        verify(userMapper, never()).updateById(any(SysUser.class));
    }

    @Test
    void protectedOwnerCannotBeMarkedMustChange() {
        callAs("system:admin");
        SysUser owner = target("u_owner", "owner", false);
        when(userMapper.selectById("u_owner")).thenReturn(owner);
        when(roleMapper.findRoleCodesByUserId("u_owner")).thenReturn(List.of("OWNER"));

        BizException ex = assertThrows(BizException.class,
                () -> service.updateUser("u_owner", Map.of("mustChange", true)));
        assertEquals(403, ex.getCode());
        verify(userMapper, never()).updateById(any(SysUser.class));
    }
}
