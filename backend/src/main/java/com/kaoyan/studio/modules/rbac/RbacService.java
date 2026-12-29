package com.kaoyan.studio.modules.rbac;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.rbac.entity.SysPermission;
import com.kaoyan.studio.modules.rbac.entity.SysRole;
import com.kaoyan.studio.modules.rbac.entity.SysUser;
import com.kaoyan.studio.modules.rbac.mapper.SysPermissionMapper;
import com.kaoyan.studio.modules.rbac.mapper.SysRoleMapper;
import com.kaoyan.studio.modules.rbac.mapper.SysUserMapper;
import com.kaoyan.studio.security.StudioPrincipal;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.core.session.SessionInformation;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.*;

@Service
public class RbacService {
    private final SysUserMapper userMapper;
    private final SysRoleMapper roleMapper;
    private final SysPermissionMapper permMapper;
    private final PasswordEncoder passwordEncoder;
    private final SessionRegistry sessionRegistry;
    private final com.kaoyan.studio.security.SessionTracker sessionTracker;
    private final com.kaoyan.studio.modules.bank.BankService bankService;
    private final com.kaoyan.studio.modules.bank.SubjectDictService subjectDictService;

    public RbacService(SysUserMapper userMapper, SysRoleMapper roleMapper, SysPermissionMapper permMapper,
                       PasswordEncoder passwordEncoder, SessionRegistry sessionRegistry,
                       com.kaoyan.studio.security.SessionTracker sessionTracker,
                       @org.springframework.context.annotation.Lazy com.kaoyan.studio.modules.bank.BankService bankService,
                       com.kaoyan.studio.modules.bank.SubjectDictService subjectDictService) {
        this.userMapper = userMapper;
        this.roleMapper = roleMapper;
        this.permMapper = permMapper;
        this.passwordEncoder = passwordEncoder;
        this.sessionRegistry = sessionRegistry;
        this.sessionTracker = sessionTracker;
        this.bankService = bankService;
        this.subjectDictService = subjectDictService;
    }

