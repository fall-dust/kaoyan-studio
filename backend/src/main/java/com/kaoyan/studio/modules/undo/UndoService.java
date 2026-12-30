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
import org.springframework.security.core.context.SecurityContextHolder;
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
    private final com.kaoyan.studio.security.OwnershipGuard guard;
    private final com.kaoyan.studio.modules.bank.PoolService poolService;

    public UndoService(UndoBatchMapper batchMapper, JdbcTemplate jdbc, SnapshotStore snapshots, AuditService auditService,
                       ObjectMapper objectMapper, com.kaoyan.studio.security.OwnershipGuard guard,
                       com.kaoyan.studio.modules.bank.PoolService poolService) {
        this.batchMapper = batchMapper;
        this.jdbc = jdbc;
        this.snapshots = snapshots;
        this.auditService = auditService;
        this.objectMapper = objectMapper;
        this.guard = guard;
        this.poolService = poolService;
    }

    /** 预演：只查不改，计算真实影响范围并生成待确认批次 */
    @Transactional
    public Map<String, Object> preview(String actionType, Map<String, Object> payload) {
        requirePermissionForAction(actionType, payload);
        Map<String, Object> impact = new LinkedHashMap<>();
        String summary;
        String warning;

        List<Long> ids = toLongList(payload.get("ids") != null ? payload.get("ids") : payload.get("bankIds") != null ? payload.get("bankIds") : payload.get("questionIds"));
        switch (actionType) {
            case "BANK_DELETE" -> {
                if (ids.isEmpty()) throw new BizException("请先选择要删除的题库");
                Long wrongCount = jdbc.queryForObject("SELECT COUNT(*) FROM studio_bank WHERE kind='WRONG' AND id IN (" + placeholders(ids.size()) + ")", Long.class, ids.toArray());
                if (wrongCount != null && wrongCount > 0) throw new BizException("错题库已锁定，不可删除（可在库内排除或移出错题池）");
                Integer memberCount = jdbc.queryForObject("SELECT COUNT(*) FROM studio_bank_item WHERE bank_id IN (" + placeholders(ids.size()) + ")", Integer.class, ids.toArray());
                Integer viewCount = jdbc.queryForObject("SELECT COUNT(DISTINCT view_id) FROM studio_view_source WHERE bank_id IN (" + placeholders(ids.size()) + ")", Integer.class, ids.toArray());
                boolean purge = Boolean.TRUE.equals(payload.get("purgeOrphanQuestions"));
                List<Long> orphanPrivateIds = bankOnlyPrivateQuestionIds(ids, CurrentUser.uidOrNull());
                List<Long> purgeNoteIds = purge ? noteIdsForDeletion(orphanPrivateIds, false) : List.of();
                impact.put("bankCount", ids.size());
                impact.put("memberCount", memberCount);
                impact.put("viewCount", viewCount);
                impact.put("questionCount", purge ? orphanPrivateIds.size() : 0);
                impact.put("noteCount", purgeNoteIds.size());
                if (!purge && !orphanPrivateIds.isEmpty()) impact.put("unassignedQuestionCount", orphanPrivateIds.size());
                List<String> delBankNames = jdbc.queryForList("SELECT name FROM studio_bank WHERE id IN (" + placeholders(ids.size()) + ")", String.class, ids.toArray());
                summary = "删除题库" + briefNames(delBankNames, 2);
                warning = "默认只删除题库容器与成员关系，题目本体不会被删除。视图已导入的快照题单完全保留，仅解除来源库同步记录（视图内该来源关联）。" +
                        (orphanPrivateIds.isEmpty()
                                ? ""
                                : purge
                                ? "已勾选连同孤儿题一并删除：其中 " + orphanPrivateIds.size() + " 道本人私有题在删库后将不再属于任何普通题库，会随库一并彻底删除（含其关联的 " + purgeNoteIds.size() + " 篇孤儿笔记）。仍挂在其它普通库的题不受影响。"
                                : "其中 " + orphanPrivateIds.size() + " 道本人私有题在删库后将不再属于任何普通题库，会保留在题库管理左侧的「未分库题目」中（题目与关联笔记均保留）；如需连题删除可勾选下方选项。") +
                        "可在 30 分钟内点击右上角顶栏的「撤回」图标整体恢复。";
            }
            case "BANK_ITEM_ADD" -> {
                Long bankId = requiredLong(payload, "bankId");
                List<Long> qids = toLongList(payload.get("questionIds"));
                if (qids.isEmpty()) throw new BizException("请先选择要加入的题目");
                impact.put("bankCount", 1);
                impact.put("questionCount", qids.size());
                impact.put("memberCount", qids.size());
                String addBrief = briefQuestions(qids, 2, 14);
                summary = "向题库「" + bankName(bankId) + "」加入 " + qids.size() + " 道题" + (addBrief.isEmpty() ? "" : "：" + addBrief);
                warning = "一题只能属于一个普通题库：仅「未分库」题目可直接加入；已属于其它题库的题请改用「移至题库」。可在 30 分钟内点击右上角顶栏的「撤回」图标还原。";
            }
            case "POOL_SET" -> {
                List<Long> qids = toLongList(payload.get("questionIds"));
                if (qids.isEmpty()) throw new BizException("请先选择题目");
                boolean targetIn = Boolean.parseBoolean(String.valueOf(payload.getOrDefault("inPool", true)));
                impact.put("questionCount", qids.size());
                impact.put("memberCount", qids.size());
                String poolBrief = briefQuestions(qids, 2, 14);
                summary = (targetIn ? "将 " + qids.size() + " 道题加入错题池" : "把 " + qids.size() + " 道题移出错题池") + (poolBrief.isEmpty() ? "" : "：" + poolBrief);
                warning = "只调整你的错题池状态（属于个人作答状态，不是题库归属），不删除题目本体与作答记录，可点击右上角顶栏的「撤回」图标一键还原。";
            }
            case "BANK_ITEM_REMOVE" -> {
                Long bankId = requiredLong(payload, "bankId");
                List<Long> qids = toLongList(payload.get("questionIds"));
                if (qids.isEmpty()) throw new BizException("请先选择要移出的题目");
                String bankName = bankName(bankId);
                boolean isWrong = isWrongBank(bankId);
                List<Long> willUnassign = isWrong ? List.of() : bankItemRemoveOnlyPrivateIds(bankId, qids, CurrentUser.uidOrNull());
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
                String rmBrief = briefQuestions(qids, 2, 14);
                summary = "从题库「" + bankName + "」移出 " + qids.size() + " 道题" + (rmBrief.isEmpty() ? "" : "：" + rmBrief);
                warning = isWrong
                        ? "移出错题库会把对应错题标记为「手动移出」，不再计入错题池；后续可在错题页恢复。题目本体与首刷成绩保留。"
                        : "只解除当前题库与题目的归属关系（一题只属于一个普通题库），不会删除题目本体与关联笔记；题目进入「未分库题目」。" +
                        (willUnassign.isEmpty() ? "" : "其中 " + willUnassign.size() + " 道私有题在移出后将不属于任何普通题库，会保留在左侧「未分库题目」中。");
            }
            case "BANK_MOVE" -> {
                Long targetBankId = requiredLong(payload, "targetBankId");
                List<Long> qids = toLongList(payload.get("questionIds"));
                if (qids.isEmpty()) throw new BizException("请先选择要移动的题目");
                impact.put("bankCount", 2);
                impact.put("questionCount", qids.size());
                String mvBrief = briefQuestions(qids, 2, 14);
                summary = "将 " + qids.size() + " 道题跨库移动到「" + bankName(targetBankId) + "」" + (mvBrief.isEmpty() ? "" : "：" + mvBrief);
                warning = "题目会先从原题库移出，再追加到目标题库末尾（一题只能属于一个题库，换库不保留原库归属）；可在 30 分钟内撤回。";
            }
            case "QUESTION_DELETE" -> {
                List<Long> qids = toLongList(payload.get("questionIds"));
                if (qids.isEmpty()) throw new BizException("请先选择要删除的题目");
                Integer memberCount = countByIds("studio_bank_item", "question_id", qids);
                Integer viewCount = jdbc.queryForObject("SELECT COUNT(DISTINCT view_id) FROM studio_view_item WHERE question_id IN (" + placeholders(qids.size()) + ")", Integer.class, qids.toArray());
                Integer recordCount = countByIds("studio_answer_record", "question_id", qids);
                boolean alsoSharedNotes = Boolean.TRUE.equals(payload.get("alsoDeleteSharedNotes"));
                List<Long> orphanNoteIds = orphanNoteIdsAfterDeletingQuestions(qids);
                int relatedNoteTotal = allRelatedNoteIds(qids).size();
                List<Long> deleteNoteIds = alsoSharedNotes ? allRelatedNoteIds(qids) : orphanNoteIds;
                int retainedSharedNoteCount = relatedNoteTotal - deleteNoteIds.size();
                Integer timeLogCount = countByIds("studio_study_time_log", "question_id", qids);
                impact.put("questionCount", qids.size());
                impact.put("memberCount", memberCount);
                impact.put("viewCount", viewCount);
                impact.put("recordCount", recordCount);
                impact.put("noteCount", deleteNoteIds.size());
                if (retainedSharedNoteCount > 0) impact.put("retainedSharedNoteCount", retainedSharedNoteCount);
                impact.put("timeLogCount", timeLogCount);
                String qDelBrief = briefQuestions(qids, 2, 18);
                summary = "彻底删除 " + qids.size() + " 道题目" + (qDelBrief.isEmpty() ? "本体" : "：" + qDelBrief);
                warning = "这是彻底删除：题目题干、解析、题库/视图成员关系、收藏归夹、错题池状态与笔记关联、AI 精讲版本/运行/步骤、引入映射及最近判分摘要都会一并删除；未封存批次会移出该题并调整汇总，已封存批次的自包含快照保留。"
                        + (deleteNoteIds.isEmpty()
                        ? ""
                        : "其中 " + deleteNoteIds.size() + " 篇笔记会连同正文一并删除（进快照可撤回）。")
                        + (retainedSharedNoteCount == 0
                        ? ""
                        : "另有 " + retainedSharedNoteCount + " 篇笔记还关联其它未删题目，将保留正文、仅摘除本题关联（如需连同这些相关笔记一并删除，请勾选下方选项）。")
                        + (timeLogCount == null || timeLogCount == 0
                        ? ""
                        : "另有 " + timeLogCount + " 条学习时长记录会解除与这些题目的关联，时长本身保留、仍计入学习总时长。")
                        + "可在 30 分钟内完整撤回（包括上述关联、笔记正文、时长记录的原题关联与未封存批次汇总）。";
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
                summary = "调整视图「" + viewName + "」的题单/来源（" + bankIds.size() + " 个来源库关联、" + qids.size() + " 道快照题）";
                warning = "按所选移出视图题单中的对应快照题或解除来源库同步记录，不删除题目本体，也不影响题库成员。";
            }
            case "GROUP_DELETE" -> {
                List<Long> gids = toLongList(payload.get("groupIds") != null ? payload.get("groupIds") : payload.get("ids"));
                if (gids.isEmpty()) throw new BizException("请先选择要删除的分组");
                Integer bankCount = countByIds("studio_bank", "group_id", gids);
                impact.put("groupCount", gids.size());
                impact.put("bankCount", bankCount);
                List<String> grpNames = jdbc.queryForList("SELECT name FROM studio_bank_group WHERE id IN (" + placeholders(gids.size()) + ")", String.class, gids.toArray());
                summary = "解散分组" + briefNames(grpNames, 2);
                warning = "只解散左侧列表的展示分组，组内题库会回到「未分类」区域，其内容与成员完全不受影响，撤回后可完整还原。";
            }
            case "FAV_UNSTAR" -> {
                List<Long> qids = toLongList(payload.get("questionIds"));
                if (qids.isEmpty()) throw new BizException("请先选择要取消收藏的题");
                String in = inSql(qids);
                List<Object> args = new ArrayList<>(); args.add(CurrentUser.uidOrNull()); args.addAll(qids);
                Long itemCnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_fav_item fi JOIN studio_fav_folder f ON f.id=fi.folder_id WHERE f.uid=? AND fi.question_id IN " + in, Long.class, args.toArray());
                impact.put("questionCount", qids.size());
                impact.put("folderItemCount", itemCnt == null ? 0 : itemCnt);
                String favBrief = briefQuestions(qids, 2, 14);
                summary = "取消收藏 " + qids.size() + " 道题" + (favBrief.isEmpty() ? "" : "：" + favBrief) + ((itemCnt == null ? 0 : itemCnt) > 0 ? "（同时移出所在收藏夹）" : "");
                warning = "题目本身、作答记录与笔记均不受影响，可在右上角「撤回」恢复星标与原收藏夹归属。";
            }
            case "FAV_ITEM_REMOVE" -> {
                Long folderId = requiredLong(payload, "folderId");
                List<Long> qids = toLongList(payload.get("questionIds"));
                if (qids.isEmpty()) throw new BizException("请先选择要移出的题目");
                String fname = String.valueOf(mustRow("studio_fav_folder", folderId).get("name"));
                impact.put("folderName", fname);
                impact.put("questionCount", qids.size());
                String favRmBrief = briefQuestions(qids, 2, 14);
                summary = "从收藏夹「" + fname + "」移出 " + qids.size() + " 道题" + (favRmBrief.isEmpty() ? "" : "：" + favRmBrief);
                warning = "仅从本收藏夹移出，不取消全局加星，不影响其他收藏夹；可在 30 分钟内撤回。";
            }
            case "FAV_FOLDER_DELETE" -> {
                Long fid = requiredLong(payload, "id");
                Map<String, Object> row = mustRow("studio_fav_folder", fid);
                String fname = String.valueOf(row.get("name"));
                List<Long> fqids = jdbc.queryForList("SELECT DISTINCT question_id FROM studio_fav_item WHERE folder_id=? ORDER BY question_id", Long.class, fid);
                if (fqids == null) fqids = new ArrayList<>();
                impact.put("itemCount", fqids.size());
                impact.put("unstarCount", fqids.size());
                String favBrief = briefQuestions(fqids, 2, 14);
                summary = "删除收藏夹「" + fname + "」" + (fqids.isEmpty() ? "" : "并取消 " + fqids.size() + " 道题收藏" + (favBrief.isEmpty() ? "" : "：" + favBrief));
                warning = fqids.isEmpty()
                        ? "空收藏夹将被删除，不影响任何题目，可在 30 分钟内通过右上角「撤回」恢复。"
                        : "夹内 " + fqids.size() + " 道题将同时取消加星收藏并移出本人其他收藏夹（即使题目还在其他收藏夹也一并取消）；不删除题目本身、作答记录与笔记，可在 30 分钟内通过右上角「撤回」完整恢复星标与原收藏夹归属。";
            }
            case "NOTE_DELETE" -> {
                Long id = requiredLong(payload, "id");
                Map<String, Object> row = mustRow("studio_note", id);
                Integer linkCnt = countByIds("studio_note_question", "note_id", List.of(id));
                impact.put("questionCount", linkCnt == null ? 0 : linkCnt);
                summary = "删除笔记「" + row.get("title") + "」";
                warning = "笔记正文与全部题目关联将被删除（不删除关联的题目本身），可在 30 分钟内通过右上角「撤回」完整恢复。";
            }
            case "VIEW_GROUP_DELETE" -> {
                List<Long> gids = toLongList(payload.get("groupIds") != null ? payload.get("groupIds") : payload.get("ids"));
                if (gids.isEmpty()) throw new BizException("请先选择要解散的分组");
                Integer viewCount = countByIds("studio_view_def", "group_id", gids);
                impact.put("groupCount", gids.size());
                impact.put("viewCount", viewCount);
                List<String> vgrpNames = jdbc.queryForList("SELECT name FROM studio_view_group WHERE id IN (" + placeholders(gids.size()) + ")", String.class, gids.toArray());
                summary = "解散视图分组" + briefNames(vgrpNames, 2);
                warning = "只解散视图管理里的收纳分组，组内研习卷回到「未分组」；研习卷题单、作答记录与菜单入口完全不受影响，撤回后可恢复分组与归属。";
            }            case "VIEW_DELETE" -> {
                List<Long> vids = toLongList(payload.get("ids") != null ? payload.get("ids") : payload.get("viewIds"));
                if (vids.isEmpty()) throw new BizException("请先选择要删除的视图");
                Set<Long> menuIds = findMenuIdsForViews(vids);
                impact.put("viewCount", vids.size());
                impact.put("menuCount", menuIds.size());
                String vIn = inSql(vids);
                Object[] vArgs = vids.toArray();
                Long sessionCount = jdbc.queryForObject("SELECT COUNT(*) FROM studio_study_session WHERE view_id IN " + vIn, Long.class, vArgs);
                impact.put("sessionCount", sessionCount == null ? 0L : sessionCount);
                List<String> delViewNames = jdbc.queryForList("SELECT name FROM studio_view_def WHERE id IN " + vIn, String.class, vArgs);
                summary = "删除视图" + briefNames(delViewNames, 2) + (menuIds.isEmpty() ? "" : "，并撤下 " + menuIds.size() + " 个菜单入口");
                warning = (menuIds.isEmpty()
                        ? "当前没有菜单入口指向该视图。"
                        : "菜单入口只是快捷方式：删除视图会将这 " + menuIds.size() + " 个入口一并撤下（含其它空间挂的同一视图入口），其它独立视图不受影响。")
                        + "该视图名下的作答批次、作答明细与复现进度会一并清除（题库、题目本体与全局错题池不受影响）；30 分钟内撤回可将视图、题单、挂载来源、菜单入口与全部作答批次明细一并还原。";
            }
            case "OPS_DELETE" -> {
                String kind = String.valueOf(payload.get("kind"));
                long id = requiredLong(payload, "id");
                String[] sw = describeOpsDelete(kind, id, impact);
                summary = sw[0];
                warning = sw[1];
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

    /** 非破坏性操作免弹窗确认：预演建批次后立即执行，生成可在右上角撤回入口一键撤回的批次 */
    @Transactional
    public Map<String, Object> executeDirect(String actionType, Map<String, Object> payload) {
        Map<String, Object> p = preview(actionType, payload);
        return execute(String.valueOf(p.get("batchCode")));
    }

    /** 执行危险动作：同事务内抓快照→执行变更→落盘快照 */
    @Transactional
    public Map<String, Object> execute(String batchCode) {
        UndoBatch batch = requireBatch(batchCode);
        checkBatchOwner(batch);
        if (!"PREVIEW".equals(batch.getStatus())) throw new BizException("该预演批次已执行或失效，请重新发起");
        if (batch.getExpiresAt() != null && batch.getExpiresAt().isBefore(LocalDateTime.now())) {
            throw new BizException("预演已超过 30 分钟有效期，请重新确认操作影响");
        }
        Map<String, Object> pack = snapshots.readJsonMap(batch.getImpactJson());
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) pack.get("payload");
        String actionType = batch.getActionType();
        requirePermissionForAction(actionType, payload);

        Map<String, List<Map<String, Object>>> deleted = new LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> updatedBefore = new LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> inserted = new LinkedHashMap<>();
        String uid = CurrentUser.uid();

        switch (actionType) {
            case "BANK_DELETE" -> {
                List<Long> ids = toLongList(payload.get("ids") != null ? payload.get("ids") : payload.get("bankIds"));
                if (!ids.isEmpty()) {
                    Long lockedCnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_bank WHERE kind='WRONG' AND id IN (" + placeholders(ids.size()) + ")", Long.class, ids.toArray());
                    if (lockedCnt != null && lockedCnt > 0) throw new BizException(400, "错题库已锁定，不可删除");
                }
                String in = inSql(ids);
                deleted.put("studio_view_source", jdbc.queryForList("SELECT * FROM studio_view_source WHERE bank_id IN " + in, ids.toArray()));
                deleted.put("studio_bank_item", jdbc.queryForList("SELECT * FROM studio_bank_item WHERE bank_id IN " + in, ids.toArray()));
                deleted.put("studio_bank", jdbc.queryForList("SELECT * FROM studio_bank WHERE id IN " + in, ids.toArray()));
                // 外键会在删题库时把引入主表的 local_bank_id 置 NULL，必须先存修改前旧值供撤回恢复。
                snapshots.merge(updatedBefore, jdbc.queryForList("SELECT * FROM studio_share_pack_import WHERE local_bank_id IN " + in, ids.toArray()), "studio_share_pack_import");
                boolean purgeOrphans = Boolean.TRUE.equals(payload.get("purgeOrphanQuestions"));
                List<Long> orphanPrivateIds = purgeOrphans ? bankOnlyPrivateQuestionIds(ids, uid) : List.of();
                jdbc.update("DELETE FROM studio_view_source WHERE bank_id IN " + in, ids.toArray());
                jdbc.update("DELETE FROM studio_bank_item WHERE bank_id IN " + in, ids.toArray());
                jdbc.update("DELETE FROM studio_bank WHERE id IN " + in, ids.toArray());
                // 勾选「连同仅属于本题库的孤儿私有题一并删除」时，复用 QUESTION_DELETE 同一套快照删除通道，整批可撤回
                if (purgeOrphans && !orphanPrivateIds.isEmpty()) {
                    executeQuestionDeletion(orphanPrivateIds, false, deleted, updatedBefore);
                }
            }
            case "BANK_ITEM_ADD" -> {
                Long bankId = requiredLong(payload, "bankId");
                List<Long> qids = toLongList(payload.get("questionIds"));
                addToBank(bankId, qids, uid, updatedBefore, inserted);
            }
            case "POOL_SET" -> {
                List<Long> qids = toLongList(payload.get("questionIds"));
                if (qids == null || qids.isEmpty()) break;
                boolean targetIn = Boolean.parseBoolean(String.valueOf(payload.getOrDefault("inPool", true)));
                snapshotPoolBefore(uid, qids, updatedBefore, inserted);
                if (targetIn) {
                    poolService.manualIn(uid, qids);
                } else {
                    // 移出错题池只改错题状态，不动任何普通题库成员关系
                    poolService.manualOut(uid, qids);
                }
            }
            case "BANK_ITEM_REMOVE" -> {
                Long bankId = requiredLong(payload, "bankId");
                List<Long> qids = toLongList(payload.get("questionIds"));
                applyRemoveMembers(bankId, qids, uid, deleted, updatedBefore, inserted);
            }
            case "BANK_MOVE" -> {
                Long targetBankId = requiredLong(payload, "targetBankId");
                List<Long> qids = toLongList(payload.get("questionIds"));
                if (qids.isEmpty()) break;
                Long sourceBankId = payload.get("sourceBankId") != null ? Long.valueOf(String.valueOf(payload.get("sourceBankId"))) : null;
                if (sourceBankId != null) {
                    applyRemoveMembers(sourceBankId, qids, uid, deleted, updatedBefore, inserted);
                } else {
                    // 未指定来源库时只从本人 USER 私有库移出（题目全部私有化，不存在公共库或其他用户私有库归属）
                    List<Object> args = append(qids, targetBankId);
                    args.add(uid);
                    List<Map<String, Object>> existing = jdbc.queryForList("SELECT bi.* FROM studio_bank_item bi JOIN studio_bank b ON b.id=bi.bank_id WHERE bi.question_id IN (" + placeholders(qids.size()) + ") AND bi.bank_id <> ? AND b.scope_type='USER' AND b.uid=?", args.toArray());
                    Map<String, List<Map<String, Object>>> grouped = new LinkedHashMap<>();
                    for (Map<String, Object> r : existing) {
                        Long bid = ((Number) r.get("bank_id")).longValue();
                        grouped.computeIfAbsent("b" + bid, k -> new ArrayList<>()).add(r);
                    }
                    for (List<Map<String, Object>> rows : grouped.values()) {
                        Long bid = ((Number) rows.get(0).get("bank_id")).longValue();
                        List<Long> toRm = rows.stream().map(r -> ((Number) r.get("question_id")).longValue()).distinct().toList();
                        applyRemoveMembers(bid, toRm, uid, deleted, updatedBefore, inserted);
                    }
                }
                addToBank(targetBankId, qids, uid, updatedBefore, inserted);
            }
            case "QUESTION_DELETE" -> {
                List<Long> qids = toLongList(payload.get("questionIds"));
                executeQuestionDeletion(qids, Boolean.TRUE.equals(payload.get("alsoDeleteSharedNotes")), deleted, updatedBefore);
            }
            case "MOUNT_REMOVE" -> {
                Long viewId = requiredLong(payload, "viewId");
                List<Long> bankIds = toLongList(payload.get("bankIds"));
                List<Long> qids = toLongList(payload.get("questionIds"));
                if (!bankIds.isEmpty()) {
                    deleted.put("studio_view_source", jdbc.queryForList("SELECT * FROM studio_view_source WHERE view_id=? AND bank_id IN (" + placeholders(bankIds.size()) + ")", joinArgs(viewId, bankIds)));
                    jdbc.update("DELETE FROM studio_view_source WHERE view_id=? AND bank_id IN (" + placeholders(bankIds.size()) + ")", joinArgs(viewId, bankIds));
                }
                if (!qids.isEmpty()) {
                    snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_view_item WHERE view_id=? AND question_id IN (" + placeholders(qids.size()) + ")", joinArgs(viewId, qids)), "studio_view_item");
                    jdbc.update("DELETE FROM studio_view_item WHERE view_id=? AND question_id IN (" + placeholders(qids.size()) + ")", joinArgs(viewId, qids));
                }
            }
            case "GROUP_DELETE" -> {
                List<Long> gids = toLongList(payload.get("groupIds") != null ? payload.get("groupIds") : payload.get("ids"));
                String in = inSql(gids);
                List<Object> gArgs = new ArrayList<>(gids);
                gArgs.add(uid);
                updatedBefore.put("studio_bank", jdbc.queryForList("SELECT * FROM studio_bank WHERE group_id IN " + in + " AND (scope_type='SYSTEM' OR (scope_type='USER' AND uid=?))", gArgs.toArray()));
                jdbc.update("UPDATE studio_bank SET group_id = NULL WHERE group_id IN " + in + " AND (scope_type='SYSTEM' OR (scope_type='USER' AND uid=?))", gArgs.toArray());
                deleted.put("studio_bank_group", jdbc.queryForList("SELECT * FROM studio_bank_group WHERE id IN " + in, gids.toArray()));
                jdbc.update("DELETE FROM studio_bank_group WHERE id IN " + in, gids.toArray());
            }
            case "FAV_UNSTAR" -> {
                List<Long> qids = toLongList(payload.get("questionIds"));
                String in = inSql(qids);
                List<Object> mArgs = new ArrayList<>(); mArgs.add(uid); mArgs.addAll(qids);
                snapshots.merge(updatedBefore, jdbc.queryForList("SELECT * FROM studio_question_user_meta WHERE uid=? AND question_id IN " + in, mArgs.toArray()), "studio_question_user_meta");
                List<Object> dArgs = new ArrayList<>(); dArgs.add(uid); dArgs.addAll(qids);
                snapshots.merge(deleted, jdbc.queryForList("SELECT fi.* FROM studio_fav_item fi JOIN studio_fav_folder f ON f.id=fi.folder_id WHERE f.uid=? AND fi.question_id IN " + in, dArgs.toArray()), "studio_fav_item");
                jdbc.update("DELETE fi FROM studio_fav_item fi JOIN studio_fav_folder f ON f.id=fi.folder_id WHERE f.uid=? AND fi.question_id IN " + in, dArgs.toArray());
                List<Object> uArgs = new ArrayList<>(); uArgs.add(uid); uArgs.addAll(qids);
                jdbc.update("UPDATE studio_question_user_meta SET starred=0, starred_at=NULL, updated_at=NOW(3) WHERE uid=? AND question_id IN " + in, uArgs.toArray());
            }
            case "FAV_ITEM_REMOVE" -> {
                Long folderId = requiredLong(payload, "folderId");
                List<Long> qids = toLongList(payload.get("questionIds"));
                String in = inSql(qids);
                List<Object> args = new ArrayList<>(); args.add(folderId); args.addAll(qids);
                snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_fav_item WHERE folder_id=? AND question_id IN " + in, args.toArray()), "studio_fav_item");
                jdbc.update("DELETE FROM studio_fav_item WHERE folder_id=? AND question_id IN " + in, args.toArray());
            }
            case "FAV_FOLDER_DELETE" -> {
                Long fid = requiredLong(payload, "id");
                List<Long> fqids = jdbc.queryForList("SELECT DISTINCT question_id FROM studio_fav_item WHERE folder_id=? ORDER BY question_id", Long.class, fid);
                if (fqids == null) fqids = new ArrayList<>();
                if (!fqids.isEmpty()) {
                    String in = inSql(fqids);
                    // 删除收藏夹即取消收藏：与 FAV_UNSTAR 同一语义（starred=0、清 starred_at、移出本人全部收藏夹），完整快照供撤回还原
                    List<Object> mArgs = new ArrayList<>(); mArgs.add(uid); mArgs.addAll(fqids);
                    snapshots.merge(updatedBefore, jdbc.queryForList("SELECT * FROM studio_question_user_meta WHERE uid=? AND question_id IN " + in, mArgs.toArray()), "studio_question_user_meta");
                    List<Object> dArgs = new ArrayList<>(); dArgs.add(uid); dArgs.add(fid); dArgs.addAll(fqids);
                    snapshots.merge(deleted, jdbc.queryForList("SELECT fi.* FROM studio_fav_item fi JOIN studio_fav_folder f ON f.id=fi.folder_id WHERE f.uid=? AND (fi.folder_id=? OR fi.question_id IN " + in + ")", dArgs.toArray()), "studio_fav_item");
                    List<Object> uArgs = new ArrayList<>(); uArgs.add(uid); uArgs.addAll(fqids);
                    jdbc.update("DELETE fi FROM studio_fav_item fi JOIN studio_fav_folder f ON f.id=fi.folder_id WHERE f.uid=? AND fi.question_id IN " + in, uArgs.toArray());
                    jdbc.update("UPDATE studio_question_user_meta SET starred=0, starred_at=NULL, updated_at=NOW(3) WHERE uid=? AND question_id IN " + in, uArgs.toArray());
                }
                jdbc.update("DELETE FROM studio_fav_item WHERE folder_id=?", fid);
                deleted.put("studio_fav_folder", jdbc.queryForList("SELECT * FROM studio_fav_folder WHERE id=?", fid));
                jdbc.update("DELETE FROM studio_fav_folder WHERE id=?", fid);
            }
            case "NOTE_DELETE" -> {
                Long id = requiredLong(payload, "id");
                snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_note_question WHERE note_id=?", id), "studio_note_question");
                jdbc.update("DELETE FROM studio_note_question WHERE note_id=?", id);
                snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_note WHERE id=?", id), "studio_note");
                jdbc.update("DELETE FROM studio_note WHERE id=?", id);
            }
            case "VIEW_GROUP_DELETE" -> {
                List<Long> gids = toLongList(payload.get("groupIds") != null ? payload.get("groupIds") : payload.get("ids"));
                String in = inSql(gids);
                List<Object> gArgs = new ArrayList<>(gids);
                gArgs.add(uid);
                updatedBefore.put("studio_view_def", jdbc.queryForList("SELECT * FROM studio_view_def WHERE group_id IN " + in + " AND scope_type='USER' AND uid=?", gArgs.toArray()));
                jdbc.update("UPDATE studio_view_def SET group_id = NULL WHERE group_id IN " + in + " AND scope_type='USER' AND uid=?", gArgs.toArray());
                deleted.put("studio_view_group", jdbc.queryForList("SELECT * FROM studio_view_group WHERE id IN " + in, gids.toArray()));
                jdbc.update("DELETE FROM studio_view_group WHERE id IN " + in, gids.toArray());
            }            case "VIEW_DELETE" -> {
                List<Long> vids = toLongList(payload.get("ids") != null ? payload.get("ids") : payload.get("viewIds"));
                String in = inSql(vids);
                List<Object> vArgList = new ArrayList<>(vids);
                Object[] vArgs = vArgList.toArray();

                // 1) 作答/研习批次与批次明细（子表先删、撤回时父表先插）
                List<Long> sessionIds = jdbc.queryForList("SELECT id FROM studio_study_session WHERE view_id IN " + in, Long.class, vArgs);
                snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_study_session WHERE view_id IN " + in, vArgs), "studio_study_session");
                if (!sessionIds.isEmpty()) {
                    String sIn = "(" + placeholders(sessionIds.size()) + ")";
                    Object[] sArgs = sessionIds.toArray();
                    snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_study_session_item WHERE session_id IN " + sIn, sArgs), "studio_study_session_item");
                    jdbc.update("DELETE FROM studio_study_session_item WHERE session_id IN " + sIn, sArgs);
                }
                jdbc.update("DELETE FROM studio_study_session WHERE view_id IN " + in, vArgs);

                // 2) 菜单入口：精准匹配实际跳转指向本视图的叶子菜单；其下保留的子菜单先提升一层避免 parent_id 孤儿
                Set<Long> menuIds = findMenuIdsForViews(vids);
                if (!menuIds.isEmpty()) {
                    List<Object> mArgs = new ArrayList<>(menuIds);
                    String mIn = "(" + placeholders(menuIds.size()) + ")";
                    List<Map<String, Object>> menus = jdbc.queryForList("SELECT * FROM studio_menu_node WHERE id IN " + mIn, mArgs.toArray());
                    Map<Long, Long> oldParentMap = new HashMap<>();
                    for (Map<String, Object> m : menus) {
                        Object pid = m.get("parent_id");
                        oldParentMap.put(((Number) m.get("id")).longValue(), pid instanceof Number pn ? pn.longValue() : null);
                    }
                    snapshots.merge(deleted, menus, "studio_menu_node");
                    List<Map<String, Object>> survivingChildren = new ArrayList<>();
                    for (Map<String, Object> c : jdbc.queryForList("SELECT * FROM studio_menu_node WHERE parent_id IN " + mIn, mArgs.toArray())) {
                        if (!menuIds.contains(((Number) c.get("id")).longValue())) {
                            survivingChildren.add(new LinkedHashMap<>(c));
                        }
                    }
                    if (!survivingChildren.isEmpty()) {
                        snapshots.merge(updatedBefore, survivingChildren, "studio_menu_node");
                        for (Map<String, Object> c : survivingChildren) {
                            Long newPid = oldParentMap.get(c.get("parent_id") instanceof Number pn ? pn.longValue() : null);
                            jdbc.update("UPDATE studio_menu_node SET parent_id=? WHERE id=?", newPid, ((Number) c.get("id")).longValue());
                        }
                    }
                    jdbc.update("DELETE FROM studio_menu_node WHERE id IN " + mIn, mArgs.toArray());
                }

                // 5) 题单成员、挂载来源与视图主表（全部子表先于父表删除）
                snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_view_source WHERE view_id IN " + in, vArgs), "studio_view_source");
                snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_view_item WHERE view_id IN " + in, vArgs), "studio_view_item");
                snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_view_def WHERE id IN " + in, vArgs), "studio_view_def");
                jdbc.update("DELETE FROM studio_view_source WHERE view_id IN " + in, vArgs);
                jdbc.update("DELETE FROM studio_view_item WHERE view_id IN " + in, vArgs);
                jdbc.update("DELETE FROM studio_view_def WHERE id IN " + in, vArgs);
            }
            case "OPS_DELETE" -> applyOpsDelete(String.valueOf(payload.get("kind")), requiredLong(payload, "id"), deleted, updatedBefore);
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
        checkBatchOwner(batch);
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

    /** 撤下浮条展示（把 EXECUTED 标记为 UNDONE 状态之外不在右上角撤回列表中展示：将 expires_at 置为当前即到期隐藏，快照保留备查） */
    public void dismiss(String batchCode) {
        UndoBatch batch = requireBatch(batchCode);
        checkBatchOwner(batch);
        if ("EXECUTED".equals(batch.getStatus())) {
            jdbc.update("UPDATE studio_undo_batch SET expires_at = ? WHERE id = ?", LocalDateTime.now(), batch.getId());
        }
    }

    private void checkBatchOwner(UndoBatch b) {
        String cur = CurrentUser.uidOrNull();
        if (cur != null && !cur.equals(b.getUid()) && !hasAuth("system:admin")) {
            throw new BizException(403, "无权撤回或操作其他账号的批次");
        }
    }

    // ---------------- 内部工具 ----------------

    /** 查找实际跳转到目标视图的菜单节点 id 集合（匹配规则与前端菜单跳转优先级严格一致，不多删也不漏删）。 */
    private Set<Long> findMenuIdsForViews(List<Long> vids) {
        Set<Long> out = new LinkedHashSet<>();
        if (vids == null || vids.isEmpty()) return out;
        Set<Long> vidSet = new HashSet<>(vids);
        List<String> rows = jdbc.queryForList("SELECT view_key FROM studio_view_def WHERE id IN " + inSql(vids), String.class, vids.toArray());
        Set<String> keys = new HashSet<>(rows);
        for (Long vid : vids) keys.add(String.valueOf(vid));
        keys.removeIf(k -> k == null || k.isBlank() || "null".equals(k));
        for (Map<String, Object> m : jdbc.queryForList("SELECT id, view_key, node_type, config_json FROM studio_menu_node")) {
            String cfgJson = m.get("config_json") == null ? null : String.valueOf(m.get("config_json"));
            if (menuMatchesView(m.get("node_type") == null ? null : String.valueOf(m.get("node_type")),
                    m.get("view_key") == null ? null : String.valueOf(m.get("view_key")), cfgJson, vidSet, keys, objectMapper)) {
                out.add(((Number) m.get("id")).longValue());
            }
        }
        return out;
    }

    /** 与前端 AppShell 菜单跳转优先级一致：GROUP 不指向视图；非空 config.url 优先（不匹配则不回落）；其次正数 config.viewId；最后 view_key。 */
    static boolean menuMatchesView(String nodeType, String viewKey, String configJson, Set<Long> vids, Set<String> keys, ObjectMapper om) {
        if ("GROUP".equals(nodeType)) return false;
        com.fasterxml.jackson.databind.JsonNode cfg = null;
        if (configJson != null && !configJson.isBlank()) {
            try { cfg = om.readTree(configJson); } catch (Exception ignored) {}
        }
        String url = (cfg != null && cfg.get("url") != null && !cfg.get("url").isNull()) ? cfg.get("url").asText("") : "";
        if (url != null && !url.trim().isEmpty()) {
            String path = url.trim().split("[?#]", 2)[0];
            java.util.regex.Matcher mt = java.util.regex.Pattern.compile("(?:^|/)(?:view|menu-view)/([^/]+)$").matcher(path);
            return mt.find() && keys.contains(mt.group(1));
        }
        com.fasterxml.jackson.databind.JsonNode vn = cfg != null ? cfg.get("viewId") : null;
        double vidNum = Double.NaN;
        if (vn != null && !vn.isNull()) {
            try { vidNum = Double.parseDouble(vn.asText("").trim()); } catch (Exception ignored) {}
        }
        if (!Double.isNaN(vidNum) && vidNum > 0) return vids.contains((long) vidNum);
        return viewKey != null && keys.contains(viewKey);
    }

    private void snapshotPoolBefore(String uid, List<Long> qids,
                                    Map<String, List<Map<String, Object>>> updatedBefore,
                                    Map<String, List<Map<String, Object>>> inserted) {
        if (uid == null || qids == null || qids.isEmpty()) return;
        String in = "(" + placeholders(qids.size()) + ")";
        List<Object> args = new ArrayList<>();
        args.add(uid);
        args.addAll(qids);
        List<Map<String, Object>> poolRows = jdbc.queryForList("SELECT * FROM studio_wrong_pool_item WHERE uid=? AND question_id IN " + in, args.toArray());
        Set<Long> existPool = new HashSet<>();
        for (Map<String, Object> r : poolRows) existPool.add(((Number) r.get("question_id")).longValue());
        snapshots.merge(updatedBefore, poolRows, "studio_wrong_pool_item");
        List<Map<String, Object>> metaRows = jdbc.queryForList("SELECT * FROM studio_question_user_meta WHERE uid=? AND question_id IN " + in, args.toArray());
        Set<Long> existMeta = new HashSet<>();
        for (Map<String, Object> r : metaRows) existMeta.add(((Number) r.get("question_id")).longValue());
        snapshots.merge(updatedBefore, metaRows, "studio_question_user_meta");
        List<Map<String, Object>> newPoolPk = new ArrayList<>();
        List<Map<String, Object>> newMetaPk = new ArrayList<>();
        for (Long qid : qids) {
            if (!existPool.contains(qid)) { Map<String, Object> m = new LinkedHashMap<>(); m.put("uid", uid); m.put("question_id", qid); newPoolPk.add(m); }
            if (!existMeta.contains(qid)) { Map<String, Object> m = new LinkedHashMap<>(); m.put("uid", uid); m.put("question_id", qid); newMetaPk.add(m); }
        }
        snapshots.merge(inserted, newPoolPk, "studio_wrong_pool_item");
        snapshots.merge(inserted, newMetaPk, "studio_question_user_meta");
    }

    private void applyRemoveMembers(Long bankId, List<Long> qids, String uid,
                                    Map<String, List<Map<String, Object>>> deleted,
                                    Map<String, List<Map<String, Object>>> updatedBefore,
                                    Map<String, List<Map<String, Object>>> inserted) {
        if (qids == null || qids.isEmpty()) return;
        boolean wrongBank = isWrongBank(bankId);
        if (wrongBank) snapshotPoolBefore(uid, qids, updatedBefore, inserted);
        List<Object> args = new ArrayList<>(Arrays.asList(joinArgs(bankId, qids)));
        String in = "(" + placeholders(qids.size()) + ")";
        List<Map<String, Object>> items = jdbc.queryForList("SELECT * FROM studio_bank_item WHERE bank_id = ? AND question_id IN " + in, args.toArray());
        snapshots.merge(deleted, items, "studio_bank_item");
        jdbc.update("DELETE FROM studio_bank_item WHERE bank_id = ? AND question_id IN " + in, args.toArray());

        if (wrongBank) {
            // 从错题库移出 = 手动移出池（OUT），bank_item 已在本方法上方快照并删除，无需 PoolService 再清理
            poolService.manualOut(uid, qids);
        }
    }

    private void addToBank(Long targetBankId, List<Long> qids, String uid,
                           Map<String, List<Map<String, Object>>> updatedBefore,
                           Map<String, List<Map<String, Object>>> inserted) {
        guard.assertQuestionsBankCompatible(targetBankId, qids);
        // 一题一库兜底：已属于其它题库的题不得被直接追加（BANK_MOVE 已在执行前移出旧库，此处不会误拦）
        guard.assertQuestionsSingleBank(targetBankId, qids);
        if (isWrongBank(targetBankId)) snapshotPoolBefore(uid, qids, updatedBefore, inserted);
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
            // 快照已在方法开头完成，这里统一走 PoolService 同步池表与 meta 镜像
            poolService.manualIn(uid, qids);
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

    /** 名称列表摘要：最多展示 max 个「名称」，超出再加「等 N 个」，用于让撤回条目的 summary 写明具体对象 */
    private static String briefNames(List<String> names, int max) {
        if (names == null || names.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (String nm : names) {
            if (nm == null || nm.isBlank()) continue;
            if (n >= max) break;
            sb.append("「").append(nm.length() > 24 ? nm.substring(0, 24) + "…" : nm).append("」");
            n++;
        }
        if (names.size() > max) sb.append("等 ").append(names.size()).append(" 个");
        return sb.toString();
    }

    /** 题目摘要：取前 count 道题，每道取题干纯文本前 chars 字（超长加 …），题数多于展示数时以「等 N 道」收尾 */
    private String briefQuestions(List<Long> qids, int count, int chars) {
        if (qids == null || qids.isEmpty()) return "";
        List<Long> sub = qids.size() > count ? qids.subList(0, count) : qids;
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, stem_md FROM studio_question WHERE id IN " + inSql(sub), sub.toArray());
        Map<Long, String> byId = new HashMap<>();
        for (Map<String, Object> r : rows) {
            byId.put(((Number) r.get("id")).longValue(), r.get("stem_md") == null ? "" : String.valueOf(r.get("stem_md")));
        }
        StringBuilder sb = new StringBuilder();
        for (Long qid : sub) {
            String st = byId.get(qid);
            if (st == null) continue;
            st = st.replaceAll("<[^>]*>", " ").replaceAll("[#*`>_~\\[\\]()]", " ").replaceAll("\\s+", " ").trim();
            if (st.isEmpty()) continue;
            if (st.length() > chars) st = st.substring(0, chars) + "…";
            sb.append("「").append(st).append("」");
        }
        if (qids.size() > count) sb.append("等 ").append(qids.size()).append(" 道");
        return sb.toString();
    }

    private int countByIds(String table, String col, List<Long> ids) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE " + col + " IN " + inSql(ids), Integer.class, ids.toArray());
        return n == null ? 0 : n;
    }

    /**
     * 删掉这些题之后会失去全部题目关联的笔记 id。
     * 判定口径是「删完是否还有剩余关联」，不是「原本只挂了一道题」：一篇笔记挂 A、B 两题，A、B 同批被删时也必须算进来。
     * QUESTION_DELETE 的预演（impact.noteCount）与执行（快照+删除）必须共用此方法，禁止两处各写 SQL 导致影响面与实删数不一致。
     */
    private List<Long> orphanNoteIdsAfterDeletingQuestions(List<Long> qids) {
        if (qids == null || qids.isEmpty()) return List.of();
        String in = inSql(qids);
        List<Object> args = new ArrayList<>(qids);
        args.addAll(qids);
        return jdbc.queryForList(
                "SELECT n.id FROM studio_note n " +
                        "WHERE EXISTS (SELECT 1 FROM studio_note_question nq0 WHERE nq0.note_id=n.id AND nq0.question_id IN " + in + ") " +
                        "AND NOT EXISTS (SELECT 1 FROM studio_note_question nq WHERE nq.note_id=n.id AND nq.question_id NOT IN " + in + ") " +
                        "ORDER BY n.id", Long.class, args.toArray());
    }

    /**
     * 彻底删除题目的唯一执行通道：QUESTION_DELETE 与 BANK_DELETE（勾选连删孤儿私有题）共用同一套快照删除逻辑。
     * 必须在同一撤回批次中调用（deleted/updatedBefore 由调用批次汇总），禁止另写并行删题 SQL。
     */
    private void executeQuestionDeletion(List<Long> qids, boolean alsoDeleteSharedNotes,
                                         Map<String, List<Map<String, Object>>> deleted,
                                         Map<String, List<Map<String, Object>>> updatedBefore) {
        if (qids == null || qids.isEmpty()) return;
        qids = qids.stream().distinct().toList();
        String in = inSql(qids);
        Object[] qArgs = qids.toArray();

        // 1) 未封存批次是可写集合：移除该题并保存批次原汇总与条目快照；封存批次快照完全不动。
        List<Map<String, Object>> openItems = jdbc.queryForList(
                "SELECT si.* FROM studio_study_session_item si JOIN studio_study_session s ON s.id=si.session_id " +
                        "WHERE s.sealed=0 AND si.question_id IN " + in, qArgs);
        if (!openItems.isEmpty()) {
            snapshots.merge(deleted, openItems, "studio_study_session_item");
            Set<Long> sessionIds = new LinkedHashSet<>();
            List<Object> openItemIds = new ArrayList<>();
            for (Map<String, Object> it : openItems) {
                sessionIds.add(((Number) it.get("session_id")).longValue());
                openItemIds.add(it.get("id"));
            }
            String sIn = inSql(new ArrayList<>(sessionIds));
            List<Object> sIdArgs = new ArrayList<>(sessionIds);
            snapshots.merge(updatedBefore,
                    jdbc.queryForList("SELECT * FROM studio_study_session WHERE id IN " + sIn, sIdArgs.toArray()),
                    "studio_study_session");
            String oiIn = "(" + placeholders(openItemIds.size()) + ")";
            jdbc.update("DELETE FROM studio_study_session_item WHERE id IN " + oiIn, openItemIds.toArray());
            for (Long sessionId : sessionIds) {
                Map<String, Object> agg = jdbc.queryForMap(
                        "SELECT COALESCE(SUM(got_score),0) AS got, COALESCE(SUM(max_score),0) AS mx, " +
                                "COUNT(got_score) AS gc, COUNT(*) AS cnt FROM studio_study_session_item WHERE session_id=?",
                        sessionId);
                jdbc.update("UPDATE studio_study_session SET total_score=?, max_score=?, graded_count=?, item_count=? WHERE id=?",
                        agg.get("got"), agg.get("mx"), agg.get("gc"), agg.get("cnt"), sessionId);
            }
        }

        // 2) AI 精讲：文档、运行与其步骤都按原样快照；先删子后删父。
        List<Long> tutorRunIds = jdbc.queryForList(
                "SELECT id FROM studio_tutor_run WHERE question_id IN " + in, Long.class, qArgs);
        if (!tutorRunIds.isEmpty()) {
            String rIn = inSql(tutorRunIds);
            Object[] rArgs = tutorRunIds.toArray();
            List<Object> docArgs = new ArrayList<>(qids);
            docArgs.addAll(tutorRunIds);
            String docWhere = "(question_id IN " + in + " OR run_id IN " + rIn + ")";
            Object[] allDocArgs = docArgs.toArray();
            snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_tutor_step WHERE run_id IN " + rIn, rArgs), "studio_tutor_step");
            snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_tutor_doc WHERE " + docWhere, allDocArgs), "studio_tutor_doc");
            snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_tutor_run WHERE id IN " + rIn, rArgs), "studio_tutor_run");
            jdbc.update("DELETE FROM studio_tutor_step WHERE run_id IN " + rIn, rArgs);
            jdbc.update("DELETE FROM studio_tutor_doc WHERE " + docWhere, allDocArgs);
            jdbc.update("DELETE FROM studio_tutor_run WHERE id IN " + rIn, rArgs);
        }

        // 3) 活跃外键关系：显式清理并快照，不能只靠外键级联（否则撤回无法还原）。
        //    笔记契约要求每篇笔记至少关联一道题：删题前先确定会失去全部关联的笔记，随题一并删除并快照，
        //    禁止留下「关联为 0、正文还在、列表能看到却因缺少题目而无法保存」的空壳笔记。
        List<Long> deleteNoteIds = noteIdsForDeletion(qids, alsoDeleteSharedNotes);
        if (!deleteNoteIds.isEmpty()) {
            // 先按笔记维度快照并清理关联行（兼容「连同共关联笔记一并删除」时笔记还挂着其它存活题的情况），避免 FK 静默 CASCADE 丢失快照
            String preNoteIn = inSql(deleteNoteIds);
            Object[] preNoteArgs = deleteNoteIds.toArray();
            snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_note_question WHERE note_id IN " + preNoteIn, preNoteArgs), "studio_note_question");
            jdbc.update("DELETE FROM studio_note_question WHERE note_id IN " + preNoteIn, preNoteArgs);
        }
        String[] childTables = {
                "studio_bank_item", "studio_view_item", "studio_question_tag", "studio_question_user_meta",
                "studio_wrong_pool_item", "studio_fav_item", "studio_note_question",
                "studio_share_pack_import_item",
                "studio_answer_record", "studio_practice_attempt", "studio_drill_state"
        };
        for (String t : childTables) {
            snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM " + t + " WHERE question_id IN " + in, qArgs), t);
            jdbc.update("DELETE FROM " + t + " WHERE question_id IN " + in, qArgs);
        }
        // 题目引用里有两张没有外键的流水表，必须显式处理，否则会留下指向已删题目的悬挂行：
        //   * 学习时长流水：时长是用户自己的行为事实，删题不该抹掉「我在这题上花的时间」，只断开题目关联（置 NULL）并快照旧值供撤回还原；
        //   * 复现流转日志：它记录的作答记录与复现状态本次同样被删，留着只会悬空，随题删除并快照。
        snapshots.merge(updatedBefore, jdbc.queryForList("SELECT * FROM studio_study_time_log WHERE question_id IN " + in, qArgs), "studio_study_time_log");
        jdbc.update("UPDATE studio_study_time_log SET question_id=NULL WHERE question_id IN " + in, qArgs);
        snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_drill_state_log WHERE question_id IN " + in, qArgs), "studio_drill_state_log");
        jdbc.update("DELETE FROM studio_drill_state_log WHERE question_id IN " + in, qArgs);
        if (!deleteNoteIds.isEmpty()) {
            String noteIn = inSql(deleteNoteIds);
            Object[] noteArgs = deleteNoteIds.toArray();
            snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_note WHERE id IN " + noteIn, noteArgs), "studio_note");
            jdbc.update("DELETE FROM studio_note WHERE id IN " + noteIn, noteArgs);
        }
        snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_question WHERE id IN " + in, qArgs), "studio_question");
        jdbc.update("DELETE FROM studio_question WHERE id IN " + in, qArgs);
    }

    /** 与删除范围有关的笔记 id：默认仅失去全部关联的孤儿笔记；alsoDeleteSharedNotes=true 时包含仍关联其它题的笔记。 */
    private List<Long> noteIdsForDeletion(List<Long> qids, boolean alsoDeleteSharedNotes) {
        if (qids == null || qids.isEmpty()) return List.of();
        return alsoDeleteSharedNotes ? allRelatedNoteIds(qids) : orphanNoteIdsAfterDeletingQuestions(qids);
    }

    /** 关联了本次删除题目的全部去重笔记 id（预演 impact 与执行删除共用口径）。 */
    private List<Long> allRelatedNoteIds(List<Long> qids) {
        if (qids == null || qids.isEmpty()) return List.of();
        return jdbc.queryForList(
                "SELECT DISTINCT n.id FROM studio_note n JOIN studio_note_question nq ON nq.note_id=n.id " +
                        "WHERE nq.question_id IN " + inSql(qids) + " ORDER BY n.id", Long.class, qids.toArray());
    }

    /** 删这些库后会失去全部「普通题库」挂载的本人私有题（仍挂在其它非 WRONG 库的题不算）。 */
    private List<Long> bankOnlyPrivateQuestionIds(List<Long> bankIds, String uid) {
        if (bankIds == null || bankIds.isEmpty() || uid == null || uid.isBlank()) return List.of();
        String bIn = inSql(bankIds);
        List<Object> args = new ArrayList<>(bankIds);
        args.add(uid);
        args.addAll(bankIds);
        return jdbc.queryForList(
                "SELECT DISTINCT q.id FROM studio_question q " +
                        "JOIN studio_bank_item bi ON bi.question_id=q.id AND bi.bank_id IN " + bIn + " " +
                        "WHERE q.scope_type='USER' AND q.uid=? " +
                        "AND NOT EXISTS (SELECT 1 FROM studio_bank_item bi2 JOIN studio_bank b2 ON b2.id=bi2.bank_id " +
                        "WHERE bi2.question_id=q.id AND b2.kind<>'WRONG' AND bi2.bank_id NOT IN " + bIn + ") " +
                        "ORDER BY q.id", Long.class, args.toArray());
    }

    /** 从指定库移出这批题后，会失去全部「普通题库」挂载的本人私有题（用于移出预览提示）。 */
    private List<Long> bankItemRemoveOnlyPrivateIds(Long bankId, List<Long> qids, String uid) {
        if (bankId == null || qids == null || qids.isEmpty() || uid == null || uid.isBlank()) return List.of();
        List<Object> args = new ArrayList<>();
        args.add(bankId);
        args.addAll(qids);
        args.add(uid);
        args.add(bankId);
        return jdbc.queryForList(
                "SELECT DISTINCT q.id FROM studio_question q JOIN studio_bank_item bi ON bi.question_id=q.id AND bi.bank_id=? " +
                        "WHERE q.id IN " + inSql(qids) + " AND q.scope_type='USER' AND q.uid=? " +
                        "AND NOT EXISTS (SELECT 1 FROM studio_bank_item bi2 JOIN studio_bank b2 ON b2.id=bi2.bank_id " +
                        "WHERE bi2.question_id=q.id AND b2.kind<>'WRONG' AND bi2.bank_id <> ?) ORDER BY q.id", Long.class, args.toArray());
    }

    private int countViewBank(Long viewId, List<Long> bankIds) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM studio_view_source WHERE view_id=? AND bank_id IN (" + placeholders(bankIds.size()) + ")", Integer.class, joinArgs(viewId, bankIds));
        return n == null ? 0 : n;
    }

    private int countViewQuestion(Long viewId, List<Long> qids) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM studio_view_item WHERE view_id=? AND question_id IN (" + placeholders(qids.size()) + ")", Integer.class, joinArgs(viewId, qids));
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

    private boolean hasAuth(String code) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities().stream().anyMatch(a -> a.getAuthority().equals(code));
    }

    private void requirePermissionForAction(String actionType, Map<String, Object> payload) {
        if ("POOL_SET".equals(actionType)) {
            if (!hasAuth("study:self")) throw new BizException(403, "当前账号缺少学习权限（study:self）");
            guard.assertQuestionsReadable(toLongList(payload.get("questionIds")));
            return;
        }
        if ("OPS_DELETE".equals(actionType) && List.of("tag", "tag-category").contains(String.valueOf(payload.get("kind")))) {
            // 我的标签为个人命名空间数据：任何登录用户可操作自己的，下方按 uid 严格校验归属
            return;
        }
        if ("OPS_DELETE".equals(actionType) && "daily-line".equals(String.valueOf(payload.get("kind")))) {
            Map<String, Object> row = mustRow("studio_daily_line", requiredLong(payload, "id"));
            String owner = row.get("uid") == null ? "" : String.valueOf(row.get("uid"));
            if (owner.isEmpty()) {
                if (!hasAuth("content:write") && !hasAuth("system:admin")) {
                    throw new BizException(403, "全站公共句库的句子仅内容管理员可删除");
                }
            } else {
                if (!hasAuth("study:self")) throw new BizException(403, "当前账号缺少学习权限（study:self）");
                assertOwnUidRow("studio_daily_line", requiredLong(payload, "id"), CurrentUser.uidOrNull(), "私有句子");
            }
            return;
        }
        if ("OPS_DELETE".equals(actionType) && "daily-category".equals(String.valueOf(payload.get("kind")))) {
            // 句子分类为「我的分类」个人命名空间：仅本人可删自己的分类（含 uid='' 系统模板行与他人行一律禁止）
            if (!hasAuth("study:self")) throw new BizException(403, "当前账号缺少学习权限（study:self）");
            assertOwnUidRow("studio_daily_category", requiredLong(payload, "id"), CurrentUser.uidOrNull(), "个人分类");
            return;
        }
        String curUid = CurrentUser.uidOrNull();
        if ("FAV_UNSTAR".equals(actionType)) {
            if (!hasAuth("study:self") && !hasAuth("content:read") && !hasAuth("content:write")) {
                throw new BizException(403, "当前账号缺少学习权限（study:self）");
            }
            List<Long> qids = toLongList(payload.get("questionIds"));
            if (qids.isEmpty()) throw new BizException("请先选择题目");
            guard.assertQuestionsReadable(qids);
            return;
        }
        switch (actionType) {
            case "FAV_ITEM_REMOVE" -> {
                assertOwnUidRow("studio_fav_folder", requiredLong(payload, "folderId"), curUid, "收藏夹");
                return;
            }
            case "FAV_FOLDER_DELETE" -> {
                assertOwnUidRow("studio_fav_folder", requiredLong(payload, "id"), curUid, "收藏夹");
                return;
            }
            case "NOTE_DELETE" -> {
                if (!hasAuth("study:self") && !hasAuth("content:read") && !hasAuth("content:write")) {
                    throw new BizException(403, "当前账号缺少学习权限（study:self）");
                }
                assertOwnUidRow("studio_note", requiredLong(payload, "id"), curUid, "笔记");
                return;
            }
            default -> {
            }
        }
        // 用户私有容器动作：允许 library:own 或 content:write 发起，但目标必须本人私有（SYSTEM 目标仍需 content:write）
        switch (actionType) {
            case "BANK_DELETE" -> {
                if (!hasContainerPerm()) throw new BizException(403, "当前账号缺少题库管理权限（library:own）");
                List<Long> ids = toLongList(payload.get("ids") != null ? payload.get("ids") : payload.get("bankIds"));
                if (ids.isEmpty()) throw new BizException(400, "请先指定要删除的题库");
                assertContainerTargetsWritable("studio_bank", ids, "题库");
                Long wrongCnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_bank WHERE kind='WRONG' AND id IN (" + placeholders(ids.size()) + ")", Long.class, ids.toArray());
                if (wrongCnt != null && wrongCnt > 0) throw new BizException(400, "错题库已锁定，不可删除");
                return;
            }
            case "BANK_ITEM_ADD", "BANK_ITEM_REMOVE" -> {
                if (!hasContainerPerm()) throw new BizException(403, "当前账号缺少题库管理权限（library:own）");
                assertContainerTargetsWritable("studio_bank", List.of(requiredLong(payload, "bankId")), "题库");
                if ("BANK_ITEM_ADD".equals(actionType)) {
                    List<Long> qids = toLongList(payload.get("questionIds"));
                    guard.assertQuestionsReadable(qids);
                    guard.assertQuestionsBankCompatible(requiredLong(payload, "bankId"), qids);
                    guard.assertQuestionsSingleBank(requiredLong(payload, "bankId"), qids);
                }
                return;
            }
            case "BANK_MOVE" -> {
                if (!hasContainerPerm()) throw new BizException(403, "当前账号缺少题库管理权限（library:own）");
                assertContainerTargetsWritable("studio_bank", List.of(requiredLong(payload, "targetBankId")), "目标题库");
                if (payload.get("sourceBankId") != null) {
                    assertContainerTargetsWritable("studio_bank", List.of(Long.valueOf(String.valueOf(payload.get("sourceBankId")))), "来源题库");
                }
                List<Long> qids = toLongList(payload.get("questionIds"));
                guard.assertQuestionsReadable(qids);
                guard.assertQuestionsBankCompatible(requiredLong(payload, "targetBankId"), qids);
                return;
            }
            case "VIEW_GROUP_DELETE" -> {
                if (!hasContainerPerm()) throw new BizException(403, "当前账号缺少分组管理权限（library:own）");
                List<Long> gids = toLongList(payload.get("groupIds") != null ? payload.get("groupIds") : payload.get("ids"));
                assertContainerTargetsWritable("studio_view_group", gids, "视图分组");
                return;
            }            case "GROUP_DELETE" -> {
                if (!hasContainerPerm()) throw new BizException(403, "当前账号缺少分组管理权限（library:own）");
                List<Long> gids = toLongList(payload.get("groupIds") != null ? payload.get("groupIds") : payload.get("ids"));
                assertContainerTargetsWritable("studio_bank_group", gids, "分组");
                return;
            }
            case "VIEW_DELETE" -> {
                if (!hasContainerPerm()) throw new BizException(403, "当前账号缺少视图管理权限（library:own）");
                List<Long> vids = toLongList(payload.get("ids") != null ? payload.get("ids") : payload.get("viewIds"));
                assertContainerTargetsWritable("studio_view_def", vids, "视图");
                return;
            }
            case "MOUNT_REMOVE" -> {
                if (!hasContainerPerm()) throw new BizException(403, "当前账号缺少视图管理权限（library:own）");
                assertContainerTargetsWritable("studio_view_def", List.of(requiredLong(payload, "viewId")), "视图");
                return;
            }
            case "QUESTION_DELETE" -> {
                // 题目彻底私有化后，所有题目均为归属人本人的 USER 私有题；他人的题由 assertQuestionWritable 统一拦截。
                if (!hasContainerPerm()) throw new BizException(403, "当前账号缺少题库管理权限（library:own），无法删除题目");
                List<Long> qids = toLongList(payload.get("questionIds"));
                if (qids.isEmpty()) throw new BizException(400, "请先指定要删除的题目");
                for (Long qid : new LinkedHashSet<>(qids)) guard.assertQuestionWritable(qid);
                return;
            }
            default -> {
            }
        }
        if (!hasAuth("content:write") && !hasAuth("system:admin")) {
            throw new BizException(403, "当前账号无内容写入权限（content:write），无法执行该操作");
        }
    }

    private boolean hasContainerPerm() {
        return hasAuth("library:own") || hasAuth("content:write") || hasAuth("system:admin");
    }

    /** 校验目标容器行确实存在且当前账号有权写入（USER 仅本人，SYSTEM 仅内容管理员 content:write 或系统管理员 system:admin）。 */
    private void assertContainerTargetsWritable(String table, List<Long> ids, String label) {
        if (ids == null || ids.isEmpty()) throw new BizException(400, "请先指定" + label);
        List<Long> distinct = ids.stream().distinct().toList();
        String in = "(" + placeholders(distinct.size()) + ")";
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, scope_type, uid FROM " + table + " WHERE id IN " + in, distinct.toArray());
        if (rows.size() < distinct.size()) throw new BizException(404, label + "不存在或已被删除");
        String uid = CurrentUser.uidOrNull();
        for (Map<String, Object> r : rows) {
            if ("SYSTEM".equals(String.valueOf(r.get("scope_type")))) {
                if (!hasAuth("content:write") && !hasAuth("system:admin")) {
                    throw new BizException(403, "公共" + label + "仅内容管理员可操作（需「公共内容维护」权限；系统管理员亦可）");
                }
            } else if (uid == null || !Objects.equals(String.valueOf(r.get("uid")), uid)) {
                throw new BizException(403, "只能操作本人的私有" + label);
            }
        }
    }

    private Map<String, Object> mustRow(String table, long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM " + table + " WHERE id=?", id);
        if (rows.isEmpty()) throw new BizException(404, "要删除的记录不存在或已被删除");
        return rows.get(0);
    }

    private void assertOwnUidRow(String table, long id, String uid, String label) {
        if (uid == null || uid.isBlank()) throw new BizException(401, "请先登录");
        Map<String, Object> r = mustRow(table, id);
        if (!Objects.equals(String.valueOf(r.get("uid")), uid)) {
            throw new BizException(403, "只能操作本人的私有" + label);
        }
    }

    private String[] describeOpsDelete(String kind, long id, Map<String, Object> impact) {
        switch (kind) {
            case "daily-line" -> {
                Map<String, Object> r = mustRow("studio_daily_line", id);
                String owner = r.get("uid") == null ? "" : String.valueOf(r.get("uid"));
                String brief = String.valueOf(r.get("text"));
                if (brief.length() > 40) brief = brief.substring(0, 40) + "…";
                Long dc = jdbc.queryForObject("SELECT COUNT(*) FROM studio_daily_draw WHERE line_id=?", Long.class, id);
                Long fc = jdbc.queryForObject("SELECT COUNT(*) FROM studio_daily_line_feedback WHERE line_id=?", Long.class, id);
                int drawCnt = dc == null ? 0 : dc.intValue();
                int feedbackCnt = fc == null ? 0 : fc.intValue();
                impact.put("drawCount", drawCnt);
                impact.put("feedbackCount", feedbackCnt);
                String detail = "引用它的 " + drawCnt + " 条历史抽取记录会解除句子关联并在页面重新出句（保留抽取次数与评语），"
                        + feedbackCnt + " 条核对意见会一并移除；30 分钟内撤回可完整恢复句子、抽取关联和核对意见。";
                if (owner.isEmpty()) {
                    return new String[]{"删除公共句库句子「" + brief + "」", "句子将从全站公共句库移除。" + detail};
                }
                assertOwnUidRow("studio_daily_line", id, CurrentUser.uidOrNull(), "私有句子");
                return new String[]{"删除我的私有句子「" + brief + "」", "只会从你的个人私有句库移除，不影响公共句库和其他人。" + detail};
            }
            case "daily-category" -> {
                Map<String, Object> r = mustRow("studio_daily_category", id);
                assertOwnUidRow("studio_daily_category", id, CurrentUser.uidOrNull(), "个人分类");
                Integer lineCnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_daily_line WHERE uid=? AND category_code=?",
                        Integer.class, String.valueOf(r.get("uid")), String.valueOf(r.get("code")));
                int cnt = lineCnt == null ? 0 : lineCnt;
                if (cnt > 0) {
                    throw new BizException("分类「" + r.get("label") + "」下还有你的 " + cnt + " 句私有句，不能直接删除；请先移出/清空其中句子，或仅关闭「我抽这一类」。");
                }
                return new String[]{"删除我的分类「" + r.get("label") + "」",
                        "只删除你自己的这个空分类，公共句和其他人的句子不受影响；删除后可在 30 分钟内通过右上角「撤回」完整恢复。"};
            }
            case "tag" -> {
                Map<String, Object> r = mustRow("studio_tag", id);
                String curUid = CurrentUser.uidOrNull();
                if (curUid == null || !curUid.equals(String.valueOf(r.get("uid")))) throw new BizException(403, "只能删除你自己标签管理里的标签，不能删除其他用户的标签");
                Integer useCnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_question_tag WHERE tag_id=? AND uid=?", Integer.class, id, curUid);
                impact.put("questionCount", useCnt == null ? 0 : useCnt);
                return new String[]{"删除我的标签「" + r.get("name") + "」（你有 " + (useCnt == null ? 0 : useCnt) + " 道题挂着它）", "只会从你本人的题目上移除这个标签（不删除题目，也不影响其他用户），可在 30 分钟内撤回恢复。"};
            }
            case "tag-category" -> {
                Map<String, Object> r = mustRow("studio_tag_category", id);
                String curUid = CurrentUser.uidOrNull();
                if (curUid == null || !curUid.equals(String.valueOf(r.get("uid")))) throw new BizException(403, "只能删除你自己标签管理里的标签分类，不能删除其他用户的标签分类");
                Integer tc = jdbc.queryForObject("SELECT COUNT(*) FROM studio_tag WHERE category_id=? AND uid=?", Integer.class, id, curUid);
                impact.put("tagCount", tc == null ? 0 : tc);
                return new String[]{"删除我的标签分类「" + r.get("name") + "」及其下 " + (tc == null ? 0 : tc) + " 个标签", "你在这个分类下的标签会一并从你的题目上移除，不影响其他用户；可在 30 分钟内撤回完整恢复。"};
            }
            case "file" -> {
                Map<String, Object> r = mustRow("studio_sys_file", id);
                return new String[]{"删除文件记录「" + r.get("original_name") + "」", "仅移除文件台账记录，磁盘物理文件保留不删，撤回后立即恢复完整可用。"};
            }
            default -> throw new BizException("不支持的删除类型：" + kind);
        }
    }

    private void applyOpsDelete(String kind, long id, Map<String, List<Map<String, Object>>> deleted, Map<String, List<Map<String, Object>>> updatedBefore) {
        switch (kind) {
            case "daily-line" -> {
                Map<String, Object> row = mustRow("studio_daily_line", id);
                String owner = row.get("uid") == null ? "" : String.valueOf(row.get("uid"));
                if (owner.isEmpty()) {
                    if (!hasAuth("content:write") && !hasAuth("system:admin")) throw new BizException(403, "全站公共句库的句子仅内容管理员可删除");
                } else {
                    assertOwnUidRow("studio_daily_line", id, CurrentUser.uid(), "私有句子");
                }
                // 抽取记录由外键 SET NULL 解除关联但保留历史，修改前 line_id 必须进快照；核对意见显式快照清理。
                snapshots.merge(updatedBefore, jdbc.queryForList("SELECT * FROM studio_daily_draw WHERE line_id=?", id), "studio_daily_draw");
                snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_daily_line_feedback WHERE line_id=?", id), "studio_daily_line_feedback");
                jdbc.update("DELETE FROM studio_daily_line_feedback WHERE line_id=?", id);
                snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_daily_line WHERE id=?", id), "studio_daily_line");
                jdbc.update("DELETE FROM studio_daily_line WHERE id=?", id);
            }
            case "daily-category" -> {
                Map<String, Object> r = mustRow("studio_daily_category", id);
                assertOwnUidRow("studio_daily_category", id, CurrentUser.uid(), "个人分类");
                Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_daily_line WHERE uid=? AND category_code=?",
                        Integer.class, String.valueOf(r.get("uid")), String.valueOf(r.get("code")));
                if (cnt != null && cnt > 0) throw new BizException("分类下仍有 " + cnt + " 句你的私有句，不能删除非空分类");
                snapshots.merge(deleted, List.of(r), "studio_daily_category");
                jdbc.update("DELETE FROM studio_daily_category WHERE id=?", id);
            }
            case "tag" -> {
                assertOwnUidRow("studio_tag", id, CurrentUser.uid(), "标签");
                snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_question_tag WHERE tag_id=?", id), "studio_question_tag");
                jdbc.update("DELETE FROM studio_question_tag WHERE tag_id=?", id);
                snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_tag WHERE id=?", id), "studio_tag");
                jdbc.update("DELETE FROM studio_tag WHERE id=?", id);
            }
            case "tag-category" -> {
                assertOwnUidRow("studio_tag_category", id, CurrentUser.uid(), "标签分类");
                List<Long> tids = jdbc.queryForList("SELECT id FROM studio_tag WHERE category_id=?", Long.class, id);
                if (!tids.isEmpty()) {
                    String in = inSql(tids);
                    snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_question_tag WHERE tag_id IN " + in, tids.toArray()), "studio_question_tag");
                    jdbc.update("DELETE FROM studio_question_tag WHERE tag_id IN " + in, tids.toArray());
                    snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_tag WHERE id IN " + in, tids.toArray()), "studio_tag");
                    jdbc.update("DELETE FROM studio_tag WHERE id IN " + in, tids.toArray());
                }
                snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_tag_category WHERE id=?", id), "studio_tag_category");
                jdbc.update("DELETE FROM studio_tag_category WHERE id=?", id);
            }
            case "file" -> {
                // 只删除台账行，保留物理文件，撤回即可完整恢复
                snapshots.merge(deleted, jdbc.queryForList("SELECT * FROM studio_sys_file WHERE id=?", id), "studio_sys_file");
                jdbc.update("DELETE FROM studio_sys_file WHERE id=?", id);
            }
            default -> throw new BizException("不支持的删除类型：" + kind);
        }
    }
}

