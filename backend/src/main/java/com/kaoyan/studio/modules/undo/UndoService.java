package com.kaoyan.studio.modules.undo;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.audit.AuditService;
import com.kaoyan.studio.modules.undo.entity.UndoBatch;
import com.kaoyan.studio.modules.undo.mapper.UndoBatchMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.*;

@Service
public class UndoService {
    private final UndoBatchMapper batchMapper;

    private final JdbcTemplate jdbc;
    private final SnapshotStore snapshots;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;

    public UndoService(UndoBatchMapper batchMapper, JdbcTemplate jdbc, SnapshotStore snapshots, AuditService auditService, ObjectMapper objectMapper) {
        this.batchMapper = batchMapper;
        this.jdbc = jdbc;
        this.snapshots = snapshots;
        this.auditService = auditService;
        this.objectMapper = objectMapper;
    }

    /** 预演：只查不改，计算真实影响范围并生成待确认批次 */
    @Transactional
    public Map<String, Object> preview(String actionType, Map<String, Object> payload) {
        Map<String, Object> impact = new LinkedHashMap<>();
        String summary;
        String warning;

        List<Long> ids = toLongList(payload.get("ids") != null ? payload.get("ids") : payload.get("bankIds") != null ? payload.get("bankIds") : payload.get("questionIds"));
        switch (actionType) {
            case "BANK_DELETE" -> {
                if (ids.isEmpty()) throw new BizException("请先选择要删除的题库");
                Long wrongCount = jdbc.queryForObject("SELECT COUNT(*) FROM studio_bank WHERE kind='WRONG' AND id IN (" + placeholders(ids.size()) + ")", Long.class, ids.toArray());
                if (wrongCount != null && wrongCount > 0) throw new BizException("全局错题库不可删除（错题库只有一个，可清空或调整成员）");
                Integer memberCount = jdbc.queryForObject("SELECT COUNT(*) FROM studio_bank_item WHERE bank_id IN (" + placeholders(ids.size()) + ")", Integer.class, ids.toArray());
                Integer viewCount = jdbc.queryForObject("SELECT COUNT(DISTINCT view_id) FROM studio_view_bank WHERE bank_id IN (" + placeholders(ids.size()) + ")", Integer.class, ids.toArray());
                impact.put("bankCount", ids.size());
                impact.put("memberCount", memberCount);
                impact.put("viewCount", viewCount);
                impact.put("questionCount", 0);
                summary = "删除 " + ids.size() + " 个题库";
                warning = "仅删除题库与归属关系，题目本体不会被删除。若题库正被视图整库挂载，相关挂载关系也会一并解除。";
            }
            case "BANK_ITEM_ADD" -> {
                Long bankId = requiredLong(payload, "bankId");
                List<Long> qids = toLongList(payload.get("questionIds"));
                if (qids.isEmpty()) throw new BizException("请先选择要加入的题目");
                impact.put("bankCount", 1);
                impact.put("questionCount", qids.size());
                impact.put("memberCount", qids.size());
                summary = "向题库「" + bankName(bankId) + "」加入 " + qids.size() + " 道题";
                warning = "以共享方式加入（原题库仍保留同一题目），可在 30 分钟内通过底部撤回移回。";
            }
            case "POOL_SET" -> {
                List<Long> qids = toLongList(payload.get("questionIds"));
                if (qids.isEmpty()) throw new BizException("请先选择题目");
                boolean targetIn = Boolean.parseBoolean(String.valueOf(payload.getOrDefault("inPool", true)));
                impact.put("questionCount", qids.size());
                impact.put("memberCount", qids.size());
                summary = (targetIn ? "将 " + qids.size() + " 道题加入错题库" : "把 " + qids.size() + " 道题移出错题库");
                warning = "只调整你的错题库成员状态，不删除题目本体与作答记录，可在底部一键撤回。";
            }
            case "BANK_ITEM_REMOVE" -> {
                Long bankId = requiredLong(payload, "bankId");
                List<Long> qids = toLongList(payload.get("questionIds"));
                if (qids.isEmpty()) throw new BizException("请先选择要移出的题目");
                String bankName = bankName(bankId);
                boolean isWrong = isWrongBank(bankId);
                Integer hit = jdbc.queryForObject("SELECT COUNT(*) FROM studio_bank_item WHERE bank_id = ? AND question_id IN (" + placeholders(qids.size()) + ")", Integer.class, joinArgs(bankId, qids));
                int metaAffected = 0;
                if (isWrong) {
                    List<Object> args = new ArrayList<>();
                    args.add(CurrentUser.uid());
                    args.addAll(qids);
                    Integer dyn = jdbc.queryForObject("SELECT COUNT(*) FROM studio_question_user_meta WHERE uid=? AND in_pool=1 AND pool_manual_out=0 AND question_id IN (" + placeholders(qids.size()) + ")", Integer.class, args.toArray());
                    metaAffected = dyn == null ? 0 : dyn;
                }
                impact.put("bankCount", 1);
                impact.put("questionCount", Math.max(hit == null ? 0 : hit, metaAffected));
                impact.put("memberCount", (hit == null ? 0 : hit) + metaAffected);
                summary = "从题库「" + bankName + "」移出 " + qids.size() + " 道题";
                warning = isWrong
                        ? "移出错题库会把对应错题标记为「手动移出」，不再计入全局错题库；后续可在错题管理中恢复。题目本体与首刷成绩保留。"
                        : "只解除题库与题目的挂载关系，不会删除题目本体，也不影响其他题库中的同一道题。";
            }
            case "BANK_MOVE" -> {
                Long targetBankId = requiredLong(payload, "targetBankId");
                List<Long> qids = toLongList(payload.get("questionIds"));
                if (qids.isEmpty()) throw new BizException("请先选择要移动的题目");
                impact.put("bankCount", 2);
                impact.put("questionCount", qids.size());
                summary = "将 " + qids.size() + " 道题跨库移动到「" + bankName(targetBankId) + "」";
                warning = "题目会先从当前库移出，再追加到目标库末尾；若需要保留在原库请改用「加入目标库」（复制）。";
            }
            case "QUESTION_DELETE" -> {
                List<Long> qids = toLongList(payload.get("questionIds"));
                if (qids.isEmpty()) throw new BizException("请先选择要删除的题目");
                Integer memberCount = countByIds("studio_bank_item", "question_id", qids);
                Integer viewCount = jdbc.queryForObject("SELECT COUNT(DISTINCT view_id) FROM studio_view_question WHERE question_id IN (" + placeholders(qids.size()) + ")", Integer.class, qids.toArray());
                Integer recordCount = countByIds("studio_answer_record", "question_id", qids);
                impact.put("questionCount", qids.size());
                impact.put("memberCount", memberCount);
                impact.put("viewCount", viewCount);
                impact.put("recordCount", recordCount);
                summary = "彻底删除 " + qids.size() + " 道题目本体";
                warning = "这是彻底删除：题目题干、解析、全部题库成员关系、视图直挂、AI 版本以及你的首刷作答档案都会一并删除。仅限确认弃用的题目使用，可在 30 分钟内完整撤回。";
            }
            case "MOUNT_REMOVE" -> {
                Long viewId = requiredLong(payload, "viewId");
                String viewName = jdbc.queryForObject("SELECT name FROM studio_view_def WHERE id=?", String.class, viewId);
                List<Long> bankIds = toLongList(payload.get("bankIds"));
                List<Long> qids = toLongList(payload.get("questionIds"));
                int cnt = 0;
                if (!bankIds.isEmpty()) cnt += countViewBank(viewId, bankIds);
                if (!qids.isEmpty()) cnt += countViewQuestion(viewId, qids);
                impact.put("bankCount", bankIds.size());
                impact.put("questionCount", qids.size());
                impact.put("memberCount", cnt);
                summary = "取消视图「" + viewName + "」的 " + (bankIds.size() + qids.size()) + " 项挂载";
                warning = "取消后该视图将实时减少对应来源题目（若某题同时被其他整库挂载覆盖，仍会保留在视图中）。";
            }
            case "GROUP_DELETE" -> {
                List<Long> gids = toLongList(payload.get("groupIds"));
                if (gids.isEmpty()) throw new BizException("请先选择要删除的分组");
                Integer bankCount = countByIds("studio_bank", "group_id", gids);
                impact.put("groupCount", gids.size());
                impact.put("bankCount", bankCount);
                summary = "删除 " + gids.size() + " 个题库展示分组";
                warning = "只解散左侧列表的收纳分组，组内题库会回到「未分组」区域，题库内容与成员完全不受影响。";
            }
            case "VIEW_DELETE" -> {
                List<Long> vids = toLongList(payload.get("ids") != null ? payload.get("ids") : payload.get("viewIds"));
                if (vids.isEmpty()) throw new BizException("请先选择要删除的视图");
                impact.put("viewCount", vids.size());
                summary = "删除 " + vids.size() + " 个动态视图及其挂载配置";
                warning = "会一并移除该视图在菜单中的挂载入口。题库与题目本体不受影响，可在 30 分钟内完整撤回。";
            }
            default -> throw new BizException("不支持的危险操作类型：" + actionType);
        }

        String batchCode = "ub-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        UndoBatch batch = new UndoBatch();
        batch.setBatchCode(batchCode);
        batch.setUid(CurrentUser.uidOrNull());
        batch.setActionType(actionType);
        batch.setStatus("PREVIEW");
        batch.setSummary(summary);
        Map<String, Object> pack = new LinkedHashMap<>();
        pack.put("impact", impact);
        pack.put("payload", payload);
        try {
            batch.setImpactJson(objectMapper.writeValueAsString(pack));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        batch.setExpiresAt(LocalDateTime.now().plusMinutes(30));
        batchMapper.insert(batch);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("batchCode", batchCode);
        res.put("summary", summary);
        res.put("warning", warning);
        res.put("impact", impact);
        res.put("expiresAt", batch.getExpiresAt());
        return res;
    }

    /** 非破坏性操作免弹窗确认：预演建批次后立即执行，生成可在底部一键撤回的批次 */
    @Transactional
    public Map<String, Object> executeDirect(String actionType, Map<String, Object> payload) {
        Map<String, Object> p = preview(actionType, payload);
        return execute(String.valueOf(p.get("batchCode")));
    }

    /** 执行危险动作：同事务内抓快照→执行变更→落盘快照 */
    @Transactional
    public Map<String, Object> execute(String batchCode) {
        UndoBatch batch = requireBatch(batchCode);
        if (!"PREVIEW".equals(batch.getStatus())) throw new BizException("该预演批次已执行或失效，请重新发起");
        if (batch.getExpiresAt() != null && batch.getExpiresAt().isBefore(LocalDateTime.now())) {
            throw new BizException("预演已超过 30 分钟有效期，请重新确认操作影响");
        }
        Map<String, Object> pack = snapshots.readJsonMap(batch.getImpactJson());
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) pack.get("payload");
        String actionType = batch.getActionType();

        Map<String, List<Map<String, Object>>> deleted = new LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> updatedBefore = new LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> inserted = new LinkedHashMap<>();
        String uid = CurrentUser.uid();

        switch (actionType) {
            case "BANK_DELETE" -> {
                List<Long> ids = toLongList(payload.get("ids") != null ? payload.get("ids") : payload.get("bankIds"));
                String in = inSql(ids);
                deleted.put("studio_view_bank", jdbc.queryForList("SELECT * FROM studio_view_bank WHERE bank_id IN " + in, ids.toArray()));
                deleted.put("studio_bank_item", jdbc.queryForList("SELECT * FROM studio_bank_item WHERE bank_id IN " + in, ids.toArray()));
                deleted.put("studio_bank", jdbc.queryForList("SELECT * FROM studio_bank WHERE id IN " + in, ids.toArray()));
                jdbc.update("DELETE FROM studio_view_bank WHERE bank_id IN " + in, ids.toArray());
                jdbc.update("DELETE FROM studio_bank_item WHERE bank_id IN " + in, ids.toArray());
                jdbc.update("DELETE FROM studio_bank WHERE id IN " + in, ids.toArray());
            }
            case "BANK_ITEM_ADD" -> {
                Long bankId = requiredLong(payload, "bankId");
                List<Long> qids = toLongList(payload.get("questionIds"));
                addToBank(bankId, qids, uid, updatedBefore, inserted);
            }
            case "POOL_SET" -> {
                List<Long> qids = toLongList(payload.get("questionIds"));
                boolean targetIn = Boolean.parseBoolean(String.valueOf(payload.getOrDefault("inPool", true)));
                String in = inSql(qids);
                List<Object> selectArgs = new ArrayList<>();
                selectArgs.add(uid);
                selectArgs.addAll(qids);
                List<Map<String, Object>> before = jdbc.queryForList("SELECT * FROM studio_question_user_meta WHERE uid=? AND question_id IN " + in, selectArgs.toArray());
                Set<Long> existed = new HashSet<>();
                for (Map<String, Object> r : before) existed.add(((Number) r.get("question_id")).longValue());
                snapshots.merge(updatedBefore, before, "studio_question_user_meta");
                for (Long qid : qids) {
                    if (existed.contains(qid)) {
                        jdbc.update("UPDATE studio_question_user_meta SET in_pool=?, pool_manual_out=?, updated_at=NOW(3) WHERE uid=? AND question_id=?", targetIn ? 1 : 0, targetIn ? 0 : 1, uid, qid);
                    } else {
                        jdbc.update("INSERT INTO studio_question_user_meta(uid, question_id, starred, in_pool, pool_manual_out, updated_at) VALUES(?,?,0,?,?,NOW(3))", uid, qid, targetIn ? 1 : 0, targetIn ? 0 : 1);
                    }
                }
                List<Map<String, Object>> allNow = jdbc.queryForList("SELECT * FROM studio_question_user_meta WHERE uid=? AND question_id IN " + in, selectArgs.toArray());
                for (Map<String, Object> r : allNow) {
                    Long qid = ((Number) r.get("question_id")).longValue();
                    if (!existed.contains(qid)) snapshots.merge(inserted, List.of(r), "studio_question_user_meta");
                }
            }
            case "BANK_ITEM_REMOVE" -> {
                Long bankId = requiredLong(payload, "bankId");
                List<Long> qids = toLongList(payload.get("questionIds"));
                applyRemoveMembers(bankId, qids, uid, deleted, updatedBefore);
            }
            case "BANK_MOVE" -> {
                Long targetBankId = requiredLong(payload, "targetBankId");
                List<Long> qids = toLongList(payload.get("questionIds"));
                // 从所有非目标试卷库移出（全局错题库不自动动，除非源库指定）
                Long sourceBankId = payload.get("sourceBankId") != null ? Long.valueOf(String.valueOf(payload.get("sourceBankId"))) : null;
                if (sourceBankId != null) {
                    applyRemoveMembers(sourceBankId, qids, uid, deleted, updatedBefore);
                } else {
                    List<Map<String, Object>> existing = jdbc.queryForList("SELECT * FROM studio_bank_item WHERE question_id IN (" + placeholders(qids.size()) + ") AND bank_id <> ?", append(qids, targetBankId).toArray());
                    Map<String, List<Map<String, Object>>> grouped = new LinkedHashMap<>();
                    for (Map<String, Object> r : existing) {
                        Long bid = ((Number) r.get("bank_id")).longValue();
                        grouped.computeIfAbsent("b" + bid, k -> new ArrayList<>()).add(r);
                    }
                    for (List<Map<String, Object>> rows : grouped.values()) {
                        Long bid = ((Number) rows.get(0).get("bank_id")).longValue();
                        List<Long> toRm = rows.stream().map(r -> ((Number) r.get("question_id")).longValue()).distinct().toList();
                        applyRemoveMembers(bid, toRm, uid, deleted, updatedBefore);
                    }
                }
                addToBank(targetBankId, qids, uid, updatedBefore, inserted);
            }
            case "QUESTION_DELETE" -> {
                List<Long> qids = toLongList(payload.get("questionIds"));
                String in = inSql(qids);
                String inArgs = qids.toArray().length > 0 ? "IN " + in : "";
                String[] childTables = {
                        "studio_bank_item", "studio_view_question", "studio_question_tag", "studio_question_user_meta",
                        "studio_ai_answer_version", "studio_answer_record", "studio_practice_attempt", "studio_drill_state"
                };
                for (String t : childTables) {
                    deleted.put(t, jdbc.queryForList("SELECT * FROM " + t + " WHERE question_id IN " + in, qids.toArray()));
                    jdbc.update("DELETE FROM " + t + " WHERE question_id IN " + in, qids.toArray());
                }
                deleted.put("studio_question", jdbc.queryForList("SELECT * FROM studio_question WHERE id IN " + in, qids.toArray()));
                jdbc.update("DELETE FROM studio_question WHERE id IN " + in, qids.toArray());
            }
            case "MOUNT_REMOVE" -> {
                Long viewId = requiredLong(payload, "viewId");
                List<Long> bankIds = toLongList(payload.get("bankIds"));
                List<Long> qids = toLongList(payload.get("questionIds"));
                if (!bankIds.isEmpty()) {
                    deleted.put("studio_view_bank", jdbc.queryForList("SELECT * FROM studio_view_bank WHERE view_id=? AND bank_id IN (" + placeholders(bankIds.size()) + ")", joinArgs(viewId, bankIds)));
                    jdbc.update("DELETE FROM studio_view_bank WHERE view_id=? AND bank_id IN (" + placeholders(bankIds.size()) + ")", joinArgs(viewId, bankIds));
                }
                if (!qids.isEmpty()) {
                    snapshots.merge(deleted, snapshots.queryRows("studio_view_question", "view_id=? AND question_id IN (" + placeholders(qids.size()) + ")", joinArgs(viewId, qids)), "studio_view_question");
                    jdbc.update("DELETE FROM studio_view_question WHERE view_id=? AND question_id IN (" + placeholders(qids.size()) + ")", joinArgs(viewId, qids));
                }
            }
            case "GROUP_DELETE" -> {
                List<Long> gids = toLongList(payload.get("groupIds"));
                String in = inSql(gids);
                updatedBefore.put("studio_bank", jdbc.queryForList("SELECT * FROM studio_bank WHERE group_id IN " + in, gids.toArray()));
                jdbc.update("UPDATE studio_bank SET group_id = NULL WHERE group_id IN " + in, gids.toArray());
                deleted.put("studio_bank_group", jdbc.queryForList("SELECT * FROM studio_bank_group WHERE id IN " + in, gids.toArray()));
                jdbc.update("DELETE FROM studio_bank_group WHERE id IN " + in, gids.toArray());
            }
            case "VIEW_DELETE" -> {
                List<Long> vids = toLongList(payload.get("ids") != null ? payload.get("ids") : payload.get("viewIds"));
                String in = inSql(vids);
                List<Map<String, Object>> views = jdbc.queryForList("SELECT * FROM studio_view_def WHERE id IN " + in, vids.toArray());
                deleted.put("studio_view_bank", jdbc.queryForList("SELECT * FROM studio_view_bank WHERE view_id IN " + in, vids.toArray()));
                deleted.put("studio_view_question", jdbc.queryForList("SELECT * FROM studio_view_question WHERE view_id IN " + in, vids.toArray()));
                for (Map<String, Object> v : views) {
                    String vk = String.valueOf(v.get("view_key"));
                    List<Map<String, Object>> menus = jdbc.queryForList("SELECT * FROM studio_menu_node WHERE view_key = ?", vk);
                    snapshots.merge(deleted, menus, "studio_menu_node");
                    if (!menus.isEmpty()) jdbc.update("DELETE FROM studio_menu_node WHERE view_key = ?", vk);
                }
                deleted.put("studio_view_def", views);
                jdbc.update("DELETE FROM studio_view_def WHERE id IN " + in, vids.toArray());
            }
            default -> throw new BizException("未知操作类型：" + actionType);
        }

        snapshots.writeSnapshot(batch.getId(), new SnapshotStore.Changes(deleted, updatedBefore, inserted));
        batch.setStatus("EXECUTED");
        batchMapper.updateById(batch);
        auditService.record("undo.execute", actionType, batchCode, Map.of("summary", batch.getSummary(), "counts", Map.of("deleted", countRows(deleted), "inserted", countRows(inserted), "updated", countRows(updatedBefore))));

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("batchCode", batchCode);
        res.put("summary", batch.getSummary());
        res.put("expiresAt", batch.getExpiresAt());
        res.put("secondsLeft", 1800);
        return res;
    }

