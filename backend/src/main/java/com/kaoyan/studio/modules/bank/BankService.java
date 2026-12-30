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
    private final PoolService poolService;

    public BankService(BankMapper bankMapper, BankGroupMapper groupMapper, BankItemMapper itemMapper,
                       JdbcTemplate jdbc, OwnershipGuard guard, PoolService poolService) {
        this.bankMapper = bankMapper;
        this.groupMapper = groupMapper;
        this.itemMapper = itemMapper;
        this.jdbc = jdbc;
        this.guard = guard;
        this.poolService = poolService;
    }

    /** 题库成员调序：只改本库 studio_bank_item，绝不触碰任何视图题单。 */
    @Transactional
    public void reorderMembers(Long bankId, List<Long> questionIds, Long viewId) {
        guard.assertBankWritable(bankId);
        if (questionIds == null || questionIds.isEmpty()) return;
        int order = 10;
        for (Long qid : new LinkedHashSet<>(questionIds)) {
            jdbc.update("UPDATE studio_bank_item SET sort_order=? WHERE bank_id=? AND question_id=?", order, bankId, qid);
            order += 10;
        }
    }

    /** 列出当前用户可见的普通题库：平台公共 SYSTEM 库 + 本人 USER 私有库（WRONG 错题壳已退役，错题在错题池，不属于题库容器）。 */
    public List<Map<String, Object>> listBanks() {
        String uid = CurrentUser.uidOrNull();
        LambdaQueryWrapper<Bank> q = new LambdaQueryWrapper<>();
        if (uid != null && !uid.isBlank()) {
            q.and(w -> w.eq(Bank::getScopeType, OwnershipGuard.SYSTEM)
                    .or(w2 -> w2.eq(Bank::getScopeType, OwnershipGuard.USER).eq(Bank::getUid, uid)));
        } else {
            q.eq(Bank::getScopeType, OwnershipGuard.SYSTEM);
        }
        q.ne(Bank::getKind, "WRONG");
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
            m.put("color", b.getColor());
            m.put("descr", b.getDescr());
            m.put("builtin", b.getBuiltin());
            m.put("sortOrder", b.getSortOrder());
            m.put("createdAt", b.getCreatedAt());
            m.put("updatedAt", b.getUpdatedAt());
            List<Long> memberIds = resolveMemberIds(b.getId(), uid);
            m.put("questionCount", memberIds.size());
            Map<String, Integer> subjectCounts = new LinkedHashMap<>();
            if (!memberIds.isEmpty()) {
                String in = String.join(",", java.util.Collections.nCopies(memberIds.size(), "?"));
                for (Map<String, Object> row : jdbc.queryForList(
                        "SELECT subject_code AS sc, COUNT(*) AS cnt FROM studio_question WHERE id IN (" + in + ") AND subject_code IS NOT NULL GROUP BY subject_code",
                        memberIds.toArray())) {
                    if (row.get("sc") != null) subjectCounts.put(String.valueOf(row.get("sc")), ((Number) row.get("cnt")).intValue());
                }
            }
            m.put("subjectCounts", subjectCounts);
            out.add(m);
        }
        return out;
    }

    /** 题库分类与组内题库拖拽调序/换分类：批量更新分组 sort_order、题库 group_id 与 sort_order（事务化，逐项校验写权限）。 */
    @Transactional
    public void reorderStructure(List<Map<String, Object>> groupItems, List<Map<String, Object>> bankItems) {
        if (groupItems != null) {
            for (Map<String, Object> g : groupItems) {
                if (g == null || g.get("id") == null) continue;
                long gid = Long.parseLong(String.valueOf(g.get("id")));
                guard.assertGroupWritable(gid);
                int so = g.get("sortOrder") != null ? Integer.parseInt(String.valueOf(g.get("sortOrder"))) : 0;
                jdbc.update("UPDATE studio_bank_group SET sort_order=? WHERE id=?", so, gid);
            }
        }
        if (bankItems != null) {
            for (Map<String, Object> b : bankItems) {
                if (b == null || b.get("id") == null) continue;
                long bid = Long.parseLong(String.valueOf(b.get("id")));
                guard.assertBankWritable(bid);
                Bank cur = getBank(bid);
                Long gid = b.get("groupId") == null || String.valueOf(b.get("groupId")).isBlank() ? null : Long.parseLong(String.valueOf(b.get("groupId")));
                if (gid != null) assertGroupForBank(gid, cur.getScopeType(), cur.getUid());
                int so = b.get("sortOrder") != null ? Integer.parseInt(String.valueOf(b.get("sortOrder"))) : 100;
                jdbc.update("UPDATE studio_bank SET group_id=?, sort_order=? WHERE id=?", gid, so, bid);
            }
        }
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

    /** 历史兼容保留：错题层已与普通题库容器解耦，列表、注册与启动流程均不再调用此方法建错题库壳。 */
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
            // 除自动错题库外所有题库一律是普通题库（试卷同名库也不例外），不再造 PAPER 特殊类
            kind = "CUSTOM";
            body.setKind(kind);
            boolean sys = guard.canManageSystem() && !OwnershipGuard.USER.equals(body.getScopeType());
            if (sys) {
                body.setScopeType(OwnershipGuard.SYSTEM);
                body.setUid(null);
                body.setBuiltin(false);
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
            body.setKind("WRONG".equals(cur.getKind()) ? "WRONG" : "CUSTOM");
            body.setScopeType(cur.getScopeType());
            body.setUid(cur.getUid());
            body.setBuiltin("WRONG".equals(cur.getKind()) && Boolean.TRUE.equals(cur.getBuiltin()));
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
        guard.assertQuestionsBankCompatible(bankId, questionIds);
        if (questionIds == null) return;
        // 一题一库：题目已属于其它题库时拒绝并入（同库已存在则幂等跳过）
        guard.assertQuestionsSingleBank(bankId, questionIds);
        String uid = CurrentUser.uidOrNull();
        Integer maxOrder = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order),0) FROM studio_bank_item WHERE bank_id=?", Integer.class, bankId);
        int order = maxOrder == null ? 0 : maxOrder;
        List<Long> added = new ArrayList<>();
        for (Long qid : new LinkedHashSet<>(questionIds)) {
            if (qid == null) continue;
            Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM studio_bank_item WHERE bank_id=? AND question_id=?", Integer.class, bankId, qid);
            if (exists != null && exists > 0) continue;
            order += 10;
            try {
                jdbc.update("INSERT INTO studio_bank_item(bank_id, question_id, sort_order, created_by) VALUES(?,?,?,?)", bankId, qid, order, uid);
            } catch (DuplicateKeyException e) {
                throw new BizException(409, "题目已属于题库，一题只能属于一个题库；请使用「移至题库」换库");
            }
            added.add(qid);
        }
        // 普通题库只维护 bank_item 成员关系，不再联动改错题池（即使历史残留 WRONG 壳也不联动）
    }

    /**
     * 一题一库：把题目归属替换为唯一的普通题库；targetBankId 为 null 表示移出到「未分库题目」。
     * 用于题目编辑弹窗的单选改库，保证原库归属被一并清除，不会出现一题挂多库。
     */
    @Transactional
    public void replaceMembership(Long questionId, Long targetBankId) {
        guard.assertQuestionsReadable(List.of(questionId));
        if (targetBankId == null) {
            jdbc.update("DELETE FROM studio_bank_item WHERE question_id=?", questionId);
            return;
        }
        guard.assertBankWritable(targetBankId);
        guard.assertQuestionsBankCompatible(targetBankId, List.of(questionId));
        List<Long> cur = jdbc.queryForList("SELECT bank_id FROM studio_bank_item WHERE question_id=?", Long.class, questionId);
        if (cur.size() == 1 && cur.get(0).longValue() == targetBankId.longValue()) return;
        jdbc.update("DELETE FROM studio_bank_item WHERE question_id=?", questionId);
        addMembers(targetBankId, List.of(questionId));
    }

    /** 虚拟入口：本人未归入任何普通题库的私有题（-1） */
    public static final long VIRTUAL_UNASSIGNED_ID = -1L;
    /** 虚拟入口：当前用户可读的全部题目（-2） */
    public static final long VIRTUAL_ALL_ID = -2L;

    /** 判断「是否还挂在普通题库」只看非 WRONG 库的 bank_item，与错题池在不在池完全无关。 */
    private static final String NOT_IN_NORMAL_BANK_SQL =
            "NOT EXISTS (SELECT 1 FROM studio_bank_item bi JOIN studio_bank b ON b.id=bi.bank_id " +
                    "WHERE bi.question_id=q.id AND b.kind<>'WRONG')";

    public List<Long> resolveMemberIds(Long bankId, String uid) {
        if (bankId == null) throw new BizException("请先选择题库");
        if (bankId == VIRTUAL_UNASSIGNED_ID || bankId == VIRTUAL_ALL_ID) {
            return resolveVirtualMemberIds(bankId, uid);
        }
        guard.assertBankReadable(bankId);
        Bank bank = getBank(bankId);
        String effUid = "WRONG".equals(bank.getKind()) ? bank.getUid() : uid;
        return resolveMemberIdsInternal(bankId, bank.getKind(), effUid);
    }

    private List<Long> resolveMemberIdsInternal(Long bankId, String kind, String uid) {
        if ("WRONG".equals(kind)) {
            // 错题总库唯一口径来自 PoolService（手动移出的题不在池内，且不会被 bank_item 残留拉回）
            if (uid == null || uid.isBlank()) return List.of();
            return poolService.activeQuestionIds(uid);
        }
        return jdbc.queryForList(
                "SELECT question_id FROM studio_bank_item WHERE bank_id=? ORDER BY sort_order, id", Long.class, bankId);
    }

    /**
     * 多个题库的交集成员：逐库调用 resolveMemberIds（每个库单独校验可读权限，并兼容错题总库的动态成员）。
     * 返回 null 表示未选择题库（不过滤）；空集合表示所选题库没有共同题目。
     */
    public Set<Long> resolveIntersectionMemberIds(List<Long> bankIds, String uid) {
        if (bankIds == null || bankIds.isEmpty()) return null;
        Set<Long> keep = null;
        for (Long bankId : new LinkedHashSet<>(bankIds)) {
            if (bankId == null) continue;
            Set<Long> members = new HashSet<>(resolveMemberIds(bankId, uid));
            if (keep == null) keep = members; else keep.retainAll(members);
            if (keep.isEmpty()) break;
        }
        return keep;
    }

    public boolean isWrongBank(Long bankId) {
        return "WRONG".equals(getBank(bankId).getKind());
    }

    public int countUnassignedPrivate(String uid) {
        if (uid == null || uid.isBlank()) return 0;
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM studio_question q WHERE q.scope_type='USER' AND q.uid=? AND " + NOT_IN_NORMAL_BANK_SQL,
                Integer.class, uid);
        return n == null ? 0 : n;
    }

    private List<Long> resolveVirtualMemberIds(long virtualId, String uid) {
        if (virtualId == VIRTUAL_UNASSIGNED_ID) {
            if (uid == null || uid.isBlank()) return List.of();
            return jdbc.queryForList(
                    "SELECT q.id FROM studio_question q WHERE q.scope_type='USER' AND q.uid=? AND " + NOT_IN_NORMAL_BANK_SQL +
                            " ORDER BY q.updated_at DESC, q.id DESC", Long.class, uid);
        }
        OwnershipGuard.SqlCondition rc = guard.readableQuestionsCondition("q");
        if (rc.matchesNothing()) return List.of();
        return jdbc.queryForList("SELECT q.id FROM studio_question q WHERE " + rc.sql() + " ORDER BY q.updated_at DESC, q.id DESC",
                Long.class, rc.args().toArray());
    }
}
