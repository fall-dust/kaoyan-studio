package com.kaoyan.studio.modules.paper;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.bank.BankService;
import com.kaoyan.studio.modules.bank.QuestionService;
import com.kaoyan.studio.modules.bank.entity.Bank;
import com.kaoyan.studio.modules.paper.entity.ViewDef;
import com.kaoyan.studio.modules.paper.entity.ViewGroup;
import com.kaoyan.studio.modules.paper.mapper.ViewDefMapper;
import com.kaoyan.studio.modules.paper.mapper.ViewGroupMapper;
import com.kaoyan.studio.security.OwnershipGuard;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.*;

/**
 * 视图服务（从 0 重设计）：
 * 1. 视图与题目/题库彻底解耦：视图内题目唯一来源是 studio_view_item（视图自有快照有序题单）。
 * 2. 「导入题库」只是把题库当前题目按顺序批量放入题单；之后题库增删调序不会自动改视图，只有显式「同步新增题」才追加。
 * 3. 不再有试卷实体与 paperId；满分 = 视图题单内各题有效满分（maxScoreOverride ?? question.maxScore）之和。
 */
@Service
public class ViewService {
    private final ViewDefMapper viewDefMapper;
    private final ViewGroupMapper viewGroupMapper;
    private final JdbcTemplate jdbc;
    private final OwnershipGuard guard;
    private final QuestionService questionService;
    private final BankService bankService;
    private final ObjectMapper objectMapper;

    public ViewService(ViewDefMapper viewDefMapper, ViewGroupMapper viewGroupMapper, JdbcTemplate jdbc, OwnershipGuard guard,
                       QuestionService questionService, BankService bankService, ObjectMapper objectMapper) {
        this.viewDefMapper = viewDefMapper;
        this.viewGroupMapper = viewGroupMapper;
        this.jdbc = jdbc;
        this.guard = guard;
        this.questionService = questionService;
        this.bankService = bankService;
        this.objectMapper = objectMapper;
    }

    public List<ViewDef> listViews(Long subsystemId) {
        LambdaQueryWrapper<ViewDef> qw = new LambdaQueryWrapper<>();
        qw.eq(ViewDef::getEnabled, true);
        if (subsystemId != null) qw.eq(ViewDef::getSubsystemId, subsystemId);
        qw.eq(ViewDef::getUid, CurrentUser.uidOrNull());
        qw.orderByAsc(ViewDef::getSortOrder).orderByAsc(ViewDef::getId);
        return viewDefMapper.selectList(qw);
    }

