package com.kaoyan.studio.modules.bank;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.bank.entity.*;
import com.kaoyan.studio.modules.bank.mapper.*;
import com.kaoyan.studio.security.OwnershipGuard;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
public class BankService {
    private final BankMapper bankMapper;
    private final BankGroupMapper groupMapper;
    private final BankItemMapper itemMapper;
    private final JdbcTemplate jdbc;
    private final OwnershipGuard guard;

    public BankService(BankMapper bankMapper, BankGroupMapper groupMapper, BankItemMapper itemMapper,
                       JdbcTemplate jdbc, OwnershipGuard guard) {
        this.bankMapper = bankMapper;
        this.groupMapper = groupMapper;
        this.itemMapper = itemMapper;
        this.jdbc = jdbc;
        this.guard = guard;
    }

    /** 题库/卷内成员调序：按传入 questionIds 顺序重写 sort_order（仅作用于本库已有成员）。 */
    @Transactional
    public void reorderMembers(Long bankId, List<Long> questionIds, Long viewId) {
        guard.assertBankWritable(bankId);
        if (viewId != null) guard.assertViewWritable(viewId);
        if (questionIds == null || questionIds.isEmpty()) return;
        int order = 10;
        for (Long qid : new LinkedHashSet<>(questionIds)) {
            jdbc.update("UPDATE studio_bank_item SET sort_order=? WHERE bank_id=? AND question_id=?", order, bankId, qid);
            if (viewId != null) {
                jdbc.update("UPDATE studio_view_question SET sort_order=? WHERE view_id=? AND question_id=?", order, viewId, qid);
            }
            order += 10;
        }
    }

