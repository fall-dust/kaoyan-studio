package com.kaoyan.studio.modules.rbac;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.rbac.entity.SysPermission;
import com.kaoyan.studio.modules.rbac.entity.SysRole;
import com.kaoyan.studio.modules.rbac.entity.SysUser;
import com.kaoyan.studio.modules.rbac.mapper.SysPermissionMapper;
import com.kaoyan.studio.modules.rbac.mapper.SysRoleMapper;
import com.kaoyan.studio.modules.rbac.mapper.SysUserMapper;
import com.kaoyan.studio.security.PermissionCatalog;
import com.kaoyan.studio.security.StudioPrincipal;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.core.session.SessionInformation;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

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

    /** 会话纪元（切片 18）：setter 注入保持构造器兼容；未注入（纯单测）时只做本机内存失效。 */
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setJdbc(org.springframework.jdbc.core.JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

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
            m.put("cancelRequestedAt", u.getCancelRequestedAt());
            m.put("cancelEffectiveAt", u.getCancelEffectiveAt());
            List<Long> rids = roleMapper.findRoleIdsByUserId(u.getId());
            m.put("roleIds", rids);
            m.put("roles", roleMapper.findRoleCodesByUserId(u.getId()));
            out.add(m);
        }
        return out;
    }

    @Transactional
    public SysUser createUser(Map<String, Object> body) {
        String username = com.kaoyan.studio.modules.auth.RegistrationPolicy.validateUsername(
                body.get("username") == null ? null : String.valueOf(body.get("username")));
        String rawPassword = body.get("password") == null ? null : String.valueOf(body.get("password"));
        com.kaoyan.studio.modules.auth.RegistrationPolicy.validatePassword(rawPassword);
        if (usernameExists(username)) throw new BizException(409, "用户名已存在：" + username);
        SysUser u = new SysUser();
        u.setId(UUID.randomUUID().toString().replace("-", ""));
        u.setUsername(username);
        u.setPasswordHash(passwordEncoder.encode(rawPassword));
        String displayName = body.get("displayName") == null ? username : String.valueOf(body.get("displayName")).trim();
        u.setDisplayName(displayName.isEmpty() ? username : displayName);
        u.setEmail(body.get("email") == null ? null : String.valueOf(body.get("email")));
        u.setStatus("ACTIVE");
        // 管理员建号默认强制首登改密（除非显式指定 mustChange=false）
        u.setMustChange(!body.containsKey("mustChange") || Boolean.TRUE.equals(body.get("mustChange")));
        u.setFailedCount(0);
        try {
            userMapper.insert(u);
        } catch (DuplicateKeyException e) {
            throw new BizException(409, "用户名已存在：" + username);
        }
        subjectDictService.seedDefaultsForUser(u.getId());
        Object roleIdsObj = body.get("roleIds");
        if (roleIdsObj instanceof Collection<?> col && !col.isEmpty()) {
            requireRoleManage();
            List<Long> ids = toRoleIdList(col);
            assertManagedRoleIdsChangeAllowed(Set.of(), new LinkedHashSet<>(ids), ids);
            assignRolesDirect(u.getId(), ids);
        } else {
            // 新建账号未显式指定角色时默认绑定 LEARNER，避免登录后零权限连环 403
            List<SysRole> learnerRoles = roleMapper.selectList(new LambdaQueryWrapper<SysRole>().eq(SysRole::getCode, "LEARNER").last("LIMIT 1"));
            if (!learnerRoles.isEmpty()) assignRolesDirect(u.getId(), List.of(learnerRoles.get(0).getId()));
        }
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
        assignRolesDirect(u.getId(), List.of(learnerRoles.get(0).getId()));
        subjectDictService.seedDefaultsForUser(u.getId());
        return u;
    }

    @Transactional
    public SysUser updateUser(String id, Map<String, Object> body) {
        SysUser u = userMapper.selectById(id);
        if (u == null) throw new BizException(404, "用户不存在");
        boolean canUserManage = hasAuthority("user:manage") || isSystemAdmin();
        boolean canRoleManage = hasAuthority("role:manage") || isSystemAdmin();
        boolean protectedOwner = isProtectedOwnerAccount(u);
        if (protectedOwner && !isSystemAdmin()) {
            throw new BizException(403, "所有者账号受保护，非超管不可修改其资料或状态");
        }
        boolean touchesProfileOrStatus = body.get("status") != null || body.get("displayName") != null || body.containsKey("email") || body.get("mustChange") != null;
        if (touchesProfileOrStatus && !isSystemAdmin() && holdsPrivilegedRolePermission(id)) {
            throw new BizException(403, "目标账号持有角色/用户管理或系统管理权限，仅超管可维护");
        }
        Set<String> toKick = new LinkedHashSet<>();

        if (body.get("status") != null) {
            if (!canUserManage) throw new BizException(403, "修改账号状态需要用户管理权限");
            String status = String.valueOf(body.get("status"));
            if (!"ACTIVE".equals(status) && !"DISABLED".equals(status)) {
                throw new BizException(400, "账号状态仅支持 ACTIVE 或 DISABLED");
            }
            if (protectedOwner && !"ACTIVE".equals(status)) {
                throw new BizException(403, "所有者账号受保护，不可停用");
            }
            boolean becomingDisabled = "DISABLED".equals(status) && !"DISABLED".equals(u.getStatus());
            if (becomingDisabled) toKick.add(id);
            u.setStatus(status);
        }
        if (body.get("displayName") != null || body.containsKey("email")) {
            if (!canUserManage) throw new BizException(403, "修改账号资料需要用户管理权限");
            if (body.get("displayName") != null) u.setDisplayName(String.valueOf(body.get("displayName")).trim());
            if (body.containsKey("email")) u.setEmail(body.get("email") == null ? null : String.valueOf(body.get("email")));
        }

        List<Long> validatedRoleIds = null;
        if (body.get("roleIds") != null) {
            if (!canRoleManage) throw new BizException(403, "调整用户角色需要角色管理权限");
            List<Long> newIds = toRoleIdList(body.get("roleIds"));
            Set<Long> oldSet = new LinkedHashSet<>(roleMapper.findRoleIdsByUserId(id));
            Set<Long> newSet = new LinkedHashSet<>(newIds);
            if (!oldSet.equals(newSet)) {
                assertManagedRoleIdsChangeAllowed(oldSet, newSet, newIds);
                validatedRoleIds = newIds;
            }
        }
        if (body.get("mustChange") != null) {
            if (!canUserManage) throw new BizException(403, "修改强制改密标记需要用户管理权限");
            boolean mc = Boolean.parseBoolean(String.valueOf(body.get("mustChange")));
            if (protectedOwner && mc) throw new BizException(403, "所有者账号受保护，不可设置强制改密");
            // StudioPrincipal.mustChange 不可变，变更后随在线会话失效重新登录加载新标记立即生效
            if (mc != Boolean.TRUE.equals(u.getMustChange())) {
                u.setMustChange(mc);
                toKick.add(id);
            }
        }
        userMapper.updateById(u);
        if (validatedRoleIds != null) {
            assignRolesDirect(id, validatedRoleIds);
            toKick.add(id);
        }
        kickAfterCommit(toKick);
        return u;
    }

    private List<Long> toRoleIdList(Object roleIdsObj) {
        if (!(roleIdsObj instanceof Collection<?> col)) throw new BizException(400, "roleIds 必须为角色 ID 数组");
        Set<Long> ids = new LinkedHashSet<>();
        for (Object o : col) {
            if (o == null) throw new BizException(400, "角色 ID 不能为空");
            try { ids.add(Long.valueOf(String.valueOf(o))); }
            catch (NumberFormatException e) { throw new BizException(400, "非法的角色 ID：" + o); }
        }
        return new ArrayList<>(ids);
    }

    private void assignRolesDirect(String userId, Collection<Long> roleIds) {
        roleMapper.clearUserRoles(userId);
        for (Long rid : new LinkedHashSet<>(roleIds)) roleMapper.addUserRole(userId, rid);
    }

    private void assertManagedRoleIdsChangeAllowed(Set<Long> oldSet, Set<Long> newSet, Collection<Long> requestedIds) {
        Set<Long> union = new LinkedHashSet<>(oldSet);
        union.addAll(newSet);
        List<SysRole> knownRoles = union.isEmpty() ? List.of() : roleMapper.selectByIds(union);
        Set<Long> existingIds = new HashSet<>();
        Long ownerRoleId = null;
        Long gateRoleId = null;
        for (SysRole r : knownRoles) {
            existingIds.add(r.getId());
            if ("OWNER".equals(r.getCode())) ownerRoleId = r.getId();
            if ("GATE".equals(r.getCode())) gateRoleId = r.getId();
        }
        for (Long rid : requestedIds) {
            if (!existingIds.contains(rid)) throw new BizException(400, "角色不存在：" + rid);
        }
        if (ownerRoleId != null && oldSet.contains(ownerRoleId) != newSet.contains(ownerRoleId)) {
            throw new BizException(403, "OWNER 角色绑定关系不可通过接口分配或移除");
        }
        if (gateRoleId != null && oldSet.contains(gateRoleId) != newSet.contains(gateRoleId)) {
            throw new BizException(403, "GATE 系统内部角色不可通过接口分配或移除");
        }
        if (!isSystemAdmin()) {
            Set<Long> changed = new LinkedHashSet<>(newSet);
            changed.removeAll(oldSet);
            Set<Long> removed = new LinkedHashSet<>(oldSet);
            removed.removeAll(newSet);
            changed.addAll(removed);
            for (Long rid : changed) {
                List<String> perms = permMapper.findPermCodesByRoleId(rid);
                if (perms != null && perms.stream().anyMatch(PermissionCatalog.SUPER_ADMIN_ONLY_CODES::contains)) {
                    throw new BizException(403, "非超管不可授予或移除包含角色/用户管理或系统管理权限的角色");
                }
            }
        }
    }

    /** 管理员重置密码：统一密码强度；留空时由后端 SecureRandom 生成临时密码并仅返回一次。 */
    @Transactional
    public String resetPassword(String id, String newPassword) {
        SysUser u = userMapper.selectById(id);
        if (u == null) throw new BizException(404, "用户不存在");
        if (isProtectedOwnerAccount(u)) throw new BizException(403, "所有者账号受保护，请通过个人中心修改密码");
        if (!isSystemAdmin() && holdsPrivilegedRolePermission(id)) {
            throw new BizException(403, "非超管不可重置持有管理权限账号的密码");
        }
        boolean generated = newPassword == null || newPassword.isBlank();
        String plain = generated ? generateTemporaryPassword() : newPassword;
        if (!generated) com.kaoyan.studio.modules.auth.RegistrationPolicy.validatePassword(plain);
        u.setPasswordHash(passwordEncoder.encode(plain));
        u.setMustChange(true);
        u.setFailedCount(0);
        userMapper.updateById(u);
        userMapper.clearLockById(id);
        kickAfterCommit(List.of(id));
        return generated ? plain : null;
    }

    private String generateTemporaryPassword() {
        java.security.SecureRandom random = new java.security.SecureRandom();
        String letters = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKMNPQRSTUVWXYZ";
        String digits = "23456789";
        List<Character> chars = new ArrayList<>();
        for (int i = 0; i < 8; i++) chars.add(letters.charAt(random.nextInt(letters.length())));
        for (int i = 0; i < 4; i++) chars.add(digits.charAt(random.nextInt(digits.length())));
        Collections.shuffle(chars, random);
        StringBuilder sb = new StringBuilder("T7");
        for (Character c : chars) sb.append(c);
        String result = sb.toString();
        com.kaoyan.studio.modules.auth.RegistrationPolicy.validatePassword(result);
        return result;
    }

    public void unlockUser(String id) {
        SysUser u = userMapper.selectById(id);
        if (u == null) throw new BizException(404, "用户不存在");
        if (isProtectedOwnerAccount(u) && !isSystemAdmin()) throw new BizException(403, "解锁所有者账号需要系统管理权限");
        if (!isSystemAdmin() && holdsPrivilegedRolePermission(id)) {
            throw new BizException(403, "非超管不可解锁持有管理权限的账号");
        }
        userMapper.clearLockById(id);
    }

    public void kickManagedUser(String id) {
        SysUser u = userMapper.selectById(id);
        if (u == null) throw new BizException(404, "用户不存在");
        if (isProtectedOwnerAccount(u)) throw new BizException(403, "所有者账号不可被管理员强制踢下线");
        if (!isSystemAdmin() && holdsPrivilegedRolePermission(id)) {
            throw new BizException(403, "非超管不可强制踢下线持有管理权限的账号");
        }
        kickUser(id);
    }

    /** 目标账号当前绑定角色中是否包含任一高管专属权限码（system:admin / role:manage / user:manage）。 */
    private boolean holdsPrivilegedRolePermission(String userId) {
        List<Long> rids = roleMapper.findRoleIdsByUserId(userId);
        if (rids == null || rids.isEmpty()) return false;
        for (Long rid : rids) {
            List<String> perms = permMapper.findPermCodesByRoleId(rid);
            if (perms != null && perms.stream().anyMatch(PermissionCatalog.SUPER_ADMIN_ONLY_CODES::contains)) {
                return true;
            }
        }
        return false;
    }

    private boolean hasAuthority(String code) {
        org.springframework.security.core.Authentication auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities() != null && auth.getAuthorities().stream().anyMatch(a -> code.equals(a.getAuthority()));
    }

    private boolean isSystemAdmin() {
        return hasAuthority(PermissionCatalog.SYSTEM_ADMIN);
    }

    private void requireRoleManage() {
        if (!hasAuthority(PermissionCatalog.ROLE_MANAGE) && !isSystemAdmin()) {
            throw new BizException(403, "调整用户角色需要角色管理权限");
        }
    }

    private boolean isProtectedOwnerAccount(SysUser u) {
        if (u == null) return false;
        if ("owner".equals(u.getUsername())) return true;
        List<String> codes = roleMapper.findRoleCodesByUserId(u.getId());
        return codes != null && codes.contains("OWNER");
    }

    private void kickAfterCommit(Collection<String> userIds) {
        List<String> distinct = userIds.stream().filter(Objects::nonNull).distinct().toList();
        if (distinct.isEmpty()) return;
        Runnable task = () -> distinct.forEach(this::kickUser);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { task.run(); }
            });
        } else {
            task.run();
        }
    }

    public void kickUser(String id) {
        SysUser target = userMapper.selectById(id);
        String username = target != null ? target.getUsername() : null;
        // 0) 会话纪元 +1（切片 18）：所有实例上的旧会话在下一次请求被 SessionEpochFilter 拒绝，不依赖本机内存
        if (jdbc != null) {
            try {
                jdbc.update("UPDATE studio_sys_user SET session_epoch = session_epoch + 1 WHERE id=?", id);
            } catch (Exception ignored) {
                // 纪元 +1 失败仍走下面的本机内存失效兜底
            }
        }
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
        boolean systemAdmin = isSystemAdmin();
        SysRole r;
        Set<String> permCodes = null;
        if (body.get("permissionCodes") != null) {
            if (!(body.get("permissionCodes") instanceof Collection<?> rawPerms)) {
                throw new BizException(400, "permissionCodes 必须为权限码数组");
            }
            Set<String> dedup = new LinkedHashSet<>();
            for (Object p : rawPerms) {
                String code = String.valueOf(p);
                if (!PermissionCatalog.isKnown(code)) throw new BizException(400, "未知权限码：" + code);
                dedup.add(code);
            }
            permCodes = dedup;
        }

        if (id == null) {
            String codeRaw = body.get("code") == null ? "" : String.valueOf(body.get("code")).trim();
            String code = codeRaw.toUpperCase(java.util.Locale.ROOT);
            String name = body.get("name") == null ? "" : String.valueOf(body.get("name")).trim();
            if (code.isEmpty() || name.isEmpty()) throw new BizException(400, "角色编码与名称不能为空");
            if (!code.matches("^[A-Z][A-Z0-9_]{1,47}$")) throw new BizException(400, "角色编码需以大写字母开头，仅含大写字母、数字或下划线（2-48位）");
            if ("OWNER".equals(code) || "GATE".equals(code)) throw new BizException(400, "保留角色编码不可创建：" + code);
            if (roleMapper.selectCount(new LambdaQueryWrapper<SysRole>().eq(SysRole::getCode, code)) > 0) {
                throw new BizException(409, "角色编码已存在：" + code);
            }
            if (permCodes != null && !systemAdmin && permCodes.stream().anyMatch(PermissionCatalog.SUPER_ADMIN_ONLY_CODES::contains)) {
                throw new BizException(403, "非超管不可授予角色/用户管理或系统管理权限");
            }
            r = new SysRole();
            r.setCode(code);
            r.setName(name);
            r.setDescr(body.get("descr") == null ? null : String.valueOf(body.get("descr")));
            r.setBuiltin(false);
            r.setSortOrder(body.get("sortOrder") == null ? 100 : Integer.valueOf(String.valueOf(body.get("sortOrder"))));
            try {
                roleMapper.insert(r);
            } catch (DuplicateKeyException e) {
                throw new BizException(409, "角色编码已存在：" + code);
            }
            if (permCodes != null) applyRolePermissions(r.getId(), permCodes);
            return r;
        }

        r = roleMapper.selectById(id);
        if (r == null) throw new BizException(404, "角色不存在");
        if ("GATE".equals(r.getCode())) throw new BizException(403, "GATE 系统内部角色不可编辑");
        if (body.get("code") != null) {
            String nextCode = String.valueOf(body.get("code")).trim().toUpperCase(java.util.Locale.ROOT);
            if (!r.getCode().equals(nextCode)) throw new BizException(400, "角色编码创建后不可修改");
        }
        if ("OWNER".equals(r.getCode())) {
            if (permCodes != null) throw new BizException(403, "OWNER 隐式持有全部权限，权限矩阵不可修改");
            if (!systemAdmin) throw new BizException(403, "所有者角色仅超管可维护");
        }
        if (permCodes != null) {
            if (!systemAdmin) {
                if (Boolean.TRUE.equals(r.getBuiltin())) throw new BizException(403, "内置角色权限矩阵仅超管可修改");
                List<String> existingCodes = permMapper.findPermCodesByRoleId(r.getId());
                boolean touchesPrivileged = permCodes.stream().anyMatch(PermissionCatalog.SUPER_ADMIN_ONLY_CODES::contains)
                        || (existingCodes != null && existingCodes.stream().anyMatch(PermissionCatalog.SUPER_ADMIN_ONLY_CODES::contains));
                if (touchesPrivileged) throw new BizException(403, "非超管不可修改含管理权限的角色或授予管理权限");
            }
        }
        if (body.get("name") != null) {
            String name = String.valueOf(body.get("name")).trim();
            if (name.isEmpty()) throw new BizException(400, "角色名称不能为空");
            r.setName(name);
        }
        if (body.get("descr") != null) r.setDescr(String.valueOf(body.get("descr")));
        roleMapper.updateById(r);
        if (permCodes != null) {
            applyRolePermissions(r.getId(), permCodes);
            kickAfterCommit(roleMapper.findUserIdsByRoleId(r.getId()));
        }
        return r;
    }

    private void applyRolePermissions(Long roleId, Set<String> permCodes) {
        permMapper.clearRolePerms(roleId);
        for (String p : permCodes) permMapper.addRolePerm(roleId, p);
    }

    @Transactional
    public void deleteRole(Long id) {
        SysRole r = roleMapper.selectById(id);
        if (r == null) return;
        if (Boolean.TRUE.equals(r.getBuiltin()) || "OWNER".equals(r.getCode()) || "GATE".equals(r.getCode())) {
            throw new BizException(403, "内置角色或系统角色不可删除");
        }
        List<String> affectedUsers = roleMapper.findUserIdsByRoleId(r.getId());
        roleMapper.deleteById(id);
        kickAfterCommit(affectedUsers);
    }
}
