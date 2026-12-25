package com.kaoyan.studio.modules.paper;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.bank.BankService;
import com.kaoyan.studio.modules.bank.QuestionService;
import com.kaoyan.studio.modules.paper.entity.ViewDef;
import com.kaoyan.studio.modules.paper.mapper.ViewDefMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
public class ViewService {
    private final ViewDefMapper viewMapper;
    private final BankService bankService;
    private final QuestionService questionService;
    private final JdbcTemplate jdbc;

    public ViewService(ViewDefMapper viewMapper, BankService bankService, QuestionService questionService, JdbcTemplate jdbc) {
        this.viewMapper = viewMapper;
        this.bankService = bankService;
        this.questionService = questionService;
        this.jdbc = jdbc;
    }

    public List<ViewDef> listViews(Long subsystemId) {
        LambdaQueryWrapper<ViewDef> q = new LambdaQueryWrapper<>();
        if (subsystemId != null) q.eq(ViewDef::getSubsystemId, subsystemId);
        q.orderByAsc(ViewDef::getSortOrder, ViewDef::getId);
        return viewMapper.selectList(q);
    }

    public List<Map<String, Object>> listViewsRich(Long subsystemId) {
        List<ViewDef> views = listViews(subsystemId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (ViewDef v : views) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", v.getId());
            m.put("viewKey", v.getViewKey());
            m.put("name", v.getName());
            m.put("icon", v.getIcon());
            m.put("renderer", v.getRenderer());
            m.put("kind", v.getKind());
            m.put("subsystemId", v.getSubsystemId());
            m.put("paperId", v.getPaperId());
            m.put("config", v.getConfigJson());
            m.put("enabled", v.getEnabled());
            m.put("sortOrder", v.getSortOrder());
            m.put("questionCount", resolveQuestionIds(v.getId()).size());
            m.put("mountedBanks", jdbc.queryForObject("SELECT COUNT(*) FROM studio_view_bank WHERE view_id=?", Integer.class, v.getId()));
            out.add(m);
        }
        return out;
    }

    public ViewDef getByIdOrKey(Long id, String viewKey) {
        ViewDef v = id != null ? viewMapper.selectById(id) : viewMapper.selectOne(new LambdaQueryWrapper<ViewDef>().eq(ViewDef::getViewKey, viewKey));
        if (v == null) throw new BizException(404, "视图不存在");
        return v;
    }

    @Transactional
    public ViewDef saveView(ViewDef body) {
        if (body.getName() == null || body.getName().isBlank()) throw new BizException("视图名称不能为空");
        if (body.getViewKey() == null || body.getViewKey().isBlank()) body.setViewKey("view-" + UUID.randomUUID().toString().substring(0, 8));
        if (body.getRenderer() == null) body.setRenderer("mounted");
        if (body.getIcon() == null) body.setIcon("LayoutGrid");
        if (body.getEnabled() == null) body.setEnabled(true);
        if (body.getSortOrder() == null) body.setSortOrder(0);
        Long dup = viewMapper.selectCount(new LambdaQueryWrapper<ViewDef>().eq(ViewDef::getViewKey, body.getViewKey()).ne(body.getId() != null, ViewDef::getId, body.getId()));
        if (dup > 0) throw new BizException("视图标识 viewKey 已被占用：" + body.getViewKey());
        if (body.getId() == null) {
            body.setCreatedBy(CurrentUser.uidOrNull());
            viewMapper.insert(body);
        } else {
            viewMapper.updateById(body);
        }
        return body;
    }

    @Transactional
    public void mountBanks(Long viewId, List<Long> bankIds) {
        getByIdOrKey(viewId, null);
        if (bankIds == null) return;
        Integer max = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order),0) FROM studio_view_bank WHERE view_id=?", Integer.class, viewId);
        int order = max == null ? 0 : max;
        for (Long bid : new LinkedHashSet<>(bankIds)) {
            bankService.getBank(bid);
            Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM studio_view_bank WHERE view_id=? AND bank_id=?", Integer.class, viewId, bid);
            if (c != null && c > 0) continue;
            order += 10;
            jdbc.update("INSERT INTO studio_view_bank(view_id, bank_id, sort_order) VALUES(?,?,?)", viewId, bid, order);
        }
    }

    @Transactional
    public void mountQuestions(Long viewId, List<Long> questionIds) {
        getByIdOrKey(viewId, null);
        if (questionIds == null) return;
        Integer max = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order),0) FROM studio_view_question WHERE view_id=?", Integer.class, viewId);
        int order = max == null ? 0 : max;
        for (Long qid : new LinkedHashSet<>(questionIds)) {
            Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM studio_question WHERE id=?", Integer.class, qid);
            if (c == null || c == 0) throw new BizException("题目不存在：" + qid);
            Integer exist = jdbc.queryForObject("SELECT COUNT(*) FROM studio_view_question WHERE view_id=? AND question_id=?", Integer.class, viewId, qid);
            if (exist != null && exist > 0) continue;
            order += 10;
            jdbc.update("INSERT INTO studio_view_question(view_id, question_id, sort_order) VALUES(?,?,?)", viewId, qid, order);
        }
    }

    /** 视图统一取题出口：整库挂载成员（按挂载顺序）∪ 直挂题（去重保序）。不涉科目隔离。 */
    public List<Long> resolveQuestionIds(Long viewId) {
        String uid = CurrentUser.uidOrNull();
        List<Long> bankIds = jdbc.queryForList("SELECT bank_id FROM studio_view_bank WHERE view_id=? ORDER BY sort_order, bank_id", Long.class, viewId);
        List<Long> directIds = jdbc.queryForList("SELECT question_id FROM studio_view_question WHERE view_id=? ORDER BY sort_order, question_id", Long.class, viewId);
        LinkedHashSet<Long> merged = new LinkedHashSet<>();
        for (Long bid : bankIds) merged.addAll(bankService.resolveMemberIds(bid, uid));
        merged.addAll(directIds);
        return new ArrayList<>(merged);
    }

    public List<Map<String, Object>> viewQuestions(Long viewId) {
        return questionService.listByIdsInOrder(resolveQuestionIds(viewId), true);
    }

    public Map<String, Object> mountsOf(Long viewId) {
        ViewDef v = getByIdOrKey(viewId, null);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("view", v);
        m.put("banks", jdbc.queryForList("SELECT b.id, b.name, b.kind, b.color, vb.sort_order FROM studio_view_bank vb JOIN studio_bank b ON b.id=vb.bank_id WHERE vb.view_id=? ORDER BY vb.sort_order", viewId));
        List<Long> directIds = jdbc.queryForList("SELECT question_id FROM studio_view_question WHERE view_id=? ORDER BY sort_order", Long.class, viewId);
        m.put("questions", questionService.listByIdsInOrder(directIds, false));
        return m;
    }
}