    @Transactional
    public Map<String, Object> undo(String batchCode) {
        UndoBatch batch = requireBatch(batchCode);
        if ("UNDONE".equals(batch.getStatus())) throw new BizException("该操作已经撤回过了，无需重复撤回");
        if (!"EXECUTED".equals(batch.getStatus())) throw new BizException("该批次尚未执行，无需撤回");
        if (batch.getExpiresAt() != null && batch.getExpiresAt().isBefore(LocalDateTime.now())) {
            throw new BizException("已超过 30 分钟回撤时限，该批次已锁定");
        }
        snapshots.restore(batch.getSnapshotJson());
        batch.setStatus("UNDONE");
        batch.setUndoneAt(LocalDateTime.now());
        batchMapper.updateById(batch);
        auditService.record("undo.restore", batch.getActionType(), batchCode, Map.of("summary", batch.getSummary()));
        return Map.of("batchCode", batchCode, "restored", true, "summary", batch.getSummary());
    }

    public List<Map<String, Object>> activeBatches() {
        String uid = CurrentUser.uidOrNull();
        if (uid == null) return List.of();
        List<UndoBatch> rows = batchMapper.selectList(new LambdaQueryWrapper<UndoBatch>()
                .eq(UndoBatch::getUid, uid)
                .eq(UndoBatch::getStatus, "EXECUTED")
                .gt(UndoBatch::getExpiresAt, LocalDateTime.now())
                .orderByDesc(UndoBatch::getId)
                .last("LIMIT 10"));
        List<Map<String, Object>> out = new ArrayList<>();
        for (UndoBatch b : rows) {
            long sec = Math.max(0, java.time.Duration.between(LocalDateTime.now(), b.getExpiresAt()).getSeconds());
            out.add(Map.of("batchCode", b.getBatchCode(), "summary", b.getSummary(), "secondsLeft", sec, "createdAt", b.getCreatedAt()));
        }
        return out;
    }

