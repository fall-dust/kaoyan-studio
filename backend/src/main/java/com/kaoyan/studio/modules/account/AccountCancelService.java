package com.kaoyan.studio.modules.account;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.audit.AuditService;
import com.kaoyan.studio.modules.rbac.RbacService;
import com.kaoyan.studio.modules.setting.SystemSettingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.File;
import java.nio.file.Files;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 账号注销：自助申请（冷静期内可撤销）+ 到期彻底清理 + 管理员立即注销。
 *
 * <p>清理策略（见 README「账号注销」）：</p>
 * <ul>
 *   <li>本人私有数据（私有题、自建题库、视图、标签、笔记、收藏、错题、答题记录、学习流水、
 *       导出报告、AI 会话与密钥、每日一句、个人空间与菜单、档案、角色绑定等）逐表删除，不留残余。</li>
 *   <li>已发布的共享包不做物理删除：改为「撤回 + 归档 + 作者 uid 置墓碑」，保留包快照与资产，
 *       使其他用户已有的引入记录/本地副本不至于指向不存在的包；包因此从公共市场与「我的发布」消失。</li>
 *   <li>注销审计日志保留一条 user.purge 记录，明细含各表清理行数，便于事后追责。</li>
 * </ul>
 */
@Service
public class AccountCancelService {
    private static final Logger log = LoggerFactory.getLogger(AccountCancelService.class);

    /** 已注销作者的墓碑 uid：真实账号 id 都是 32 位十六进制，永不与之相等。 */
    public static final String TOMBSTONE_AUTHOR_UID = "u_deleted";

    private final JdbcTemplate jdbc;
    private final SystemSettingService settings;
    private final PasswordEncoder passwordEncoder;
    private final AuditService auditService;
    private final RbacService rbacService;

    @Value("${kaoyan.upload-dir:data/uploads}")
    private String uploadDir;