    /** 列出当前用户可见的题库：平台公共 SYSTEM 库 + 本人 USER 私有库；首次访问时懒创建本人私有错题总库。 */
    public List<Map<String, Object>> listBanks() {
        String uid = CurrentUser.uidOrNull();
        if (uid != null && !uid.isBlank()) {
            try { getOrCreateWrongBank(uid); } catch (Exception ignored) {}
        }
        LambdaQueryWrapper<Bank> q = new LambdaQueryWrapper<>();
        if (uid != null && !uid.isBlank()) {
            q.and(w -> w.eq(Bank::getScopeType, OwnershipGuard.SYSTEM)
                    .or(w2 -> w2.eq(Bank::getScopeType, OwnershipGuard.USER).eq(Bank::getUid, uid)));
        } else {
            q.eq(Bank::getScopeType, OwnershipGuard.SYSTEM);
        }
        q.orderByAsc(Bank::getSortOrder, Bank::getId);
        List<Bank> banks = bankMapper.selectList(q);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Bank b : banks) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", b.getId());
            m.put("code", b.getCode());
            m.put("name", b.getName());
            m.put("kind", b.getKind());
            m.put("scopeType", b.getScopeType());
            m.put("uid", b.getUid());
            m.put("groupId", b.getGroupId());
            m.put("paperId", b.getPaperId());
            m.put("color", b.getColor());
            m.put("descr", b.getDescr());
            m.put("builtin", b.getBuiltin());
            m.put("sortOrder", b.getSortOrder());
            m.put("questionCount", resolveMemberIds(b.getId(), uid).size());
            out.add(m);
        }
        return out;
    }

    public List<BankGroup> listGroups() {
        String uid = CurrentUser.uidOrNull();
        LambdaQueryWrapper<BankGroup> q = new LambdaQueryWrapper<>();
        if (uid != null && !uid.isBlank()) {
            q.and(w -> w.eq(BankGroup::getScopeType, OwnershipGuard.SYSTEM)
                    .or(w2 -> w2.eq(BankGroup::getScopeType, OwnershipGuard.USER).eq(BankGroup::getUid, uid)));
        } else {
            q.eq(BankGroup::getScopeType, OwnershipGuard.SYSTEM);
        }
        q.orderByAsc(BankGroup::getSortOrder, BankGroup::getId);
        return groupMapper.selectList(q);
    }

    public Bank getBank(long id) {
        Bank b = bankMapper.selectById(id);
        if (b == null) throw new BizException(404, "题库不存在：" + id);
        return b;
    }

    /** 每个用户名下有且仅有一个私有 WRONG 错题总库；按 uid 隔离，不复用他人或旧全局错题库。 */
    public Bank getOrCreateWrongBank(String uid) {
        synchronized (("wrong-bank-create:" + uid).intern()) {
            return getOrCreateWrongBankLocked(uid);
        }
    }

    private Bank getOrCreateWrongBankLocked(String uid) {
        List<Bank> found = bankMapper.selectList(new LambdaQueryWrapper<Bank>()
                .eq(Bank::getKind, "WRONG")
                .eq(Bank::getScopeType, OwnershipGuard.USER)
                .eq(Bank::getUid, uid)
                .orderByAsc(Bank::getId)
                .last("LIMIT 1"));
        if (!found.isEmpty()) return found.get(0);
        Bank b = new Bank();
        String uidPart = uid.replaceAll("[^a-zA-Z0-9]", "");
        b.setCode("wrong-" + uidPart.substring(0, Math.min(18, uidPart.length())) + "-" + UUID.randomUUID().toString().substring(0, 6));
        b.setName("错题库");
        b.setKind("WRONG");
        b.setScopeType(OwnershipGuard.USER);
        b.setUid(uid);
        b.setColor("#224D48");
        b.setDescr("我的错题总库（个人在池错题 ∪ 手动补入 − 排除）");
        b.setBuiltin(false);
        b.setSortOrder(0);
        try {
            bankMapper.insert(b);
            return b;
        } catch (DuplicateKeyException e) {
            List<Bank> again = bankMapper.selectList(new LambdaQueryWrapper<Bank>()
                    .eq(Bank::getKind, "WRONG").eq(Bank::getScopeType, OwnershipGuard.USER)
                    .eq(Bank::getUid, uid).last("LIMIT 1"));
            if (!again.isEmpty()) return again.get(0);
            throw e;
        }
    }

    @Transactional
    public Bank saveBank(Bank body, List<Long> initialQuestionIds) {
        if (body.getName() == null || body.getName().isBlank()) throw new BizException("题库名称不能为空");
        if (body.getId() == null) {
            String kind = body.getKind() != null ? body.getKind() : "CUSTOM";
            if ("WRONG".equals(kind)) throw new BizException("错题总库由系统自动生成，每个用户无需重复创建");
            body.setKind(kind);
            boolean sys = guard.canManageSystem() && !OwnershipGuard.USER.equals(body.getScopeType());
            if (sys) {
                body.setScopeType(OwnershipGuard.SYSTEM);
                body.setUid(null);
                if (body.getBuiltin() == null) body.setBuiltin("PAPER".equals(kind));
            } else {
                body.setScopeType(OwnershipGuard.USER);
                body.setUid(CurrentUser.uid());
                body.setBuiltin(false);
            }
            if (body.getGroupId() != null) {
                assertGroupForBank(body.getGroupId(), body.getScopeType(), body.getUid());
            }
            String code = body.getCode();
            if (code == null || code.isBlank() || bankMapper.selectCount(new LambdaQueryWrapper<Bank>().eq(Bank::getCode, code)) > 0) {
                code = "custom-" + UUID.randomUUID().toString().substring(0, 8);
            }
            body.setCode(code);
            if (body.getSortOrder() == null) body.setSortOrder(100);
            if (body.getColor() == null) body.setColor("#1f5c5a");
            bankMapper.insert(body);
            if (initialQuestionIds != null && !initialQuestionIds.isEmpty()) {
                addMembers(body.getId(), initialQuestionIds);
            }
        } else {
            guard.assertBankWritable(body.getId());
            Bank cur = getBank(body.getId());
            if (body.getGroupId() != null) assertGroupForBank(body.getGroupId(), cur.getScopeType(), cur.getUid());
            body.setCode(cur.getCode());
            body.setKind(cur.getKind());
            body.setScopeType(cur.getScopeType());
            body.setUid(cur.getUid());
            body.setBuiltin(cur.getBuiltin());
            body.setPaperId(cur.getPaperId());
            bankMapper.updateById(body);
        }
        return body;
    }

    private void assertGroupForBank(Long groupId, String bankScope, String bankUid) {
        Map<String, Object> g = guard.groupRow(groupId);
        String gScope = String.valueOf(g.get("scope_type"));
        if (OwnershipGuard.SYSTEM.equals(bankScope)) {
            if (!OwnershipGuard.SYSTEM.equals(gScope)) throw new BizException(403, "公共题库只能归入公共分组");
        } else {
            String uid = CurrentUser.uid();
            if (OwnershipGuard.USER.equals(gScope) && !Objects.equals(String.valueOf(g.get("uid")), uid)) {
                throw new BizException(403, "不能归入其他用户的私有分组");
            }
        }
    }

    @Transactional
    public BankGroup saveGroup(BankGroup group) {
        if (group.getName() == null || group.getName().isBlank()) throw new BizException("分组名称不能为空");
        if (group.getId() == null) {
            boolean sys = guard.canManageSystem() && OwnershipGuard.SYSTEM.equals(group.getScopeType());
            group.setScopeType(sys ? OwnershipGuard.SYSTEM : OwnershipGuard.USER);
            group.setUid(sys ? null : CurrentUser.uid());
            if (group.getSortOrder() == null) group.setSortOrder(0);
            if (group.getCollapsed() == null) group.setCollapsed(false);
            if (group.getColor() == null) group.setColor("#8c6d46");
            groupMapper.insert(group);
        } else {
            guard.assertGroupWritable(group.getId());
            BankGroup cur = groupMapper.selectById(group.getId());
            cur.setName(group.getName());
            if (group.getCollapsed() != null) cur.setCollapsed(group.getCollapsed());
            if (group.getColor() != null) cur.setColor(group.getColor());
            if (group.getSortOrder() != null) cur.setSortOrder(group.getSortOrder());
            groupMapper.updateById(cur);
            return cur;
        }
        return group;
    }

    @Transactional
    public void addMembers(Long bankId, List<Long> questionIds) {
        guard.assertBankWritable(bankId);
        guard.assertQuestionsReadable(questionIds);
        String uid = CurrentUser.uidOrNull();
        if (questionIds == null) return;
        Integer maxOrder = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order),0) FROM studio_bank_item WHERE bank_id=?", Integer.class, bankId);
        int order = maxOrder == null ? 0 : maxOrder;
        for (Long qid : new LinkedHashSet<>(questionIds)) {
            Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM studio_bank_item WHERE bank_id=? AND question_id=?", Integer.class, bankId, qid);
            if (exists != null && exists > 0) continue;
            order += 10;
            jdbc.update("INSERT INTO studio_bank_item(bank_id, question_id, sort_order, created_by) VALUES(?,?,?,?)", bankId, qid, order, uid);
            if (isWrongBank(bankId) && uid != null) {
                jdbc.update("UPDATE studio_question_user_meta SET pool_manual_out=0 WHERE uid=? AND question_id=?", uid, qid);
            }
        }
        syncPaperQCount(bankId);
    }

    /** 试卷同名库成员变化时同步 studio_paper.q_count，避免冗余列变脏（按同一归属配对，绝不跨用户覆盖）。 */
    public void syncPaperQCount(Long bankId) {
        if (bankId == null) return;
        jdbc.update("UPDATE studio_paper p SET q_count = (SELECT COUNT(*) FROM studio_bank_item bi WHERE bi.bank_id = ?) " +
                        "WHERE p.id = (SELECT b.paper_id FROM studio_bank b WHERE b.id = ? AND b.kind <> 'WRONG' AND b.paper_id IS NOT NULL) " +
                        "AND (p.scope_type = 'SYSTEM' OR (p.scope_type = 'USER' AND p.uid = (SELECT b2.uid FROM studio_bank b2 WHERE b2.id = ?)))",
                bankId, bankId, bankId);
    }

    public List<Long> resolveMemberIds(Long bankId, String uid) {
        guard.assertBankReadable(bankId);
        Bank bank = getBank(bankId);
        String effUid = "WRONG".equals(bank.getKind()) ? bank.getUid() : uid;
        return resolveMemberIdsInternal(bankId, bank.getKind(), effUid);
    }

    private List<Long> resolveMemberIdsInternal(Long bankId, String kind, String uid) {
        List<Long> manual = jdbc.queryForList(
                "SELECT question_id FROM studio_bank_item WHERE bank_id=? ORDER BY sort_order, id", Long.class, bankId);
        if (!"WRONG".equals(kind)) return manual;
        if (uid == null || uid.isBlank()) return manual;

        List<Long> dynamic = jdbc.queryForList(
                "SELECT question_id FROM studio_question_user_meta WHERE uid=? AND in_pool=1 AND (pool_manual_out=0 OR pool_manual_out IS NULL) ORDER BY question_id",
                Long.class, uid);
        List<Long> manualOut = jdbc.queryForList(
                "SELECT question_id FROM studio_question_user_meta WHERE uid=? AND pool_manual_out=1", Long.class, uid);
        Set<Long> excluded = new HashSet<>(manualOut);
        TreeSet<Long> union = new TreeSet<>();
        for (Long qid : dynamic) if (!excluded.contains(qid)) union.add(qid);
        for (Long qid : manual) if (!excluded.contains(qid)) union.add(qid);
        return new ArrayList<>(union);
    }

    public boolean isWrongBank(Long bankId) {
        return "WRONG".equals(getBank(bankId).getKind());
    }
}