    /** 撤下浮条展示（把 EXECUTED 标记为 UNDONE 状态之外不占用户浮条：将 expires_at 置为当前即到期隐藏，快照保留备查） */
    public void dismiss(String batchCode) {
        UndoBatch batch = requireBatch(batchCode);
        if ("EXECUTED".equals(batch.getStatus())) {
            jdbc.update("UPDATE studio_undo_batch SET expires_at = ? WHERE id = ?", LocalDateTime.now(), batch.getId());
        }
    }

    // ---------------- 内部工具 ----------------

    private void applyRemoveMembers(Long bankId, List<Long> qids, String uid,
                                    Map<String, List<Map<String, Object>>> deleted,
                                    Map<String, List<Map<String, Object>>> updatedBefore) {
        if (qids == null || qids.isEmpty()) return;
        List<Object> args = new ArrayList<>(Arrays.asList(joinArgs(bankId, qids)));
        String in = "(" + placeholders(qids.size()) + ")";
        List<Map<String, Object>> items = jdbc.queryForList("SELECT * FROM studio_bank_item WHERE bank_id = ? AND question_id IN " + in, args.toArray());
        snapshots.merge(deleted, items, "studio_bank_item");
        jdbc.update("DELETE FROM studio_bank_item WHERE bank_id = ? AND question_id IN " + in, args.toArray());

        if (isWrongBank(bankId)) {
            List<Object> metaArgs = new ArrayList<>();
            metaArgs.add(uid);
            metaArgs.addAll(qids);
            List<Map<String, Object>> metas = jdbc.queryForList("SELECT * FROM studio_question_user_meta WHERE uid = ? AND question_id IN " + in + " AND (in_pool = 1 OR pool_manual_out = 0)", metaArgs.toArray());
            // 已存在 meta 行的记修改前，未存在的插入 in_pool=1/pool_manual_out=1
            Map<Long, Boolean> existed = new HashMap<>();
            for (Map<String, Object> m : metas) existed.put(((Number) m.get("question_id")).longValue(), true);
            snapshots.merge(updatedBefore, metas, "studio_question_user_meta");
            for (Long qid : qids) {
                if (Boolean.TRUE.equals(existed.get(qid))) {
                    jdbc.update("UPDATE studio_question_user_meta SET pool_manual_out = 1, in_pool = 1 WHERE uid = ? AND question_id = ?", uid, qid);
                } else {
                    // 只对确实在错题池动态命中范围外的手动补入题做补行（无 meta 行的纯动态错题本来就有 meta；此处仅兜底）
                    List<Map<String, Object>> check = jdbc.queryForList("SELECT uid FROM studio_question_user_meta WHERE uid=? AND question_id=?", uid, qid);
                    if (check.isEmpty()) {
                        // 未加入过错题池的题不在 bank_item 被删时不强插 meta；若确为动态错题（没有meta不可能在池），跳过即可
                    }
                }
            }
        }
    }