    public AccountCancelService(JdbcTemplate jdbc, SystemSettingService settings, PasswordEncoder passwordEncoder,
                                AuditService auditService, RbacService rbacService) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.passwordEncoder = passwordEncoder;
        this.auditService = auditService;
        this.rbacService = rbacService;
    }

    // ==================== 状态查询 ====================

    /** 本人（或管理员）查看注销进度：冷静期内 remainingSeconds>0，到期后 due=true。 */
    public Map<String, Object> statusOf(String uid) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, cancel_requested_at, cancel_effective_at FROM studio_sys_user WHERE id=?", uid);
        if (rows.isEmpty()) throw new BizException(404, "用户不存在");
        return statusView(rows.get(0));
    }

    private Map<String, Object> statusView(Map<String, Object> row) {
        LocalDateTime requestedAt = toLocal(row.get("cancel_requested_at"));
        LocalDateTime effectiveAt = toLocal(row.get("cancel_effective_at"));
        boolean requested = effectiveAt != null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("requested", requested);
        out.put("requestedAt", requestedAt);
        out.put("effectiveAt", effectiveAt);
        out.put("coolingDays", settings.cancelCoolingDays());
        out.put("due", requested && !effectiveAt.isAfter(LocalDateTime.now()));
        long remaining = requested ? Math.max(0, Duration.between(LocalDateTime.now(), effectiveAt).getSeconds()) : 0;
        out.put("remainingSeconds", remaining);
        out.put("remainingText", requested ? humanize(remaining) : "");
        return out;
    }

    private static String humanize(long seconds) {
        if (seconds <= 0) return "已到期";
        long days = seconds / 86400;
        long hours = (seconds % 86400) / 3600;
        long mins = (seconds % 3600) / 60;
        if (days > 0) return days + " 天 " + hours + " 小时";
        if (hours > 0) return hours + " 小时 " + mins + " 分";
        return Math.max(1, mins) + " 分钟";
    }

    // ==================== 自助申请 / 撤销 ====================

    /**
     * 自助申请注销：校验登录密码后写入冷静期截止时间。
     * 冷静期配置为 0 时立即执行彻底清理，返回 purged=true（前端应随即退出登录）。
     */
    public Map<String, Object> requestCancel(String uid, String rawPassword) {
        Map<String, Object> row = requireUserRow(uid);
        if (rawPassword == null || rawPassword.isBlank()) throw new BizException(400, "请输入登录密码以确认注销");
        String hash = String.valueOf(row.get("password_hash"));
        if (!passwordEncoder.matches(rawPassword, hash)) throw new BizException(400, "登录密码不正确");
        if (isOwner(row)) throw new BizException(403, "所有者账号不可自助注销，请先在「系统治理」中移交所有者角色");
        if (row.get("cancel_effective_at") != null) {
            return statusView(row);
        }

        int days = settings.cancelCoolingDays();
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime effectiveAt = now.plusDays(days);
        jdbc.update("UPDATE studio_sys_user SET cancel_requested_at=?, cancel_effective_at=?, updated_at=NOW(3) WHERE id=?",
                Timestamp.valueOf(now), Timestamp.valueOf(effectiveAt), uid);
        auditService.record("account.cancel.request", "user", uid,
                Map.of("coolingDays", days, "effectiveAt", effectiveAt.toString()));

        if (days <= 0) {
            Map<String, Object> purged = purgeUser(uid, "self", "冷静期配置为 0，申请即注销");
            purged.put("purged", true);
            return purged;
        }
        Map<String, Object> out = new LinkedHashMap<>(statusOf(uid));
        out.put("purged", false);
        return out;
    }

    /** 冷静期内撤销注销申请；未申请时返回当前状态（幂等）。 */
    public Map<String, Object> revokeCancel(String uid) {
        requireUserRow(uid);
        jdbc.update("UPDATE studio_sys_user SET cancel_requested_at=NULL, cancel_effective_at=NULL, updated_at=NOW(3) WHERE id=?",
                uid);
        auditService.record("account.cancel.revoke", "user", uid, null);
        return statusOf(uid);
    }

    // ==================== 彻底清理 ====================

    /**
     * 立即彻底清理一个账号（管理员强制注销 / 冷静期到期 / 申请即注销共用）。
     * 单个事务内按「先删叶子、再删主表」的顺序逐表删除，最后删除账号本身并写审计。
     */
    @Transactional
    public Map<String, Object> purgeUser(String uid, String trigger, String reason) {
        // 跨实例注销互斥：MySQL 连接级命名锁，抢不到锁说明另一节点/线程正在清理同一账号，返回 409。
        // 直接持有独立物理连接，RELEASE_LOCK 与 close 在同一连接上执行；锁释放早于外层事务提交时，
        // 数据库行锁与事务幂等删除仍会串行保护同一账号不被写坏。
        javax.sql.DataSource ds = jdbc.getDataSource();
        if (ds == null) return doPurgeUser(uid, trigger, reason); // 纯 mock 单测无数据源时直接执行
        String lockName = ("kaoyan:purge-user:" + uid);
        if (lockName.length() > 64) lockName = lockName.substring(0, 64);
        try (java.sql.Connection lockConn = ds.getConnection()) {
            boolean got = false;
            try (java.sql.PreparedStatement ps = lockConn.prepareStatement("SELECT GET_LOCK(?, 0)")) {
                ps.setString(1, lockName);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    got = rs.next() && rs.getInt(1) == 1;
                }
            }
            if (!got) throw new BizException(409, "该账号的注销清理正在其他实例执行，请稍后重试");
            try {
                return doPurgeUser(uid, trigger, reason);
            } finally {
                try (java.sql.PreparedStatement rel = lockConn.prepareStatement("SELECT RELEASE_LOCK(?)")) {
                    rel.setString(1, lockName);
                    rel.execute();
                } catch (Exception ignored) { }
            }
        } catch (BizException be) {
            throw be;
        } catch (java.sql.SQLException se) {
            throw new BizException(503, "注销互斥锁服务异常，请稍后重试");
        }
    }

    private Map<String, Object> doPurgeUser(String uid, String trigger, String reason) {
        Map<String, Object> row = requireUserRow(uid);
        String username = String.valueOf(row.get("username"));
        if (isOwner(row)) throw new BizException(403, "所有者账号受保护，不可注销");

        Map<String, Long> counts = new LinkedHashMap<>();
        List<String> files = new ArrayList<>();
        files.addAll(jdbc.queryForList(
                "SELECT rel_path FROM studio_sys_file WHERE uid=? AND rel_path IS NOT NULL", String.class, uid));
        files.addAll(jdbc.queryForList(
                "SELECT rel_path FROM studio_report_file WHERE uid=? AND rel_path IS NOT NULL", String.class, uid));

        // 1) 共享包：撤回 + 归档 + 作者墓碑（不删包与快照，避免其他用户的引入记录失效）
        long packs = jdbc.update("UPDATE studio_share_pack SET author_uid=?, status='WITHDRAWN', "
                        + "withdrawn_at=IFNULL(withdrawn_at, NOW(3)), archived_at=IFNULL(archived_at, NOW(3)) "
                        + "WHERE author_uid=?",
                TOMBSTONE_AUTHOR_UID, uid);
        if (packs > 0) counts.put("sharePackArchived", packs);

        // 2) 叶子表（先删引用方，再删题/库/笔记等被引用方，避免外键级联把统计吃掉）
        del(counts, "studio_answer_record", "uid=?", uid);
        del(counts, "studio_practice_attempt", "uid=?", uid);
        del(counts, "studio_drill_state_log", "uid=?", uid);
        del(counts, "studio_drill_state", "uid=?", uid);
        del(counts, "studio_wrong_pool_item", "uid=?", uid);
        del(counts, "studio_fav_item", "folder_id IN (SELECT id FROM studio_fav_folder WHERE uid=?)", uid);
        del(counts, "studio_note_question", "note_id IN (SELECT id FROM studio_note WHERE uid=?)", uid);
        del(counts, "studio_question_tag", "uid=?", uid);
        del(counts, "studio_question_user_meta", "uid=?", uid);
        del(counts, "studio_tutor_step", "run_id IN (SELECT id FROM studio_tutor_run WHERE uid=?)", uid);
        del(counts, "studio_tutor_doc", "uid=?", uid);
        del(counts, "studio_tutor_run", "uid=?", uid);
        del(counts, "studio_tutor_batch", "uid=?", uid);
        del(counts, "studio_share_pack_import_item", "import_id IN (SELECT id FROM studio_share_pack_import WHERE uid=?)", uid);
        del(counts, "studio_share_pack_import", "uid=?", uid);
        del(counts, "studio_view_item", "view_id IN (SELECT id FROM studio_view_def WHERE uid=?)", uid);
        del(counts, "studio_view_source", "view_id IN (SELECT id FROM studio_view_def WHERE uid=?)", uid);
        del(counts, "studio_bank_item", "bank_id IN (SELECT id FROM studio_bank WHERE uid=?)", uid);
        // V86（切片 2）：检索台账、向量派生存储、租约任务、outbox 与不可变版本同属本人私有派生数据，
        // 按依赖顺序先清子表再清文档，保证账号注销后 MySQL / 向量 / 引用 / 任务无残留
        del(counts, "studio_kb_retrieval_item", "retrieval_id IN (SELECT retrieval_id FROM studio_kb_retrieval WHERE uid=?)", uid);
        del(counts, "studio_kb_retrieval", "uid=?", uid);
        del(counts, "studio_kb_vector", "uid=? OR doc_id IN (SELECT id FROM studio_kb_document WHERE uid=?)", uid, uid);
        del(counts, "studio_kb_index_job", "doc_id IN (SELECT id FROM studio_kb_document WHERE uid=?)", uid);
        del(counts, "studio_kb_outbox", "uid=?", uid);
        del(counts, "studio_kb_document_revision", "doc_id IN (SELECT id FROM studio_kb_document WHERE uid=?)", uid);
        del(counts, "studio_kb_source", "uid=?", uid);
        del(counts, "studio_kb_chunk", "doc_id IN (SELECT id FROM studio_kb_document WHERE uid=?)", uid);
        del(counts, "studio_kb_document", "uid=?", uid);
        del(counts, "studio_kb_sync_job", "uid=?", uid);
        del(counts, "studio_kb_folder", "uid=?", uid);
        del(counts, "studio_ai_memory", "uid=?", uid);
        del(counts, "studio_ai_tool_log", "uid=?", uid);
        // V85（切片 1）：冻结意图与模型调用台账同属本人私有派生数据，注销时一并清理
        del(counts, "studio_ai_action_intent", "uid=?", uid);
        del(counts, "studio_ai_model_call_ledger", "uid=?", uid);
        // V87（切片 3）：持久化 AI 运行及其步骤/事件同属本人私有派生数据，按依赖顺序先清子表再清主表
        del(counts, "studio_ai_run_event", "run_id IN (SELECT id FROM studio_ai_run WHERE uid=?)", uid);
        del(counts, "studio_ai_run_step", "run_id IN (SELECT id FROM studio_ai_run WHERE uid=?)", uid);
        del(counts, "studio_ai_run", "uid=?", uid);
        // V88（切片 4）：学习状态/计划/判卷追踪/评测记录同属本人私有数据；计划项先子后父
        del(counts, "studio_ai_study_plan_item", "plan_id IN (SELECT id FROM studio_ai_study_plan WHERE uid=?)", uid);
        del(counts, "studio_ai_study_plan", "uid=?", uid);
        del(counts, "studio_ai_mastery_state", "uid=?", uid);
        del(counts, "studio_ai_grade_trace", "uid=?", uid);
        del(counts, "studio_ai_eval_run", "uid=?", uid);
        del(counts, "studio_question", "uid=?", uid);
        del(counts, "studio_bank", "uid=?", uid);
        del(counts, "studio_bank_group", "uid=?", uid);
        del(counts, "studio_view_def", "uid=?", uid);
        del(counts, "studio_view_group", "uid=?", uid);
        del(counts, "studio_tag", "uid=?", uid);
        del(counts, "studio_tag_category", "uid=?", uid);
        del(counts, "studio_study_session_item", "session_id IN (SELECT id FROM studio_study_session WHERE uid=?)", uid);
        del(counts, "studio_study_session", "uid=?", uid);
        del(counts, "studio_study_time_log", "uid=?", uid);
        del(counts, "studio_note", "uid=?", uid);
        del(counts, "studio_fav_folder", "uid=?", uid);
        del(counts, "studio_ai_chat_message", "session_id IN (SELECT id FROM studio_ai_chat_session WHERE uid=?)", uid);
        del(counts, "studio_ai_chat_session", "uid=?", uid);
        del(counts, "studio_ai_provider", "uid=?", uid);
        del(counts, "studio_prompt_personal_version", "personal_id IN (SELECT id FROM studio_prompt_personal WHERE uid=?)", uid);
        del(counts, "studio_prompt_personal", "uid=?", uid);
        del(counts, "studio_menu_node", "uid=?", uid);
        del(counts, "studio_subsystem", "uid=?", uid);
        del(counts, "studio_report_file", "uid=?", uid);
        del(counts, "studio_sys_file", "uid=?", uid);
        del(counts, "studio_bg_task_state", "uid=?", uid);
        del(counts, "studio_user_space_pref", "uid=?", uid);
        del(counts, "studio_user_subject", "uid=?", uid);
        del(counts, "studio_undo_batch", "uid=?", uid);
        del(counts, "studio_daily_draw", "uid=?", uid);
        del(counts, "studio_daily_line_feedback", "uid=?", uid);
        del(counts, "studio_daily_line", "uid=?", uid);
        del(counts, "studio_daily_category", "uid=?", uid);
        del(counts, "studio_daily_gen_job", "uid=? OR owner_uid=?", uid, uid);
        del(counts, "studio_daily_auto_check_job", "uid=? OR running_uid=?", uid, uid);
        del(counts, "studio_daily_user_pref", "uid=?", uid);
        del(counts, "studio_profile", "user_id=?", uid);
        // 3) 本人的操作日志：注销即清（最后再写一条 user.purge 作为唯一留存记录）
        del(counts, "studio_audit_log", "uid=? OR (target_type='user' AND target_id=?)", uid, uid);
        del(counts, "studio_sys_user_role", "user_id=?", uid);
        jdbc.update("DELETE FROM studio_sys_user WHERE id=?", uid);

        long total = counts.values().stream().mapToLong(Long::longValue).sum();
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("trigger", trigger);
        detail.put("username", username);
        detail.put("reason", reason);
        detail.put("deletedRows", total);
        detail.put("tables", counts);
        auditService.record("user.purge", "user", uid, detail);

        deleteFilesAfterCommit(files);
        kickAfterCommit(uid);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("purged", true);
        out.put("uid", uid);
        out.put("username", username);
        out.put("deletedRows", total);
        out.put("tables", counts);
        return out;
    }

    /** 到期清理：只处理已过冷静期且账号仍存在的记录，单个失败不影响其它账号。 */
    public int purgeDueUsers(int limit) {
        List<String> due = jdbc.queryForList(
                "SELECT id FROM studio_sys_user WHERE cancel_effective_at IS NOT NULL AND cancel_effective_at <= NOW(3) "
                        + "ORDER BY cancel_effective_at LIMIT ?", String.class, Math.max(1, limit));
        int done = 0;
        for (String uid : due) {
            try {
                purgeUser(uid, "scheduled", "冷静期到期自动注销");
                done++;
            } catch (Exception e) {
                log.warn("定时注销账号失败 uid={}: {}", uid, e.toString());
            }
        }
        return done;
    }

    /** 登录时的兜底：冷静期已过则先清理再拒绝登录。返回 true 表示账号已被注销。 */
    public boolean purgeIfDue(String uid) {
        try {
            Map<String, Object> status = statusOf(uid);
            if (!Boolean.TRUE.equals(status.get("due"))) return false;
            purgeUser(uid, "login", "冷静期到期，登录时清理");
            return true;
        } catch (Exception e) {
            log.warn("登录时清理到期注销账号失败 uid={}: {}", uid, e.toString());
            return false;
        }
    }

    // ==================== 内部工具 ====================

    private Map<String, Object> requireUserRow(String uid) {
        if (uid == null || uid.isBlank()) throw new BizException(401, "请先登录");
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, username, password_hash, status, cancel_requested_at, cancel_effective_at "
                        + "FROM studio_sys_user WHERE id=? FOR UPDATE", uid);
        if (rows.isEmpty()) throw new BizException(404, "用户不存在");
        return rows.get(0);
    }

    private boolean isOwner(Map<String, Object> row) {
        String username = String.valueOf(row.get("username"));
        if ("owner".equals(username)) return true;
        List<String> codes = jdbc.queryForList(
                "SELECT r.code FROM studio_sys_user_role ur JOIN studio_sys_role r ON r.id=ur.role_id WHERE ur.user_id=?",
                String.class, String.valueOf(row.get("id")));
        return codes.contains("OWNER");
    }

    private void del(Map<String, Long> counts, String table, String where, Object... args) {
        long n = jdbc.update("DELETE FROM " + table + " WHERE " + where, args);
        if (n > 0) counts.merge(table, n, Long::sum);
    }

    private static LocalDateTime toLocal(Object v) {
        if (v == null) return null;
        if (v instanceof LocalDateTime ldt) return ldt;
        if (v instanceof Timestamp ts) return ts.toLocalDateTime();
        return null;
    }

    /** 物理文件在事务提交后再删，避免回滚时数据还在而文件已丢。 */
    private void deleteFilesAfterCommit(List<String> relPaths) {
        List<String> distinct = relPaths.stream().filter(p -> p != null && !p.isBlank()).distinct().toList();
        if (distinct.isEmpty()) return;
        Runnable task = () -> {
            File root = new File(uploadDir).getAbsoluteFile();
            for (String rel : distinct) {
                try {
                    if (rel.contains("..") || rel.startsWith("/") || rel.startsWith("\\")) continue;
                    Files.deleteIfExists(new File(root, rel).toPath());
                } catch (Exception e) {
                    log.warn("注销清理文件失败 {}: {}", rel, e.toString());
                }
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { task.run(); }
            });
        } else {
            task.run();
        }
    }

    /** 账号行删除后立即失效其全部在线会话（提交后执行，失败也不影响注销结果）。 */
    private void kickAfterCommit(String uid) {
        Runnable task = () -> {
            try {
                rbacService.kickUser(uid);
            } catch (Exception e) {
                log.warn("注销后清理在线会话失败 uid={}: {}", uid, e.toString());
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { task.run(); }
            });
        } else {
            task.run();
        }
    }

    /** 供控制器区分「当前操作人是否就是被清理账号」。 */
    public String currentUidOrNull() {
        return CurrentUser.uidOrNull();
    }
}
