package com.kaoyan.studio.modules.rbac;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.auth.RegistrationPolicy;
import com.kaoyan.studio.modules.bank.BankService;
import com.kaoyan.studio.modules.bank.SubjectDictService;
import com.kaoyan.studio.modules.rbac.entity.SysRole;
import com.kaoyan.studio.modules.rbac.entity.SysUser;
import com.kaoyan.studio.modules.rbac.mapper.SysRoleMapper;
import com.kaoyan.studio.modules.rbac.mapper.SysUserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.annotation.Order;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * owner 账号首次启动引导器：
 * - 全新安装导入 01-schema.sql + 02-seed.sql 后，库内还没有任何账号；
 * - 后端读取环境变量 KAOYAN_OWNER_PASSWORD（映射到 kaoyan.bootstrap.owner-password），
 *   若 owner 账号不存在则创建并绑定 OWNER 角色，同时初始化默认科目与错题库；
 * - owner 已存在时只做角色兜底绑定，绝不覆盖既有密码；如配置值与库内密码不一致仅告警提示；
 * - 未配置 KAOYAN_OWNER_PASSWORD 时跳过（不影响普通用户自助注册）。
 */
@Component
@Order(10)
public class OwnerBootstrapRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(OwnerBootstrapRunner.class);

    private final SysUserMapper userMapper;
    private final SysRoleMapper roleMapper;
    private final PasswordEncoder passwordEncoder;
    private final SubjectDictService subjectDictService;
    private final BankService bankService;
    private final String ownerPassword;

    public OwnerBootstrapRunner(SysUserMapper userMapper, SysRoleMapper roleMapper,
                                PasswordEncoder passwordEncoder, SubjectDictService subjectDictService,
                                @Lazy BankService bankService,
                                @Value("${kaoyan.bootstrap.owner-password:}") String ownerPassword) {
        this.userMapper = userMapper;
        this.roleMapper = roleMapper;
        this.passwordEncoder = passwordEncoder;
        this.subjectDictService = subjectDictService;
        this.bankService = bankService;
        this.ownerPassword = ownerPassword;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        String configured = ownerPassword == null ? "" : ownerPassword.trim();
        List<SysUser> owners = userMapper.selectList(
                new LambdaQueryWrapper<SysUser>().eq(SysUser::getUsername, "owner").last("LIMIT 1"));
        List<SysRole> ownerRoles = roleMapper.selectList(
                new LambdaQueryWrapper<SysRole>().eq(SysRole::getCode, "OWNER").last("LIMIT 1"));
        SysRole ownerRole = ownerRoles.isEmpty() ? null : ownerRoles.get(0);

        if (!owners.isEmpty()) {
            SysUser owner = owners.get(0);
            if (ownerRole != null) roleMapper.addUserRole(owner.getId(), ownerRole.getId());
            if (!configured.isEmpty() && owner.getPasswordHash() != null
                    && !passwordEncoder.matches(configured, owner.getPasswordHash())) {
                log.warn("owner 账号已存在，KAOYAN_OWNER_PASSWORD 与库内密码不一致（不会自动修改已有密码）");
            }
            return;
        }
        if (configured.isEmpty()) {
            log.warn("未设置 KAOYAN_OWNER_PASSWORD，跳过 owner 账号初始化；普通用户仍可自助注册，管理员账号可稍后设置该变量重启创建");
            return;
        }
        if (ownerRole == null) {
            throw new IllegalStateException("系统缺少 OWNER 角色，请先导入 backend/src/main/resources/db/init/02-seed.sql");
        }
        try {
            RegistrationPolicy.validatePassword(configured);
        } catch (BizException e) {
            throw new IllegalStateException("KAOYAN_OWNER_PASSWORD 不符合密码规则：" + e.getMessage(), e);
        }

        SysUser owner = new SysUser();
        owner.setId("u_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        owner.setUsername("owner");
        owner.setPasswordHash(passwordEncoder.encode(configured));
        owner.setDisplayName("所有者");
        owner.setStatus("ACTIVE");
        owner.setMustChange(false);
        owner.setFailedCount(0);
        userMapper.insert(owner);
        roleMapper.addUserRole(owner.getId(), ownerRole.getId());
        subjectDictService.seedDefaultsForUser(owner.getId());
        try {
            bankService.getOrCreateWrongBank(owner.getId());
        } catch (Exception e) {
            log.warn("owner 错题库初始化失败（不影响账号登录）：{}", e.getMessage());
        }
        log.info("已根据 KAOYAN_OWNER_PASSWORD 初始化 owner 账号并绑定 OWNER 角色");
    }
}
