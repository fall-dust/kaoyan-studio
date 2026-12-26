package com.kaoyan.studio.modules.paper;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.bank.BankService;
import com.kaoyan.studio.modules.bank.QuestionService;
import com.kaoyan.studio.modules.paper.entity.ViewDef;
import com.kaoyan.studio.modules.paper.mapper.ViewDefMapper;
import com.kaoyan.studio.security.OwnershipGuard;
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
    private final OwnershipGuard guard;

    public ViewService(ViewDefMapper viewMapper, BankService bankService, QuestionService questionService,
                       JdbcTemplate jdbc, OwnershipGuard guard) {
        this.viewMapper = viewMapper;
        this.bankService = bankService;
        this.questionService = questionService;
        this.jdbc = jdbc;
        this.guard = guard;
    }

    /** 可见视图：平台公共 SYSTEM 视图 + 本人 USER 私有视图。 */
    public List<ViewDef> listViews(Long subsystemId) {
        String uid = CurrentUser.uidOrNull();
        LambdaQueryWrapper<ViewDef> q = new LambdaQueryWrapper<>();
        if (subsystemId != null) q.eq(ViewDef::getSubsystemId, subsystemId);
        if (uid != null && !uid.isBlank()) {
            q.and(w -> w.eq(ViewDef::getScopeType, OwnershipGuard.SYSTEM)
                    .or(w2 -> w2.eq(ViewDef::getScopeType, OwnershipGuard.USER).eq(ViewDef::getUid, uid)));
        } else {
            q.eq(ViewDef::getScopeType, OwnershipGuard.SYSTEM);
        }
        q.orderByAsc(ViewDef::getSortOrder, ViewDef::getId);
        return viewMapper.selectList(q);
    }

    public List<Map<String, Object>> listViewsRich(Long subsystemId) {
        String uid = CurrentUser.uidOrNull();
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
            m.put("scopeType", v.getScopeType());
            m.put("mine", OwnershipGuard.USER.equals(v.getScopeType()) && Objects.equals(uid, v.getUid()));
            m.put("questionCount", resolveQuestionIds(v.getId()).size());
            Integer mountedCnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_view_bank WHERE view_id=?", Integer.class, v.getId());
            m.put("mountedBanks", mountedCnt);
            m.put("mountedBankCount", mountedCnt == null ? 0 : mountedCnt);
            out.add(m);
        }
        return out;
    }

    private static final java.util.regex.Pattern LEGACY_YEAR_VIEW_KEY = java.util.regex.Pattern.compile("view-(408|math|eng|pol)-paper-((?:19|20)\\d{2})");

    /** 统一视图定位：优先数值主键 viewId 或纯数字 viewKey，其次 view_key；仅对旧书签残留的年份 slug 做一次性重定向兼容，内部绝不以年份作关联。 */
    public static List<Map<String, Object>> resolveViewRows(JdbcTemplate jdbc, String viewKey, Long viewId) {
        if (viewKey != null && !viewKey.isBlank()) {
            String k = viewKey.trim();
            if (k.matches("\\d+")) {
                return jdbc.queryForList("SELECT * FROM studio_view_def WHERE id=? LIMIT 1", Long.valueOf(k));
            }
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_view_def WHERE view_key=? LIMIT 1", k);
            if (!rows.isEmpty()) return rows;
            java.util.regex.Matcher m = LEGACY_YEAR_VIEW_KEY.matcher(k);
            if (m.matches()) {
                String cat = m.group(1).equalsIgnoreCase("math") ? "math" : m.group(1).toLowerCase(Locale.ROOT);
                if (!List.of("408", "math").contains(cat)) cat = "408";
                return jdbc.queryForList(
                        "SELECT v.* FROM studio_view_def v JOIN studio_paper p ON p.id=v.paper_id WHERE p.year=? AND p.category=? AND v.scope_type='SYSTEM' ORDER BY v.id LIMIT 1",
                        Integer.valueOf(m.group(2)), cat);
            }
            return rows;
        }
        if (viewId != null) return jdbc.queryForList("SELECT * FROM studio_view_def WHERE id=? LIMIT 1", viewId);
        return List.of();
    }

    public ViewDef getByIdOrKey(Long id, String viewKey) {
        ViewDef v;
        if (id != null) {
            v = viewMapper.selectById(id);
        } else if (viewKey != null && viewKey.matches("\\d+")) {
            v = viewMapper.selectById(Long.valueOf(viewKey));
        } else {
            v = viewMapper.selectOne(new LambdaQueryWrapper<ViewDef>().eq(ViewDef::getViewKey, viewKey));
            if (v == null && viewKey != null) {
                List<Map<String, Object>> rows = resolveViewRows(jdbc, viewKey, null);
                if (!rows.isEmpty()) v = viewMapper.selectById(((Number) rows.get(0).get("id")).longValue());
            }
        }
        if (v == null) throw new BizException(404, "视图不存在");
        return v;
    }

    public void assertViewReadable(long viewId) {
        guard.assertViewReadable(viewId);
    }

    @Transactional
    public ViewDef saveView(ViewDef body) {
        if (body.getName() == null || body.getName().isBlank()) throw new BizException("视图名称不能为空");
        if (body.getId() == null) {
            if (body.getViewKey() == null || body.getViewKey().isBlank()) body.setViewKey("view-" + UUID.randomUUID().toString().substring(0, 8));
            Long dup = viewMapper.selectCount(new LambdaQueryWrapper<ViewDef>().eq(ViewDef::getViewKey, body.getViewKey()));
            if (dup > 0) throw new BizException("视图标识 viewKey 已被占用：" + body.getViewKey());
            boolean sys = guard.canManageSystem() && OwnershipGuard.SYSTEM.equals(body.getScopeType());
            body.setScopeType(sys ? OwnershipGuard.SYSTEM : OwnershipGuard.USER);
            body.setUid(sys ? null : CurrentUser.uid());
            if (body.getRenderer() == null) body.setRenderer("mounted");
            if (body.getKind() == null) body.setKind("MOUNT");
            if (body.getIcon() == null) body.setIcon("LayoutGrid");
            if (body.getEnabled() == null) body.setEnabled(true);
            if (body.getSortOrder() == null) body.setSortOrder(0);
            body.setCreatedBy(CurrentUser.uidOrNull());
            viewMapper.insert(body);
            return body;
        }
        guard.assertViewWritable(body.getId());
        ViewDef cur = viewMapper.selectById(body.getId());
        if (cur == null) throw new BizException(404, "视图不存在");
        cur.setName(body.getName());
        if (body.getIcon() != null) cur.setIcon(body.getIcon());
        if (body.getRenderer() != null) cur.setRenderer(body.getRenderer());
        if (body.getKind() != null) cur.setKind(body.getKind());
        if (body.getSubsystemId() != null) cur.setSubsystemId(body.getSubsystemId());
        if (body.getPaperId() != null) cur.setPaperId(body.getPaperId());
        if (body.getConfigJson() != null) cur.setConfigJson(body.getConfigJson());
        if (body.getEnabled() != null) cur.setEnabled(body.getEnabled());
        if (body.getSortOrder() != null) cur.setSortOrder(body.getSortOrder());
        viewMapper.updateById(cur);
        return cur;
    }

    @Transactional
    public void mountBanks(Long viewId, List<Long> bankIds) {
        guard.assertViewWritable(viewId);
        ViewDef view = getByIdOrKey(viewId, null);
        if (bankIds == null) return;
        Integer max = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order),0) FROM studio_view_bank WHERE view_id=?", Integer.class, viewId);
        int order = max == null ? 0 : max;
        for (Long bid : new LinkedHashSet<>(bankIds)) {
            bankService.getBank(bid);
            guard.assertBankReadable(bid);
            Map<String, Object> bRow = jdbc.queryForMap("SELECT scope_type FROM studio_bank WHERE id=?", bid);
            // 公共 SYSTEM 视图只允许挂载公共 SYSTEM 库，避免把某个人的私有库挂进公共视图
            if (OwnershipGuard.SYSTEM.equals(view.getScopeType()) && !OwnershipGuard.SYSTEM.equals(String.valueOf(bRow.get("scope_type")))) {
                throw new BizException(403, "公共视图不能挂载用户私有题库");
            }
            Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM studio_view_bank WHERE view_id=? AND bank_id=?", Integer.class, viewId, bid);
            if (c != null && c > 0) continue;
            order += 10;
            jdbc.update("INSERT INTO studio_view_bank(view_id, bank_id, sort_order) VALUES(?,?,?)", viewId, bid, order);
        }
    }

    @Transactional
    public void mountQuestions(Long viewId, List<Long> questionIds) {
        guard.assertViewWritable(viewId);
        if (questionIds == null) return;
        Integer max = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order),0) FROM studio_view_question WHERE view_id=?", Integer.class, viewId);
        int order = max == null ? 0 : max;
        for (Long qid : new LinkedHashSet<>(questionIds)) {
            Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM studio_question WHERE id=?", Integer.class, qid);
            if (c == null || c == 0) throw new BizException("题目不存在：" + qid);
            guard.assertQuestionReadable(qid);
            Integer exist = jdbc.queryForObject("SELECT COUNT(*) FROM studio_view_question WHERE view_id=? AND question_id=?", Integer.class, viewId, qid);
            if (exist != null && exist > 0) continue;
            order += 10;
            jdbc.update("INSERT INTO studio_view_question(view_id, question_id, sort_order) VALUES(?,?,?)", viewId, qid, order);
        }
    }

    /** 视图统一取题出口：整库挂载成员（按挂载顺序）∪ 直挂题（去重保序）。含视图与底层题库双重可读校验。 */
    public List<Long> resolveQuestionIds(Long viewId) {
        guard.assertViewReadable(viewId);
        String uid = CurrentUser.uidOrNull();
        List<Long> bankIds = jdbc.queryForList("SELECT bank_id FROM studio_view_bank WHERE view_id=? ORDER BY sort_order, bank_id", Long.class, viewId);
        List<Long> directIds = jdbc.queryForList("SELECT question_id FROM studio_view_question WHERE view_id=? ORDER BY sort_order, question_id", Long.class, viewId);
        LinkedHashSet<Long> merged = new LinkedHashSet<>();
        for (Long bid : bankIds) {
            // 忽略已被删除或不属于当前用户的残留挂载行，避免系统/个人历史挂载越权报错
            Integer bankCnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_bank WHERE id=? AND (scope_type='SYSTEM' OR (scope_type='USER' AND uid=?))", Integer.class, bid, uid);
            if (bankCnt != null && bankCnt > 0) merged.addAll(bankService.resolveMemberIds(bid, uid));
        }
        merged.addAll(directIds);
        return new ArrayList<>(merged);
    }

    public List<Map<String, Object>> viewQuestions(Long viewId) {
        guard.assertViewReadable(viewId);
        return questionService.listByIdsInOrder(resolveQuestionIds(viewId), true);
    }

    public Map<String, Object> mountsOf(Long viewId) {
        guard.assertViewReadable(viewId);
        ViewDef v = getByIdOrKey(viewId, null);
        String uid = CurrentUser.uidOrNull();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("view", v);
        m.put("banks", jdbc.queryForList("SELECT b.id, b.name, b.kind, b.color, b.scope_type AS scopeType, vb.sort_order FROM studio_view_bank vb JOIN studio_bank b ON b.id=vb.bank_id WHERE vb.view_id=? AND (b.scope_type='SYSTEM' OR (b.scope_type='USER' AND b.uid=?)) ORDER BY vb.sort_order", viewId, uid));
        List<Long> directIds = jdbc.queryForList("SELECT question_id FROM studio_view_question WHERE view_id=? ORDER BY sort_order", Long.class, viewId);
        m.put("questions", questionService.listByIdsInOrder(directIds, false));
        return m;
    }
}