    private void addToBank(Long targetBankId, List<Long> qids, String uid,
                           Map<String, List<Map<String, Object>>> updatedBefore,
                           Map<String, List<Map<String, Object>>> inserted) {
        Integer maxOrder = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order),0) FROM studio_bank_item WHERE bank_id=?", Integer.class, targetBankId);
        int order = maxOrder == null ? 0 : maxOrder;
        List<Long> newIds = new ArrayList<>();
        for (Long qid : qids) {
            Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM studio_bank_item WHERE bank_id=? AND question_id=?", Integer.class, targetBankId, qid);
            if (exists != null && exists > 0) continue;
            order += 10;
            jdbc.update("INSERT INTO studio_bank_item(bank_id, question_id, sort_order, created_by) VALUES(?,?,?,?)", targetBankId, qid, order, uid);
            Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            if (id != null) newIds.add(id);
        }
        if (!newIds.isEmpty()) {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_bank_item WHERE id IN (" + placeholders(newIds.size()) + ")", newIds.toArray());
            snapshots.merge(inserted, rows, "studio_bank_item");
        }
        if (isWrongBank(targetBankId)) {
            List<Object> args = new ArrayList<>();
            args.add(uid);
            args.addAll(qids);
            String in = "(" + placeholders(qids.size()) + ")";
            List<Map<String, Object>> oldMeta = jdbc.queryForList("SELECT * FROM studio_question_user_meta WHERE uid=? AND question_id IN " + in + " AND pool_manual_out=1", args.toArray());
            snapshots.merge(updatedBefore, oldMeta, "studio_question_user_meta");
            jdbc.update("UPDATE studio_question_user_meta SET pool_manual_out=0 WHERE uid=? AND question_id IN " + in, args.toArray());
        }
    }

    private UndoBatch requireBatch(String batchCode) {
        UndoBatch b = batchMapper.selectOne(new LambdaQueryWrapper<UndoBatch>().eq(UndoBatch::getBatchCode, batchCode), false);
        if (b == null) throw new BizException(404, "未找到该批次：" + batchCode);
        String uid = CurrentUser.uidOrNull();
        if (b.getUid() != null && uid != null && !b.getUid().equals(uid)) throw new BizException(403, "只能撤回本人发起的操作");
        return b;
    }

    private boolean isWrongBank(Long bankId) {
        String kind = jdbc.queryForObject("SELECT kind FROM studio_bank WHERE id=?", String.class, bankId);
        return "WRONG".equals(kind);
    }

    private String bankName(Long bankId) {
        List<String> r = jdbc.queryForList("SELECT name FROM studio_bank WHERE id=?", String.class, bankId);
        return r.isEmpty() ? String.valueOf(bankId) : r.get(0);
    }

    private int countByIds(String table, String col, List<Long> ids) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE " + col + " IN " + inSql(ids), Integer.class, ids.toArray());
        return n == null ? 0 : n;
    }

    private int countViewBank(Long viewId, List<Long> bankIds) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM studio_view_bank WHERE view_id=? AND bank_id IN (" + placeholders(bankIds.size()) + ")", Integer.class, joinArgs(viewId, bankIds));
        return n == null ? 0 : n;
    }

    private int countViewQuestion(Long viewId, List<Long> qids) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM studio_view_question WHERE view_id=? AND question_id IN (" + placeholders(qids.size()) + ")", Integer.class, joinArgs(viewId, qids));
        return n == null ? 0 : n;
    }

    private int countRows(Map<String, List<Map<String, Object>>> m) {
        return m.values().stream().mapToInt(List::size).sum();
    }

    private String placeholders(int n) {
        return String.join(",", Collections.nCopies(n, "?"));
    }

    private String inSql(List<Long> ids) {
        return "(" + placeholders(ids.size()) + ")";
    }

    private Object[] joinArgs(Object first, List<Long> rest) {
        List<Object> all = new ArrayList<>();
        all.add(first);
        all.addAll(rest);
        return all.toArray();
    }

    private List<Object> append(List<Long> base, Long extra) {
        List<Object> all = new ArrayList<>(base);
        all.add(extra);
        return all;
    }

    @SuppressWarnings("unchecked")
    public static List<Long> toLongList(Object obj) {
        if (!(obj instanceof Collection<?> col)) return List.of();
        List<Long> out = new ArrayList<>();
        for (Object o : col) out.add(Long.valueOf(String.valueOf(o)));
        return out;
    }

    private Long requiredLong(Map<String, Object> map, String key) {
        Object v = map.get(key);
        if (v == null) throw new BizException("缺少必要参数：" + key);
        return Long.valueOf(String.valueOf(v));
    }
}
