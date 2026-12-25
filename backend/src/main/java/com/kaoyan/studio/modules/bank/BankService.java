package com.kaoyan.studio.modules.bank;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.bank.entity.*;
import com.kaoyan.studio.modules.bank.mapper.*;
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

    public BankService(BankMapper bankMapper, BankGroupMapper groupMapper, BankItemMapper itemMapper, JdbcTemplate jdbc) {
        this.bankMapper = bankMapper;
        this.groupMapper = groupMapper;
        this.itemMapper = itemMapper;
        this.jdbc = jdbc;
    }

    public List<Map<String, Object>> listBanks() {
        String uid = CurrentUser.uidOrNull();
        List<Bank> banks = bankMapper.selectList(new LambdaQueryWrapper<Bank>().orderByAsc(Bank::getSortOrder, Bank::getId));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Bank b : banks) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", b.getId());
            m.put("code", b.getCode());
            m.put("name", b.getName());
            m.put("kind", b.getKind());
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
        return groupMapper.selectList(new LambdaQueryWrapper<BankGroup>().orderByAsc(BankGroup::getSortOrder, BankGroup::getId));
    }

    public Bank getBank(long id) {
        Bank b = bankMapper.selectById(id);
        if (b == null) throw new BizException(404, "题库不存在：" + id);
        return b;
    }

    @Transactional
    public Bank saveBank(Bank body, List<Long> initialQuestionIds) {
        if (body.getName() == null || body.getName().isBlank()) throw new BizException("题库名称不能为空");
        if (body.getKind() == null) body.setKind("CUSTOM");
        if ("WRONG".equals(body.getKind())) {
            Bank existingWrong = bankMapper.selectOne(new LambdaQueryWrapper<Bank>().eq(Bank::getKind, "WRONG").last("LIMIT 1"));
            if (existingWrong != null && !Objects.equals(existingWrong.getId(), body.getId())) {
                throw new BizException("全局错题库只能有一个（当前已有「" + existingWrong.getName() + "」），不能再新建第二个错题库");
            }
        }
        if (body.getSortOrder() == null) body.setSortOrder(100);
        if (body.getColor() == null) body.setColor("#1f5c5a");
        if (body.getId() == null) {
            body.setCode(body.getCode() != null ? body.getCode() : "custom-" + UUID.randomUUID().toString().substring(0, 8));
            bankMapper.insert(body);
            if (initialQuestionIds != null && !initialQuestionIds.isEmpty()) {
                addMembers(body.getId(), initialQuestionIds);
            }
        } else {
            bankMapper.updateById(body);
        }
        return body;
    }

    public BankGroup saveGroup(BankGroup group) {
        if (group.getName() == null || group.getName().isBlank()) throw new BizException("分组名称不能为空");
        if (group.getSortOrder() == null) group.setSortOrder(0);
        if (group.getCollapsed() == null) group.setCollapsed(false);
        if (group.getColor() == null) group.setColor("#8c6d46");
        groupMapper.insertOrUpdate(group);
        return group;
    }

    @Transactional
    public void addMembers(Long bankId, List<Long> questionIds) {
        String uid = CurrentUser.uidOrNull();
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
    }

    public List<Long> resolveMemberIds(Long bankId, String uid) {
        Bank bank = getBank(bankId);
        List<Long> manual = jdbc.queryForList(
                "SELECT question_id FROM studio_bank_item WHERE bank_id=? ORDER BY sort_order, id", Long.class, bankId);
        if (!"WRONG".equals(bank.getKind())) return manual;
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