    public List<Map<String, Object>> listUsers() {
        List<SysUser> users = userMapper.selectList(new LambdaQueryWrapper<SysUser>().orderByAsc(SysUser::getCreatedAt));
        List<Map<String, Object>> out = new ArrayList<>();
        for (SysUser u : users) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", u.getId());
            m.put("username", u.getUsername());
            m.put("displayName", u.getDisplayName());
            m.put("email", u.getEmail());
            m.put("status", u.getStatus());
            m.put("mustChange", u.getMustChange());
            m.put("lastLoginAt", u.getLastLoginAt());
            m.put("lockedUntil", u.getLockedUntil());
            m.put("createdAt", u.getCreatedAt());
            List<Long> rids = roleMapper.findRoleIdsByUserId(u.getId());
            m.put("roleIds", rids);
            m.put("roles", roleMapper.findRoleCodesByUserId(u.getId()));
            out.add(m);
        }
        return out;
    }

    @Transactional
    public SysUser createUser(Map<String, Object> body) {
        String username = String.valueOf(body.getOrDefault("username", "")).trim();
        String password = String.valueOf(body.getOrDefault("password", "")).trim();
        if (username.isEmpty() || password.length() < 6) throw new BizException("用户名不能为空且密码至少 6 位");
        if (userMapper.selectCount(new LambdaQueryWrapper<SysUser>().eq(SysUser::getUsername, username)) > 0) {
            throw new BizException("用户名已存在：" + username);
        }
        SysUser u = new SysUser();
        u.setId(UUID.randomUUID().toString().replace("-", ""));
        u.setUsername(username);
        u.setPasswordHash(passwordEncoder.encode(password));
        u.setDisplayName(String.valueOf(body.getOrDefault("displayName", username)));
        u.setEmail(body.get("email") == null ? null : String.valueOf(body.get("email")));
        u.setStatus("ACTIVE");
        u.setMustChange(Boolean.TRUE.equals(body.get("mustChange")));
        u.setFailedCount(0);
        userMapper.insert(u);
        subjectDictService.seedDefaultsForUser(u.getId());
        Object roleIdsObj = body.get("roleIds");
        if (!(roleIdsObj instanceof Collection<?> col) || col.isEmpty()) {
            // 新建账号未显式指定角色时默认绑定 LEARNER，避免登录后零权限连环 403
            List<SysRole> learnerRoles = roleMapper.selectList(new LambdaQueryWrapper<SysRole>().eq(SysRole::getCode, "LEARNER").last("LIMIT 1"));
            if (!learnerRoles.isEmpty()) {
                bindUserRoles(u.getId(), List.of(learnerRoles.get(0).getId()));
                try { bankService.getOrCreateWrongBank(u.getId()); } catch (Exception ignored) {}
                return u;
            }
        }
        bindUserRoles(u.getId(), roleIdsObj);
        try { bankService.getOrCreateWrongBank(u.getId()); } catch (Exception ignored) {}
        return u;
    }

    public boolean usernameExists(String username) {
        String normalized = username == null ? "" : username.trim();
        if (normalized.isEmpty()) return false;
        return userMapper.selectCount(new LambdaQueryWrapper<SysUser>().eq(SysUser::getUsername, normalized)) > 0;
    }

    /** 自助注册：角色固定 LEARNER，不信任任何外部传入角色，并原子初始化个人科目与错题库。 */
    @Transactional
    public SysUser registerSelf(String rawUsername, String rawPassword, String rawDisplayName) {
        String username = com.kaoyan.studio.modules.auth.RegistrationPolicy.validateUsername(rawUsername);
        com.kaoyan.studio.modules.auth.RegistrationPolicy.validatePassword(rawPassword);
        String displayName = com.kaoyan.studio.modules.auth.RegistrationPolicy.normalizeDisplayName(rawDisplayName, username);
        if (usernameExists(username)) throw new BizException(409, "该用户名已被使用，请换一个试试");

        List<SysRole> learnerRoles = roleMapper.selectList(
                new LambdaQueryWrapper<SysRole>().eq(SysRole::getCode, "LEARNER").last("LIMIT 1"));
        if (learnerRoles.isEmpty()) throw new IllegalStateException("系统缺少 LEARNER 角色，无法完成注册");

        SysUser u = new SysUser();
        u.setId(UUID.randomUUID().toString().replace("-", ""));
        u.setUsername(username);
        u.setPasswordHash(passwordEncoder.encode(rawPassword));
        u.setDisplayName(displayName);
        u.setStatus("ACTIVE");
        u.setMustChange(false);
        u.setFailedCount(0);
        try {
            userMapper.insert(u);
        } catch (DuplicateKeyException e) {
            throw new BizException(409, "该用户名已被使用，请换一个试试");
        }
        bindUserRoles(u.getId(), List.of(learnerRoles.get(0).getId()));
        subjectDictService.seedDefaultsForUser(u.getId());
        bankService.getOrCreateWrongBank(u.getId());
        return u;
    }

    @Transactional
    public SysUser updateUser(String id, Map<String, Object> body) {
        SysUser u = userMapper.selectById(id);
        if (u == null) throw new BizException(404, "用户不存在");
        if (body.get("displayName") != null) u.setDisplayName(String.valueOf(body.get("displayName")));
        if (body.containsKey("email")) u.setEmail(body.get("email") == null ? null : String.valueOf(body.get("email")));
        if (body.get("status") != null) u.setStatus(String.valueOf(body.get("status")));
        userMapper.updateById(u);
        if (body.get("roleIds") != null) bindUserRoles(id, body.get("roleIds"));
        return u;
    }

    private void bindUserRoles(String userId, Object roleIdsObj) {
        if (!(roleIdsObj instanceof Collection<?> col)) return;
        roleMapper.clearUserRoles(userId);
        for (Object o : col) roleMapper.addUserRole(userId, Long.valueOf(String.valueOf(o)));
    }

    public void resetPassword(String id, String newPassword) {
        if (newPassword == null || newPassword.length() < 6) throw new BizException("新密码至少 6 位");
        SysUser u = userMapper.selectById(id);
        if (u == null) throw new BizException(404, "用户不存在");
        u.setPasswordHash(passwordEncoder.encode(newPassword));
        u.setMustChange(true);
        userMapper.updateById(u);
        kickUser(id);
    }

    public void unlockUser(String id) {
        SysUser u = userMapper.selectById(id);
        if (u == null) throw new BizException(404, "用户不存在");
        u.setFailedCount(0);
        u.setLockedUntil(null);
        u.setStatus("ACTIVE");
        userMapper.updateById(u);
    }

    public void kickUser(String id) {
        SysUser target = userMapper.selectById(id);
        String username = target != null ? target.getUsername() : null;
        // 1) 直接遍历活动 HttpSession，使目标用户会话立即失效（对 REST 登录 100% 生效）
        for (jakarta.servlet.http.HttpSession session : new ArrayList<>(sessionTracker.getActiveSessions())) {
            try {
                Object attr = session.getAttribute(
                        org.springframework.security.web.context.HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
                if (attr instanceof org.springframework.security.core.context.SecurityContext ctx && ctx.getAuthentication() != null) {
                    Object p = ctx.getAuthentication().getPrincipal();
                    String pu = p instanceof StudioPrincipal sp ? sp.getUid() : null;
                    String un = p instanceof StudioPrincipal sp ? sp.getUsername() : String.valueOf(ctx.getAuthentication().getName());
                    boolean matchUid = pu != null && pu.equals(id);
                    boolean matchName = username != null && username.equals(un);
                    if (matchUid || matchName) {
                        session.invalidate();
                    }
                }
            } catch (IllegalStateException ignored) {
                // 已失效会话忽略
            }
        }
        // 2) 兜底：同步清理 Spring SessionRegistry 中的会话标记
        for (Object principal : sessionRegistry.getAllPrincipals()) {
            if (principal instanceof StudioPrincipal sp && id.equals(sp.getUid())) {
                List<SessionInformation> infos = sessionRegistry.getAllSessions(principal, false);
                for (SessionInformation info : infos) info.expireNow();
            }
        }
    }

    public List<Map<String, Object>> listRoles() {
        List<SysRole> roles = roleMapper.selectList(new LambdaQueryWrapper<SysRole>().orderByAsc(SysRole::getSortOrder, SysRole::getId));
        List<Map<String, Object>> out = new ArrayList<>();
        for (SysRole r : roles) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.getId());
            m.put("code", r.getCode());
            m.put("name", r.getName());
            m.put("descr", r.getDescr());
            m.put("builtin", r.getBuiltin());
            m.put("sortOrder", r.getSortOrder());
            m.put("permissionCodes", permMapper.findPermCodesByRoleId(r.getId()));
            m.put("userCount", userMapper.selectCount(new LambdaQueryWrapper<SysUser>().apply("id IN (SELECT user_id FROM studio_sys_user_role WHERE role_id = {0})", r.getId())));
            out.add(m);
        }
        return out;
    }

    @Transactional
    public SysRole saveRole(Long id, Map<String, Object> body) {
        SysRole r = id == null ? new SysRole() : roleMapper.selectById(id);
        if (r == null) throw new BizException(404, "角色不存在");
        if (body.get("code") != null) r.setCode(String.valueOf(body.get("code")).trim());
        if (body.get("name") != null) r.setName(String.valueOf(body.get("name")).trim());
        if (body.get("descr") != null) r.setDescr(String.valueOf(body.get("descr")));
        r.setBuiltin(r.getBuiltin() != null && r.getBuiltin());
        if (r.getSortOrder() == null) r.setSortOrder(body.get("sortOrder") == null ? 100 : Integer.valueOf(String.valueOf(body.get("sortOrder"))));
        if (id == null) {
            if (r.getCode() == null || r.getCode().isEmpty() || r.getName() == null || r.getName().isEmpty()) throw new BizException("角色编码与名称不能为空");
            roleMapper.insert(r);
        } else {
            roleMapper.updateById(r);
        }
        if (body.get("permissionCodes") instanceof Collection<?> perms) {
            permMapper.clearRolePerms(r.getId());
            for (Object p : perms) permMapper.addRolePerm(r.getId(), String.valueOf(p));
        }
        return r;
    }

    public void deleteRole(Long id) {
        SysRole r = roleMapper.selectById(id);
        if (r == null) return;
        if (Boolean.TRUE.equals(r.getBuiltin())) throw new BizException("内置角色不可删除，可修改其名称或权限");
        if ("OWNER".equals(r.getCode())) throw new BizException("所有者角色不可删除");
        roleMapper.deleteById(id);
    }
}