    public List<Map<String, Object>> listViewsRich(Long subsystemId) {
        LambdaQueryWrapper<ViewDef> qw = new LambdaQueryWrapper<>();
        if (subsystemId != null) qw.eq(ViewDef::getSubsystemId, subsystemId);
        qw.eq(ViewDef::getUid, CurrentUser.uidOrNull());
        qw.orderByAsc(ViewDef::getSortOrder).orderByAsc(ViewDef::getId);
        List<ViewDef> views = viewDefMapper.selectList(qw);
        Map<Long, Map<String, Object>> statMap = new HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT vi.view_id, COUNT(*) AS cnt, COALESCE(SUM(COALESCE(vi.max_score, q.max_score)),0) AS full_score " +
                        "FROM studio_view_item vi JOIN studio_question q ON q.id=vi.question_id GROUP BY vi.view_id")) {
            statMap.put(((Number) r.get("view_id")).longValue(), r);
        }
        // 菜单只是指向视图的快捷方式：汇总每个视图当前被多少菜单项引用（跨空间、可多处挂载）
        Map<String, List<Map<String, Object>>> menuRefsByTarget = new HashMap<>();
        String curUid = CurrentUser.uidOrNull() == null ? "" : CurrentUser.uidOrNull();
        for (Map<String, Object> m : jdbc.queryForList(
                "SELECT m.id, m.title, m.view_key, s.name AS subsystem_name FROM studio_menu_node m " +
                        "LEFT JOIN studio_subsystem s ON s.id=m.subsystem_id " +
                        "WHERE (m.scope_type='SYSTEM' OR m.uid=?) AND m.view_key IS NOT NULL AND m.view_key <> ''", curUid)) {
            String vk = String.valueOf(m.get("view_key"));
            menuRefsByTarget.computeIfAbsent(vk, k -> new ArrayList<>()).add(m);
        }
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
            m.put("groupId", v.getGroupId());
            m.put("config", cfgMap(v.getConfigJson()));
            m.put("configJson", cfgMap(v.getConfigJson()));
            m.put("enabled", v.getEnabled());
            m.put("sortOrder", v.getSortOrder());
            m.put("createdAt", v.getCreatedAt());
            m.put("updatedAt", v.getUpdatedAt());
            m.put("scopeType", v.getScopeType());
            m.put("uid", v.getUid());
            Map<String, Object> st = statMap.get(v.getId());
            m.put("questionCount", st != null ? ((Number) st.get("cnt")).intValue() : 0);
            m.put("fullScore", st != null ? st.get("full_score") : BigDecimal.ZERO);
            Map<Long, Map<String, Object>> refById = new LinkedHashMap<>();
            for (Map<String, Object> mr : menuRefsByTarget.getOrDefault(v.getViewKey(), List.of())) {
                refById.put(((Number) mr.get("id")).longValue(), mr);
            }
            for (Map<String, Object> mr : menuRefsByTarget.getOrDefault(String.valueOf(v.getId()), List.of())) {
                refById.putIfAbsent(((Number) mr.get("id")).longValue(), mr);
            }
            List<Map<String, Object>> refs = new ArrayList<>(refById.values());
            m.put("menuCount", refs.size());
            List<String> summary = new ArrayList<>();
            for (int i = 0; i < Math.min(refs.size(), 5); i++) {
                Map<String, Object> mr = refs.get(i);
                String sn = mr.get("subsystem_name") != null ? String.valueOf(mr.get("subsystem_name")) : "空间";
                summary.add(sn + " / " + mr.get("title"));
            }
            m.put("menuSummary", summary);
            out.add(m);
        }
        return out;
    }

    private Map<String, Object> cfgMap(Object cfg) {
        if (cfg instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) out.put(String.valueOf(e.getKey()), e.getValue());
            return out;
        }
        if (cfg != null) {
            try { return objectMapper.convertValue(cfg, Map.class); } catch (Exception ignored) {}
        }
        return new LinkedHashMap<>();
    }

    public void assertViewReadable(Long viewId) {
        guard.assertViewReadable(viewId);
    }

    public void assertViewWritable(Long viewId) {
        guard.assertViewWritable(viewId);
    }

    public ViewDef getByIdOrKey(Long id, String viewKey) {
        ViewDef v = null;
        if (id != null) v = viewDefMapper.selectById(id);
        else if (viewKey != null && !viewKey.isBlank()) v = viewDefMapper.selectOne(new LambdaQueryWrapper<ViewDef>().eq(ViewDef::getViewKey, viewKey));
        if (v == null) throw new BizException(404, "视图不存在");
        guard.assertViewReadable(v.getId());
        return v;
    }

    @Transactional
    public ViewDef saveView(ViewDef body) {
        if (body.getName() == null || body.getName().isBlank()) throw new BizException("视图名称不能为空");
        body.setName(body.getName().trim());
        // 所有视图统一为直接渲染题目的研习卷，不再区分组件工作台等其它视图类型。
        body.setRenderer("mounted");
        body.setKind("VIEW");
        Map<String, Object> cfg = cfgMap(body.getConfigJson());
        if ("page".equals(String.valueOf(cfg.get("purpose")))) cfg.remove("purpose");
        body.setConfigJson(cfg);
        if (body.getIcon() == null || body.getIcon().isBlank()) body.setIcon("Layers");

        if (body.getId() == null) {
            // 视图不做共享：一律为创建人本人私有视图
            body.setScopeType(OwnershipGuard.USER);
            body.setUid(CurrentUser.uid());
            if (body.getSubsystemId() == null) {
                List<Long> sids = jdbc.queryForList("SELECT id FROM studio_subsystem WHERE status='ACTIVE' ORDER BY sort_order, id LIMIT 1", Long.class);
                body.setSubsystemId(sids.isEmpty() ? null : sids.get(0));
            }
            assertOwnGroup(body.getGroupId());
            body.setViewKey(newViewKey());
            if (body.getEnabled() == null) body.setEnabled(true);
            if (body.getSortOrder() == null) {
                Integer maxS = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order),0) FROM studio_view_def WHERE scope_type=? AND uid<=>?", Integer.class, body.getScopeType(), body.getUid());
                body.setSortOrder((maxS == null ? 0 : maxS) + 10);
            }
            body.setCreatedBy(CurrentUser.uid());
            viewDefMapper.insert(body);
        } else {
            guard.assertViewWritable(body.getId());
            ViewDef cur = viewDefMapper.selectById(body.getId());
            body.setViewKey(cur.getViewKey());
            // 视图不做共享：强制本人私有，归属人沿用原 uid（为空时取当前登录人）
            body.setScopeType(OwnershipGuard.USER);
            body.setUid(cur.getUid() != null && !cur.getUid().isBlank() ? cur.getUid() : CurrentUser.uid());
            body.setSubsystemId(body.getSubsystemId() != null ? body.getSubsystemId() : cur.getSubsystemId());
            assertOwnGroup(body.getGroupId());
            if (body.getEnabled() == null) body.setEnabled(cur.getEnabled());
            if (body.getSortOrder() == null) body.setSortOrder(cur.getSortOrder());
            viewDefMapper.updateById(body);
            // updateById 忽略 null，移回「未分组」时需显式把 group_id 置 NULL
            jdbc.update("UPDATE studio_view_def SET group_id=? WHERE id=?", body.getGroupId(), body.getId());
        }        return viewDefMapper.selectById(body.getId());
    }

    private String newViewKey() {
        for (int i = 0; i < 20; i++) {
            String k = "view-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
            Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM studio_view_def WHERE view_key=?", Integer.class, k);
            if (c == null || c == 0) return k;
        }
        throw new BizException("生成视图内部标识失败，请重试");
    }

    /**
     * 显式「复制/另存为新视图」：创建全新的独立视图（新 id、新 viewKey、本人 USER 私有），
     * 复制题单快照（题目引用、顺序、自定义题号、满分覆盖）、来源库同步元数据与展示配置；
     * 不复制作答批次（新卷默认未作答走首刷），不复制菜单入口（挂到哪个菜单由用户决定）。
     */
    @Transactional
    public ViewDef copyView(Long viewId, String newName) {
        guard.assertViewReadable(viewId);
        ViewDef src = viewDefMapper.selectById(viewId);
        if (src == null) throw new BizException(404, "源视图不存在");

        ViewDef body = new ViewDef();
        body.setName(newName != null && !newName.trim().isEmpty() ? newName.trim() : src.getName() + "（副本）");
        body.setIcon(src.getIcon());
        body.setRenderer("mounted");
        body.setKind("VIEW");
        body.setSubsystemId(src.getSubsystemId());
        Map<String, Object> cfgCopy = new LinkedHashMap<>(cfgMap(src.getConfigJson()));
        if ("page".equals(String.valueOf(cfgCopy.get("purpose")))) cfgCopy.remove("purpose");
        body.setConfigJson(cfgCopy);
        body.setScopeType(OwnershipGuard.USER);
        body.setGroupId(src.getGroupId());
        body.setEnabled(true);
        ViewDef created = saveView(body);
        Long newId = created.getId();

        // 仅复制当前用户可读题目对应的题单行（公共 SYSTEM 题或本人 USER 题）
        Set<Long> readable = new LinkedHashSet<>(guard.filterReadableIds(resolveQuestionIds(viewId)));
        if (!readable.isEmpty()) {
            List<Object> args = new ArrayList<>();
            args.add(newId);
            args.add(viewId);
            StringBuilder marks = new StringBuilder();
            for (Long qid : readable) {
                if (marks.length() > 0) marks.append(",");
                marks.append("?");
                args.add(qid);
            }
            jdbc.update("INSERT INTO studio_view_item(view_id, question_id, sort_order, item_no, max_score, source_bank_id) " +
                            "SELECT ?, question_id, sort_order, item_no, max_score, source_bank_id FROM studio_view_item " +
                            "WHERE view_id=? AND question_id IN (" + marks + ") ORDER BY sort_order, question_id",
                    args.toArray());
        }
        jdbc.update("INSERT INTO studio_view_source(view_id, bank_id, sort_order) " +
                "SELECT ?, bank_id, sort_order FROM studio_view_source WHERE view_id=?", newId, viewId);
        return viewDefMapper.selectById(newId);
    }

    /** 视图当前有序题单 ID 列表：唯一来源 studio_view_item。 */
    public List<Long> resolveQuestionIds(Long viewId) {
        if (viewId == null) return List.of();
        return jdbc.queryForList("SELECT question_id FROM studio_view_item WHERE view_id=? ORDER BY sort_order, question_id", Long.class, viewId);
    }

    public List<Map<String, Object>> viewQuestions(Long viewId) {
        return questionService.listByIdsInOrder(resolveQuestionIds(viewId), true);
    }

    /** 视图题单条目（含顺序、自定义编号、满分覆盖、有效满分与题干摘要）。 */
    public List<Map<String, Object>> listItems(Long viewId) {
        guard.assertViewReadable(viewId);
        List<Map<String, Object>> rows = new java.util.ArrayList<>(jdbc.queryForList(
                "SELECT vi.view_id, vi.question_id, vi.sort_order, vi.item_no, vi.max_score AS override_score, vi.source_bank_id, " +
                        "q.qid, q.q_type, q.sub_no, q.chapter_name, q.book_name, q.max_score AS default_score, LEFT(q.stem_md, 220) AS stem_preview " +
                        "FROM studio_view_item vi JOIN studio_question q ON q.id=vi.question_id WHERE vi.view_id=? ORDER BY vi.sort_order, vi.question_id", viewId));
        java.util.Set<Long> readableQids = guard.filterReadableIds(rows.stream().map(r -> ((Number) r.get("question_id")).longValue()).toList());
        rows.removeIf(r -> !readableQids.contains(((Number) r.get("question_id")).longValue()));
        int seq = 1;
        for (Map<String, Object> r : rows) {
            BigDecimal eff = r.get("override_score") != null ? new BigDecimal(String.valueOf(r.get("override_score"))) : new BigDecimal(String.valueOf(r.get("default_score")));
            r.put("id", r.get("question_id"));
            r.put("questionId", r.get("question_id"));
            r.put("viewId", r.get("view_id"));
            r.put("sortOrder", r.get("sort_order"));
            r.put("itemNo", r.get("item_no"));
            r.put("qType", r.get("q_type"));
            r.put("subNo", r.get("sub_no"));
            r.put("chapterName", r.get("chapter_name"));
            r.put("bookName", r.get("book_name"));
            r.put("defaultScore", r.get("default_score"));
            r.put("maxScore", eff);
            r.put("sourceBankId", r.get("source_bank_id"));
            r.put("stemPreview", r.get("stem_preview"));
            r.put("seq", seq++);
            r.put("maxScoreOverride", r.get("override_score"));
            r.put("effectiveMaxScore", eff);
        }
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> r = rows.get(i);
            String custom = r.get("item_no") != null ? String.valueOf(r.get("item_no")).trim() : "";
            r.put("displayLabel", !custom.isEmpty() ? custom : String.valueOf(i + 1));
        }
        return rows;
    }

    @Transactional
    public Map<String, Object> addItems(Long viewId, List<Long> questionIds, Long sourceBankId) {
        guard.assertViewWritable(viewId);
        if (questionIds == null || questionIds.isEmpty()) return Map.of("added", 0, "skipped", 0);
        LinkedHashSet<Long> dedup = new LinkedHashSet<>(questionIds);
        guard.assertQuestionsReadable(new ArrayList<>(dedup));
        Set<Long> existing = new HashSet<>(resolveQuestionIds(viewId));
        Integer maxOrder = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order),0) FROM studio_view_item WHERE view_id=?", Integer.class, viewId);
        int order = maxOrder == null ? 0 : maxOrder;
        int added = 0;
        for (Long qid : dedup) {
            if (qid == null || existing.contains(qid)) continue;
            order += 10;
            jdbc.update("INSERT INTO studio_view_item(view_id, question_id, sort_order, source_bank_id) VALUES(?,?,?,?)", viewId, qid, order, sourceBankId);
            existing.add(qid);
            added++;
        }
        return Map.of("added", added, "skipped", dedup.size() - added, "total", existing.size());
    }

    /** 把若干普通题库当前成员按题库顺序快照追加进视图题单，并记录为来源库供显式同步。 */
    @Transactional
    public Map<String, Object> importBanks(Long viewId, List<Long> bankIds) {
        guard.assertViewWritable(viewId);
        if (bankIds == null || bankIds.isEmpty()) return Map.of("added", 0, "banks", 0);
        String uid = CurrentUser.uidOrNull();
        int addedTotal = 0;
        int order = 0;
        for (Long bid : new LinkedHashSet<>(bankIds)) {
            guard.assertBankReadable(bid);
            Bank b = bankService.getBank(bid);
            List<Long> members = bankService.resolveMemberIds(bid, uid);
            if (!members.isEmpty()) {
                Map<String, Object> r = addItems(viewId, members, bid);
                addedTotal += ((Number) r.get("added")).intValue();
            }
            order += 10;
            jdbc.update("INSERT INTO studio_view_source(view_id, bank_id, sort_order) VALUES(?,?,?) ON DUPLICATE KEY UPDATE sort_order=VALUES(sort_order)", viewId, bid, order);
        }
        return Map.of("added", addedTotal, "banks", bankIds.size());
    }

    /** 仅从当前视图题单移除条目；不删题目本体、不动题库成员、不删历史作答批次快照。 */
    @Transactional
    public int removeItems(Long viewId, List<Long> questionIds) {
        guard.assertViewWritable(viewId);
        if (questionIds == null || questionIds.isEmpty()) return 0;
        List<Object> args = new ArrayList<>();
        args.add(viewId);
        args.addAll(questionIds);
        return jdbc.update("DELETE FROM studio_view_item WHERE view_id=? AND question_id IN (" + placeholders(questionIds.size()) + ")", args.toArray());
    }

    @Transactional
    public void updateItemMeta(Long viewId, Long questionId, String itemNo, BigDecimal maxScoreOverride) {
        guard.assertViewWritable(viewId);
        if (maxScoreOverride != null && (maxScoreOverride.signum() < 0 || maxScoreOverride.compareTo(new BigDecimal("1000")) > 0)) {
            throw new BizException("题目满分覆盖值需在 0~1000 之间");
        }
        int n = jdbc.update("UPDATE studio_view_item SET item_no=?, max_score=? WHERE view_id=? AND question_id=?",
                itemNo != null && !itemNo.trim().isEmpty() ? itemNo.trim() : null, maxScoreOverride, viewId, questionId);
        if (n == 0) throw new BizException(404, "该题不在当前视图题单中");
    }

    /** 仅调整当前视图题单的顺序，绝不触碰底层题库 studio_bank_item。 */
    @Transactional
    public void reorderViewItems(Long viewId, List<Long> orderedIds) {
        guard.assertViewWritable(viewId);
        if (orderedIds == null || orderedIds.isEmpty()) return;
        List<Long> cur = resolveQuestionIds(viewId);
        Set<Long> allowed = new HashSet<>(cur);
        List<Long> subset = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (Long qid : orderedIds) if (allowed.contains(qid) && seen.add(qid)) subset.add(qid);
        Iterator<Long> it = subset.iterator();
        List<Long> finalOrder = new ArrayList<>();
        for (Long qid : cur) finalOrder.add(subset.size() == cur.size() ? qid : (it.hasNext() ? it.next() : qid));
        // 全量传入时按传入相对顺序严格重排
        if (subset.size() == cur.size()) finalOrder = subset;
        int order = 10;
        for (Long qid : finalOrder) {
            jdbc.update("UPDATE studio_view_item SET sort_order=? WHERE view_id=? AND question_id=?", order, viewId, qid);
            order += 10;
        }
    }

    /** 已导入过的来源库列表及其未同步新题数（仅用于「同步题库新增题」提示，不是动态题源）。 */
    public List<Map<String, Object>> sourceBanks(Long viewId) {
        guard.assertViewReadable(viewId);
        List<Map<String, Object>> src = jdbc.queryForList(
                "SELECT vs.bank_id, b.name, b.kind FROM studio_view_source vs JOIN studio_bank b ON b.id=vs.bank_id WHERE vs.view_id=? ORDER BY vs.sort_order, vs.bank_id", viewId);
        Set<Long> inView = new HashSet<>(resolveQuestionIds(viewId));
        String uid = CurrentUser.uidOrNull();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : src) {
            Long bid = ((Number) r.get("bank_id")).longValue();
            // 来源库被删除或当前用户已无访问权限时，跳过该来源的同步提示，不影响视图快照题单本身
            if (!isSourceBankReadableForSync(bid, uid)) continue;
            List<Long> members = bankService.resolveMemberIds(bid, uid);
            List<Long> freshIds = new ArrayList<>();
            for (Long qid : guard.filterReadableIds(members)) if (!inView.contains(qid)) freshIds.add(qid);
            int fresh = freshIds.size();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("bankId", bid);
            m.put("name", r.get("name"));
            m.put("kind", r.get("kind"));
            m.put("totalInBank", members.size());
            m.put("inViewCount", members.size() - fresh);
            m.put("newCount", fresh);
            out.add(m);
        }
        return out;
    }

    /** 来源库中尚未进入视图题单的新题（返回基础题面摘要供用户勾选追加）。 */
    public Map<String, Object> syncCandidates(Long viewId, List<Long> bankIds) {
        guard.assertViewReadable(viewId);
        List<Map<String, Object>> src = jdbc.queryForList(
                "SELECT vs.bank_id, b.name FROM studio_view_source vs JOIN studio_bank b ON b.id=vs.bank_id WHERE vs.view_id=? ORDER BY vs.sort_order, vs.bank_id", viewId);
        Set<Long> filterBanks = bankIds == null || bankIds.isEmpty() ? null : new HashSet<>(bankIds);
        Set<Long> inView = new HashSet<>(resolveQuestionIds(viewId));
        String uid = CurrentUser.uidOrNull();
        List<Map<String, Object>> groups = new ArrayList<>();
        int totalNew = 0;
        for (Map<String, Object> r : src) {
            Long bid = ((Number) r.get("bank_id")).longValue();
            if (filterBanks != null && !filterBanks.contains(bid)) continue;
            if (!isSourceBankReadableForSync(bid, uid)) continue;
            List<Long> members = bankService.resolveMemberIds(bid, uid);
            List<Long> freshIds = new ArrayList<>();
            for (Long qid : guard.filterReadableIds(members)) if (!inView.contains(qid)) freshIds.add(qid);
            if (freshIds.isEmpty()) continue;
            totalNew += freshIds.size();
            List<Map<String, Object>> preview = new ArrayList<>();
            int limit = Math.min(freshIds.size(), 30);
            for (int i = 0; i < limit; i++) {
                Map<String, Object> q = jdbc.queryForMap("SELECT id, qid, q_type AS qType, sub_no AS subNo, LEFT(stem_md, 120) AS stemPreview FROM studio_question WHERE id=?", freshIds.get(i));
                preview.add(q);
            }
            Map<String, Object> g = new LinkedHashMap<>();
            g.put("bankId", bid);
            g.put("bankName", r.get("name"));
            g.put("newCount", freshIds.size());
            g.put("questionIds", freshIds);
            g.put("preview", preview);
            groups.add(g);
        }
        return Map.of("totalNew", totalNew, "groups", groups);
    }

    /** 来源库同步资格：库仍存在且对当前用户可读（与 OwnershipGuard.assertBankReadable 的可见矩阵一致，但不抛异常中断整页）。 */
    private boolean isSourceBankReadableForSync(long bankId, String uid) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT scope_type, uid FROM studio_bank WHERE id=?", bankId);
        if (rows.isEmpty()) return false;
        Map<String, Object> b = rows.get(0);
        if (OwnershipGuard.SYSTEM.equals(String.valueOf(b.get("scope_type")))) return true;
        return uid != null && b.get("uid") != null && uid.equals(String.valueOf(b.get("uid")));
    }

    // ================= 视图展示分组（本人私有，仅收纳分组，不影响菜单挂载与作答） =================

    public List<ViewGroup> listViewGroups() {
        String uid = CurrentUser.uidOrNull();
        return viewGroupMapper.selectList(new LambdaQueryWrapper<ViewGroup>()
                .eq(ViewGroup::getUid, uid)
                .orderByAsc(ViewGroup::getSortOrder).orderByAsc(ViewGroup::getId));
    }

    @Transactional
    public ViewGroup saveViewGroup(ViewGroup body) {
        String uid = CurrentUser.uidOrNull();
        if (body.getId() == null) {
            if (body.getName() == null || body.getName().isBlank()) throw new BizException("分组名称不能为空");
            body.setName(body.getName().trim());
            body.setScopeType(OwnershipGuard.USER);
            body.setUid(uid);
            if (body.getColor() == null || body.getColor().isBlank()) body.setColor("#224d48");
            if (body.getCollapsed() == null) body.setCollapsed(false);
            if (body.getSortOrder() == null) {
                Integer maxS = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order),0) FROM studio_view_group WHERE uid=?", Integer.class, uid);
                body.setSortOrder((maxS == null ? 0 : maxS) + 10);
            }
            viewGroupMapper.insert(body);
            return body;
        }
        ViewGroup cur = viewGroupMapper.selectById(body.getId());
        if (cur == null || !Objects.equals(cur.getUid(), uid)) throw new BizException(404, "分组不存在");
        if (body.getName() != null && !body.getName().isBlank()) cur.setName(body.getName().trim());
        if (body.getColor() != null) cur.setColor(body.getColor());
        if (body.getCollapsed() != null) cur.setCollapsed(body.getCollapsed());
        if (body.getSortOrder() != null) cur.setSortOrder(body.getSortOrder());
        viewGroupMapper.updateById(cur);
        return cur;
    }

    private void assertOwnGroup(Long groupId) {
        if (groupId == null) return;
        Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_view_group WHERE id=? AND uid=?", Integer.class, groupId, CurrentUser.uidOrNull());
        if (cnt == null || cnt == 0) throw new BizException("所选分组不存在");
    }

    /** 视图分组调序 / 跨组移动：批量更新分组 sort_order 与视图 group_id、sort_order（组内排序与改组共用同一入口）。 */
    @Transactional
    public void reorderViewStructure(List<Map<String, Object>> groupItems, List<Map<String, Object>> viewItems) {
        String uid = CurrentUser.uidOrNull();
        if (groupItems != null) {
            for (Map<String, Object> g : groupItems) {
                if (g == null || g.get("id") == null) continue;
                long gid = Long.parseLong(String.valueOf(g.get("id")));
                int so = g.get("sortOrder") != null ? Integer.parseInt(String.valueOf(g.get("sortOrder"))) : 0;
                jdbc.update("UPDATE studio_view_group SET sort_order=? WHERE id=? AND uid=?", so, gid, uid);
            }
        }
        if (viewItems != null) {
            for (Map<String, Object> v : viewItems) {
                if (v == null || v.get("id") == null) continue;
                long vid = Long.parseLong(String.valueOf(v.get("id")));
                guard.assertViewWritable(vid);
                Long gid = v.get("groupId") != null ? Long.parseLong(String.valueOf(v.get("groupId"))) : null;
                assertOwnGroup(gid);
                int so = v.get("sortOrder") != null ? Integer.parseInt(String.valueOf(v.get("sortOrder"))) : 0;
                jdbc.update("UPDATE studio_view_def SET group_id=?, sort_order=? WHERE id=?", gid, so, vid);
            }
        }
    }
    public void reorderViews(List<Long> ids) {
        if (ids == null || ids.isEmpty()) return;
        int order = 10;
        for (Long id : ids) {
            guard.assertViewWritable(id);
            jdbc.update("UPDATE studio_view_def SET sort_order=? WHERE id=?", order, id);
            order += 10;
        }
    }

    public Map<String, Object> mountsOf(Long viewId) {
        ViewDef v = viewDefMapper.selectById(viewId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("view", v);
        m.put("items", listItems(viewId));
        m.put("sourceBanks", sourceBanks(viewId));
        return m;
    }

    public static List<Map<String, Object>> resolveViewRows(JdbcTemplate jdbc, String viewKey, Long viewId) {
        if (viewId != null) return jdbc.queryForList("SELECT * FROM studio_view_def WHERE id=?", viewId);
        if (viewKey != null && !viewKey.isBlank()) return jdbc.queryForList("SELECT * FROM studio_view_def WHERE view_key=? ORDER BY id LIMIT 1", viewKey);
        return List.of();
    }

    private String placeholders(int n) {
        return String.join(",", Collections.nCopies(n, "?"));
    }
}
