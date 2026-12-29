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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.core.session.SessionRegistry;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RbacSelfRegistrationTest {
    private SysUserMapper userMapper;
    private SysRoleMapper roleMapper;
    private PasswordEncoder passwordEncoder;
    private SubjectDictService subjectDictService;
    private BankService bankService;
    private RbacService service;

    @BeforeEach
    void setUp() {
        userMapper = mock(SysUserMapper.class);
        roleMapper = mock(SysRoleMapper.class);
        passwordEncoder = mock(PasswordEncoder.class);
        subjectDictService = mock(SubjectDictService.class);
        bankService = mock(BankService.class);
        service = new RbacService(userMapper, roleMapper, mock(SysPermissionMapper.class), passwordEncoder,
                mock(SessionRegistry.class), mock(SessionTracker.class), bankService, subjectDictService);

        SysRole learner = new SysRole();
        learner.setId(3L);
        learner.setCode("LEARNER");
        when(roleMapper.selectList(any())).thenReturn(List.of(learner));
        when(userMapper.selectCount(any())).thenReturn(0L);
        when(passwordEncoder.encode(anyString())).thenAnswer(inv -> "ENC(" + inv.getArgument(0) + ")");
    }

    @Test
    void createsLearnerOnlyAccountWithAtomicPersonalSeedAndRawPassword() {
        SysUser u = service.registerSelf(" new_learner ", "Pass Word 2027", " 小研 ");
        assertEquals("new_learner", u.getUsername());
        assertEquals("小研", u.getDisplayName());
        assertEquals("ENC(Pass Word 2027)", u.getPasswordHash(), "密码内部空格不得被 trim 篡改");
        assertEquals("ACTIVE", u.getStatus());
        assertFalse(u.getMustChange());
        verify(roleMapper).addUserRole(eq(u.getId()), eq(3L));
        verify(roleMapper, never()).addUserRole(eq(u.getId()), eq(1L));
        verify(roleMapper, never()).addUserRole(eq(u.getId()), eq(4L));
        verify(subjectDictService).seedDefaultsForUser(u.getId());
        verify(bankService).getOrCreateWrongBank(u.getId());
    }

    @Test
    void duplicatePrecheckAndConcurrentUniqueKeyBothReturn409WithoutSideEffects() {
        when(userMapper.selectCount(any())).thenReturn(1L);
        BizException dup = assertThrows(BizException.class,
                () -> service.registerSelf("taken_name", "PassWord2027", null));
        assertEquals(409, dup.getCode());
        verify(userMapper, never()).insert(any(SysUser.class));

        reset(userMapper);
        when(userMapper.selectCount(any())).thenReturn(0L);
        when(userMapper.insert(any(SysUser.class))).thenThrow(new DuplicateKeyException("uk_username"));
        BizException raced = assertThrows(BizException.class,
                () -> service.registerSelf("race_name", "PassWord2027", null));
        assertEquals(409, raced.getCode());
        verify(roleMapper, never()).addUserRole(anyString(), anyLong());
        verifyNoInteractions(subjectDictService, bankService);
    }

    @Test
    void missingLearnerRoleAbortsInsteadOfCreatingZeroPrivilegeUser() {
        when(roleMapper.selectList(any())).thenReturn(List.of());
        assertThrows(IllegalStateException.class,
                () -> service.registerSelf("no_role_user", "PassWord2027", null));
        verify(userMapper, never()).insert(any(SysUser.class));
    }
}
