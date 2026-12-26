package com.kaoyan.studio.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vladsch.flexmark.html2md.converter.FlexmarkHtmlConverter;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.File;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.*;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 独立全量数据迁移器（纯 JDBC，不启动 Spring，避免任何启动播种干扰）。
 * 旧表（无前缀）只读；新表（studio_ 前缀）先 TRUNCATE 后写入，可重复执行。
 * 运行方式：java -Dloader.main=com.kaoyan.studio.migration.DataMigrationTool -cp <fat.jar> org.springframework.boot.loader.launch.JarLauncher
 */
public class DataMigrationTool {
    private static final ObjectMapper OM = new ObjectMapper();
    private static final FlexmarkHtmlConverter MD = FlexmarkHtmlConverter.builder().build();

    private static Connection conn;
    private static Path uploadDir;
    private static String aiSecret;
    private static final StringBuilder REPORT = new StringBuilder();
    private static final List<String> UNMAPPED = new ArrayList<>();

    // 核心映射表
    private static final Map<String, Long> roleIdMap = new HashMap<>();
    private static final Map<String, Long> subIdMap = new HashMap<>();
    private static final Map<String, Long> paperIdMap = new HashMap<>();     // legacyPaperId -> newId
    private static final Map<String, Long> paperBySubYear = new HashMap<>(); // "subject:year" -> newId
    private static final Map<String, String> paperTitleByLegacy = new HashMap<>();
    private static final Map<String, Long> qIdMap = new HashMap<>();         // qid -> newId
    private static final Map<String, BigDecimal> qMaxScore = new HashMap<>();
    private static final Map<String, Long> qPaperMap = new HashMap<>();      // qid -> newPaperId
    private static final Map<String, Long> oldBankToNew = new HashMap<>();
    private static final Map<String, Long> groupIdMap = new HashMap<>();
    private static final Map<String, Long> tagCatMap = new HashMap<>();
    private static final Map<String, Long> tagMap = new HashMap<>();
    private static final Map<String, String> tagNameByOldId = new HashMap<>();
    private static final Map<String, Long> viewIdMap = new HashMap<>();
    private static final Map<String, Long> dmIdMap = new HashMap<>();
    private static final Map<String, Long> dailyCatMap = new HashMap<>();
    private static final Map<String, Long> dailyLineMap = new HashMap<>();
    private static Long globalWrongBankId;
    private static String defaultUid = "u_mxwy9wt3";
    private static int svgExtractedCount = 0;

    public static void main(String[] args) throws Exception {
        String pwd = System.getenv("KAOYAN_DB_PASSWORD");
        if (args.length > 0 && !args[0].isBlank()) pwd = args[0];
        if (pwd == null || pwd.isBlank()) throw new IllegalStateException("缺少 KAOYAN_DB_PASSWORD");
        String uploadProp = System.getProperty("uploadDir", "E:/0/考研/智能体工作空间/kaoyan-studio/runtime/data/uploads");
        uploadDir = new File(uploadProp).toPath().toAbsolutePath();
        Files.createDirectories(uploadDir.resolve("migrated"));
        aiSecret = System.getProperty("aiSecret", "kaoyan-studio-local-dev-secret-2026");

        String url = "jdbc:mysql://127.0.0.1:3306/kaoyan?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai"
                + "&rewriteBatchedStatements=true&useServerPrepStmts=false&allowMultiQueries=true";
        try (Connection c = DriverManager.getConnection(url, "kaoyan", pwd)) {
            conn = c;
            conn.setAutoCommit(false);
            log("== 开始全量迁移 ==");
            clearStudioTables();

            migrateUsersAndRbac();
            migrateSubsystemsAndMenus();
            migratePapers();
            migrateQuestions();
            migrateBanksAndGroups();
            migrateTags();
            migrateAnswersAndMeta();
            migrateViewsAndMounts();
            migrateAiDomain();
            migrateModulesAndContent();
            verifyAndReport();

            conn.commit();
            Path reportPath = new File("E:/0/考研/智能体工作空间/kaoyan-studio/docs/migration-report.txt").toPath();
            Files.writeString(reportPath, REPORT.toString(), StandardCharsets.UTF_8);
            System.out.println("===MIGRATION_SUCCESS===");
        } catch (Exception e) {
            System.err.println("MIGRATION FAILED, rollback: " + e.getMessage());
            try { if (conn != null) conn.rollback(); } catch (Exception ignored) {}
            e.printStackTrace();
            Files.writeString(new File("E:/0/考研/智能体工作空间/kaoyan-studio/docs/migration-report.txt").toPath(),
                    REPORT + "\nFAILED: " + e, StandardCharsets.UTF_8);
            System.exit(1);
        }
    }

    // ---------------- 0. 清表 ----------------
    private static void clearStudioTables() throws Exception {
        exec("SET FOREIGN_KEY_CHECKS=0");
        List<String> tables = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT table_name FROM information_schema.tables WHERE table_schema='kaoyan' AND table_name LIKE 'studio\\_%'")) {
            while (rs.next()) {
                String t = rs.getString(1);
                if (!"studio_flyway_schema_history".equals(t)
                        && !"studio_ai_prompt".equals(t)
                        && !"studio_ai_prompt_version".equals(t)) {
                    tables.add(t);
                }
            }
        }
        for (String t : tables) exec("TRUNCATE TABLE `" + t + "`");
        exec("SET FOREIGN_KEY_CHECKS=1");
        conn.commit();
        log("已清空并重置自增 " + tables.size() + " 张业务新表（保留 Flyway 历史与新提示词槽位）");
    }

    // ---------------- 1. 账号与 RBAC ----------------
    private static void migrateUsersAndRbac() throws Exception {
        for (Map<String, Object> r : read("SELECT * FROM roles")) {
            long id = insertAndGetId("INSERT INTO studio_sys_role(code,name,descr,builtin,sort_order) VALUES(?,?,?,?,?)",
                    s(r, "code"), s(r, "name"), s(r, "descr"), b(r.get("builtin")), 0);
            roleIdMap.put(s(r, "code"), id);
        }
        batchInsert("INSERT IGNORE INTO studio_sys_permission(code,grp,descr) VALUES(?,?,?)", read("SELECT * FROM permissions"), r -> new Object[]{
                s(r, "code"), s(r, "grp"), s(r, "descr")
        });

        Map<String, Map<String, Object>> creds = new HashMap<>();
        for (Map<String, Object> r : read("SELECT * FROM user_credentials")) creds.put(s(r, "user_id"), r);

        List<Object[]> userRows = new ArrayList<>();
        for (Map<String, Object> u : read("SELECT * FROM users")) {
            String uid = s(u, "id");
            if (uid == null) continue;
            Map<String, Object> cred = creds.get(uid);
            String hash = cred != null ? s(cred, "password_hash") : "";
            if (hash == null) hash = "";
            if (hash.startsWith("{bcrypt}")) hash = hash.substring(8);
            String status = s(u, "status");
            status = status == null ? "ACTIVE" : status.toUpperCase(Locale.ROOT);
            userRows.add(new Object[]{uid, s(u, "username"), hash, s(u, "display_name"), null, status,
                    cred != null ? i(cred.get("must_change")) : 0, ts(u.get("created_at")), ts(u.get("updated_at"))});
            if ("owner".equals(s(u, "username"))) defaultUid = uid;
        }
        execBatch("INSERT INTO studio_sys_user(id,username,password_hash,display_name,email,status,must_change,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?)", userRows);

        List<Object[]> urRows = new ArrayList<>();
        for (Map<String, Object> r : read("SELECT * FROM user_roles")) {
            Long rid = roleIdMap.get(s(r, "role_code"));
            if (rid != null && s(r, "user_id") != null) urRows.add(new Object[]{s(r, "user_id"), rid});
        }
        execBatch("INSERT IGNORE INTO studio_sys_user_role(user_id,role_id) VALUES(?,?)", urRows);

        List<Object[]> rpRows = new ArrayList<>();
        for (Map<String, Object> r : read("SELECT * FROM role_permissions")) {
            Long rid = roleIdMap.get(s(r, "role_code"));
            String pc = s(r, "permission_code", "perm_code", "code");
            if (rid != null && pc != null) rpRows.add(new Object[]{rid, pc});
        }
        execBatch("INSERT IGNORE INTO studio_sys_role_permission(role_id,permission_code) VALUES(?,?)", rpRows);
        conn.commit();
        log("账号/RBAC 完成：用户 " + userRows.size() + "，角色 " + roleIdMap.size());
    }

    // ---------------- 2. 子系统与菜单 ----------------
    private static void migrateSubsystemsAndMenus() throws Exception {
        List<Map<String, Object>> subs = read("SELECT * FROM subsystem");
        Set<String> codes = new HashSet<>();
        for (Map<String, Object> r : subs) {
            String key = s(r, "subsystem_key");
            if (key == null || !codes.add(key)) continue;
            long id = insertAndGetId("INSERT INTO studio_subsystem(parent_id,code,name,short_name,icon,color,descr,visibility,uid,status,sort_order,settings_json) VALUES(NULL,?,?,?,?,?,?, 'PUBLIC', NULL, 'ACTIVE', ?, ?)",
                    key, s(r, "label"), s(r, "short"), "Folder", s(r, "color"), s(r, "descr"), i(r.get("sort_order")), jsonStr(r.get("settings")));
            subIdMap.put(key, id);
        }
        for (String k : List.of("408", "math", "eng", "global")) {
            if (!subIdMap.containsKey(k)) {
                long id = insertAndGetId("INSERT INTO studio_subsystem(code,name,short_name,icon,color,descr,visibility,status,sort_order) VALUES(?,?,?,'Folder','#224D48','迁移兜底空间','PUBLIC','ACTIVE',99)",
                        k, switch (k) { case "408" -> "计算机 408"; case "math" -> "数学"; case "eng" -> "英语"; default -> "公共工作区"; }, k);
                subIdMap.put(k, id);
            }
        }

        Map<String, Long> groupNodeMap = new HashMap<>();
        Map<String, Long> groupSubMap = new HashMap<>();
        for (Map<String, Object> g : read("SELECT * FROM menu_group ORDER BY sort_order")) {
            String gk = s(g, "group_key");
            String subj = s(g, "subject");
            Long subId = (subj != null && subIdMap.containsKey(subj)) ? subIdMap.get(subj) : subIdMap.get("global");
            long nid = insertAndGetId("INSERT INTO studio_menu_node(subsystem_id,parent_id,title,short_label,icon,view_key,node_type,hidden,sort_order,config_json) VALUES(?,NULL,?,?,'Menu',NULL,'GROUP',?,?,?)",
                    subId, s(g, "label"), null, i(g.get("hidden")), i(g.get("sort_order")), toJson(Map.of("groupKey", str(gk))));
            groupNodeMap.put(gk, nid);
            groupSubMap.put(gk, subId);
        }

        List<Map<String, Object>> items = read("SELECT * FROM menu_item ORDER BY depth, sort_order");
        Map<String, Long> itemNodeMap = new HashMap<>();
        // 多次遍历处理父子 item 顺序不确定的情况
        Set<String> pending = new HashSet<>();
        for (Map<String, Object> m : items) pending.add(s(m, "item_key"));
        for (int pass = 0; pass < 5 && !pending.isEmpty(); pass++) {
            List<Map<String, Object>> snapshot = new ArrayList<>(items);
            for (Map<String, Object> m : snapshot) {
                String ik = s(m, "item_key");
                if (!pending.contains(ik)) continue;
                String pk = s(m, "parent_key");
                String gk = s(m, "group_key");
                Long parentId = null;
                if (pk != null && itemNodeMap.containsKey(pk)) parentId = itemNodeMap.get(pk);
                else if (pk != null && groupNodeMap.containsKey(pk)) parentId = groupNodeMap.get(pk);
                else if (gk != null && groupNodeMap.containsKey(gk)) parentId = groupNodeMap.get(gk);
                else if (pk != null && pending.contains(pk)) continue; // 等下一轮

                Long subId = gk != null ? groupSubMap.get(gk) : null;
                if (subId == null && parentId != null) {
                    Long sid = queryLong("SELECT subsystem_id FROM studio_menu_node WHERE id=" + parentId);
                    subId = sid;
                }
                if (subId == null) subId = subIdMap.get("global");
                long nid = insertAndGetId("INSERT INTO studio_menu_node(subsystem_id,parent_id,title,short_label,icon,view_key,node_type,hidden,sort_order,config_json) VALUES(?,?,?,?,?,?,?,?,?,?)",
                        subId, parentId, s(m, "label"), s(m, "short_label"), iconOrDefault(s(m, "icon")), s(m, "view_key"),
                        i(m.get("folder")) == 1 ? "GROUP" : "PAGE", i(m.get("hidden")), i(m.get("sort_order")),
                        toJson(Map.of("itemKey", str(ik), "legacyViewKey", str(s(m, "view_key")))));
                itemNodeMap.put(ik, nid);
                pending.remove(ik);
            }
        }
        for (String ik : pending) {
            Map<String, Object> m = items.stream().filter(x -> ik.equals(s(x, "item_key"))).findFirst().get();
            insertAndGetId("INSERT INTO studio_menu_node(subsystem_id,parent_id,title,icon,view_key,node_type,hidden,sort_order) VALUES(?,?,?,?,?,'PAGE',?,?)",
                    subIdMap.get("global"), groupNodeMap.values().stream().findFirst().orElse(null), s(m, "label"), iconOrDefault(s(m, "icon")), s(m, "view_key"), i(m.get("hidden")), i(m.get("sort_order")));
        }
        conn.commit();
        log("子系统/菜单完成：子系统 " + subIdMap.size() + "，菜单节点 " + (groupNodeMap.size() + itemNodeMap.size()));
    }

    // ---------------- 3. 试卷（自增ID + 随机code，年份仅普通属性） ----------------
    private static void migratePapers() throws Exception {
        for (Map<String, Object> p : read("SELECT * FROM paper ORDER BY year, title")) {
            String legacy = s(p, "paper_id");
            String subj = s(p, "subject");
            Integer year = p.get("year") == null ? null : i(p.get("year"));
            String code = "p-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
            String title = s(p, "title");
            Map<String, Object> extra = parseMap(s(p, "extra"));
            extra.put("legacyPaperId", legacy);
            extra.put("legacySubject", subj);
            long id = insertAndGetId("INSERT INTO studio_paper(code,title,year,category,headline,full_score,q_count,score_rule_json,extra_json,view_key) VALUES(?,?,?,?,?,?,?,?,?,NULL)",
                    code, title, year, subj != null ? subj : "", s(p, "headline"), dec(p.get("full"), "150"), i(p.get("q_count")),
                    jsonStr(p.get("scores")), toJson(extra));
            paperIdMap.put(legacy, id);
            if (year != null && subj != null) paperBySubYear.put(subj + ":" + year, id);
            paperTitleByLegacy.put(legacy, title);
        }
        conn.commit();
        log("试卷迁移完成（全新自增ID+随机code，年份不作ID）：" + paperIdMap.size() + " 卷");
    }

    // ---------------- 4. 题目（HTML→MD + 原卷SVG提取） ----------------
    private static void migrateQuestions() throws Exception {
        List<Map<String, Object>> qs = read("SELECT * FROM question ORDER BY qid");
        List<Object[]> batch = new ArrayList<>();
        for (Map<String, Object> q : qs) {
            String qid = s(q, "qid");
            String stemMd = htmlToMdWithSvg(s(q, "stem"), qid);
            String ansMd = htmlToMdWithSvg(s(q, "answer"), qid + "-ans");
            String anaMd = htmlToMdWithSvg(s(q, "analysis"), qid + "-ana");

            Map<String, Object> meta = parseMap(s(q, "extra"));
            meta.remove("svg"); // 铁律：清除 AI 伪 SVG，原卷无图不补伪图
            String legacyPaper = s(q, "paper_id");
            meta.put("legacyPaperId", legacyPaper);
            meta.put("legacySubject", s(q, "subject"));

            Object modulesObj = meta.remove("modules");
            String modulesJson = modulesObj != null ? toJson(modulesObj) : "{}";

            BigDecimal maxScore = dec(q.get("max_score"), "2");
            qMaxScore.put(qid, maxScore);
            Long pid = paperIdMap.get(legacyPaper);
            if (pid != null) qPaperMap.put(qid, pid);
            String sourceNote = legacyPaper != null && paperTitleByLegacy.containsKey(legacyPaper) ? paperTitleByLegacy.get(legacyPaper) : "";

            batch.add(new Object[]{
                    qid, normQType(s(q, "q_type")), s(q, "section"), s(q, "part"), s(q, "sub"),
                    s(q, "chapter_id"), s(q, "book"), maxScore, stemMd, jsonStr(q.get("opts")),
                    ansMd, anaMd, "[]", modulesJson, toJson(meta), sourceNote, q.get("qrev") == null ? 1L : l(q.get("qrev")),
                    ts(q.get("created_at")), ts(q.get("updated_at"))
            });
        }
        execBatch("INSERT INTO studio_question(qid,q_type,section,part,sub_no,chapter_name,book_name,max_score,stem_md,opts_json,answer_md,analysis_md,figures_json,modules_json,meta_json,source_note,qrev,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", batch);
        for (Map<String, Object> r : read("SELECT id, qid FROM studio_question")) {
            qIdMap.put(s(r, "qid"), l(r.get("id")));
        }
        conn.commit();
        log("题目迁移完成：" + qIdMap.size() + " 道，提取原卷 SVG 为独立图片 " + svgExtractedCount + " 个（无 AI 伪 SVG）");
    }

    // ---------------- 5. 题库与展示分组（全局唯一错题库） ----------------
    private static void migrateBanksAndGroups() throws Exception {
        // 展示分组按 uid+name 去重
        for (Map<String, Object> g : read("SELECT * FROM pool_group ORDER BY sort_order")) {
            String key = s(g, "group_id");
            String uid = s(g, "uid") != null ? s(g, "uid") : defaultUid;
            Long exist = queryLong("SELECT id FROM studio_bank_group WHERE uid='" + esc(uid) + "' AND name='" + esc(s(g, "name")) + "'");
            long gid = exist != null ? exist : insertAndGetId("INSERT INTO studio_bank_group(uid,name,color,collapsed,sort_order) VALUES(?,?,?,?,?)",
                    uid, s(g, "name"), "#224D48", i(g.get("collapsed")), i(g.get("sort_order")));
            groupIdMap.put(key, gid);
        }

        globalWrongBankId = insertAndGetId("INSERT INTO studio_bank(code,name,kind,group_id,paper_id,color,descr,builtin,sort_order) VALUES('global-wrong','错题库','WRONG',NULL,NULL,'#B03A2E','全局唯一错题库：自动汇总判错题目，支持手动移入、移出与多入口复现',1,0)", new Object[0]);

        Map<String, Long> mapGroupByBank = new HashMap<>();
        for (Map<String, Object> m : read("SELECT * FROM pool_bank_group_map")) {
            Long gid = groupIdMap.get(s(m, "group_id"));
            if (gid != null) mapGroupByBank.putIfAbsent(s(m, "bank_id"), gid);
        }

        List<Map<String, Object>> banks = read("SELECT * FROM pool_bank ORDER BY sort_order, name");
        Set<Long> paperAssigned = new HashSet<>();
        for (Map<String, Object> b : banks) {
            String oldId = s(b, "bank_id");
            String kind = s(b, "kind");
            if ("wrong".equalsIgnoreCase(kind)) {
                oldBankToNew.put(oldId, globalWrongBankId);
                continue;
            }
            Long pid = paperIdMap.get(s(b, "paper_id"));
            String newKind;
            if ("paper".equalsIgnoreCase(kind)) newKind = "PAPER";
            else newKind = "CUSTOM";
            if (pid != null && !paperAssigned.add(pid)) {
                // 同一试卷若有多余题库，作为自建库避免唯一 paper_id 冲突
                if ("PAPER".equals(newKind)) newKind = "CUSTOM";
            }
            long newBankId = insertAndGetId("INSERT INTO studio_bank(code,name,kind,group_id,paper_id,color,descr,builtin,sort_order) VALUES(?,?,?,?,?,?,?,?,?)",
                    "bk-" + UUID.randomUUID().toString().substring(0, 8), s(b, "name"), newKind,
                    mapGroupByBank.get(oldId), "PAPER".equals(newKind) ? pid : null,
                    s(b, "color") != null ? s(b, "color") : "#224D48", s(b, "descr"), i(b.get("builtin")), i(b.get("sort_order")));
            oldBankToNew.put(oldId, newBankId);
        }

        List<Object[]> itemRows = new ArrayList<>();
        Set<String> seenBi = new HashSet<>();
        for (Map<String, Object> it : read("SELECT * FROM pool_bank_item ORDER BY sort_no")) {
            Long nb = oldBankToNew.get(s(it, "bank_id"));
            Long nq = qIdMap.get(s(it, "qid"));
            if (nb == null || nq == null) continue;
            if (!seenBi.add(nb + ":" + nq)) continue;
            if (i(it.get("excluded")) == 1) continue;
            itemRows.add(new Object[]{nb, nq, i(it.get("sort_no")) == 0 ? seenBi.size() * 10 : i(it.get("sort_no")), defaultUid});
        }
        execBatch("INSERT IGNORE INTO studio_bank_item(bank_id,question_id,sort_order,created_by) VALUES(?,?,?,?)", itemRows);
        conn.commit();
        log("题库迁移完成：题库总数 " + queryLong("SELECT COUNT(*) FROM studio_bank") + "（WRONG=1 全局唯一），成员关系 " + itemRows.size());
    }

    // ---------------- 6. 标签 ----------------
    private static void migrateTags() throws Exception {
        for (Map<String, Object> c : read("SELECT * FROM tag_category ORDER BY sort_order")) {
            String cidStr = String.valueOf(c.get("category_id"));
            String name = s(c, "name");
            Long nc = tagCatMap.get(name);
            if (nc == null) {
                nc = insertAndGetId("INSERT INTO studio_tag_category(name,color,sort_order) VALUES(?,?,?)", name, s(c, "color"), i(c.get("sort_order")));
                tagCatMap.put(name, nc);
            }
            tagCatMap.put("OLD:" + cidStr, nc);
        }
        Map<String, Long> tagByCatAndName = new HashMap<>();
        for (Map<String, Object> t : read("SELECT * FROM tag ORDER BY sort_order")) {
            Long nc = tagCatMap.get("OLD:" + s(t, "category_id"));
            if (nc == null) {
                nc = insertAndGetId("INSERT INTO studio_tag_category(name,color,sort_order) VALUES('通用标签','#224D48',99)");
            }
            String name = s(t, "name");
            Long tid = tagByCatAndName.get(nc + ":" + name);
            if (tid == null) {
                tid = insertAndGetId("INSERT INTO studio_tag(category_id,name,sort_order) VALUES(?,?,?)", nc, name, i(t.get("sort_order")));
                tagByCatAndName.put(nc + ":" + name, tid);
            }
            String oldTid = s(t, "tag_id");
            tagMap.put(oldTid, tid);
            tagNameByOldId.put(oldTid, name);
        }

        List<Object[]> links = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        // 来源1：question.extra.tags / qtags.json 文档
        for (Map<String, Object> row : read("SELECT qid, extra FROM question")) {
            Long qid = qIdMap.get(s(row, "qid"));
            if (qid == null) continue;
            Map<String, Object> extra = parseMap(s(row, "extra"));
            for (String key : List.of("tags", "tagIds")) {
                Object arr = extra.get(key);
                if (arr instanceof List<?> list) {
                    for (Object el : list) addTagLink(links, seen, qid, String.valueOf(el));
                }
            }
        }
        for (Map<String, Object> d : read("SELECT body FROM documents WHERE doc_key LIKE '%qtags.json'")) {
            try {
                JsonNode root = OM.readTree((String) d.get("body"));
                JsonNode rootNode = root.has("items") && root.path("items").isObject() ? root.path("items") : root;
                rootNode.fields().forEachRemaining(e -> {
                    String qid = e.getKey();
                    Long newQid = qIdMap.get(qid);
                    if (newQid == null && qid.contains(":")) newQid = qIdMap.get(qid.substring(qid.indexOf(':') + 1));
                    if (newQid == null) return;
                    JsonNode val = e.getValue();
                    if (val.isArray()) for (JsonNode x : val) addTagLink(links, seen, newQid, x.asText());
                    else if (val.isObject()) {
                        if (val.hasNonNull("chapterId")) addTagLink(links, seen, newQid, val.get("chapterId").asText());
                        if (val.has("tags") && val.get("tags").isArray())
                            for (JsonNode x : val.get("tags")) addTagLink(links, seen, newQid, x.asText());
                    }
                });
            } catch (Exception ignored) {}
        }
        execBatch("INSERT IGNORE INTO studio_question_tag(question_id,tag_id) VALUES(?,?)", links);
        conn.commit();
        log("标签迁移完成：标签类别 " + queryLong("SELECT COUNT(*) FROM studio_tag_category") + "，标签 " + queryLong("SELECT COUNT(*) FROM studio_tag") + "，题签关联 " + links.size());
    }

    private static void addTagLink(List<Object[]> links, Set<String> seen, Long qid, String tagRef) {
        Long tid = tagMap.get(tagRef);
        if (tid == null) {
            try {
                List<Long> byName = jdbcQueryLongList("SELECT t.id FROM studio_tag t WHERE t.name='" + esc(tagRef) + "' LIMIT 1");
                if (!byName.isEmpty()) tid = byName.get(0);
            } catch (Exception ignored) {}
        }
        if (tid != null && seen.add(qid + ":" + tid)) links.add(new Object[]{qid, tid});
    }

    // ---------------- 7. 首刷档案 + 错题池 + 个人元数据 ----------------
    private static void migrateAnswersAndMeta() throws Exception {
        List<Object[]> recs = new ArrayList<>();
        List<Object[]> metas = new ArrayList<>();
        Map<String, String> tagNotes = new HashMap<>();
        for (Map<String, Object> a : read("SELECT * FROM question_answer")) {
            String qidStr = s(a, "qid");
            Long qid = qIdMap.get(qidStr);
            if (qid == null) continue;
            String uid = s(a, "uid");
            if (uid == null) continue;
            BigDecimal got = dec(a.get("got_score"), "0");
            BigDecimal max = qMaxScore.getOrDefault(qidStr, new BigDecimal("2"));
            recs.add(new Object[]{uid, qid, qPaperMap.get(qidStr), got, max, i(a.get("is_ok")),
                    s(a, "user_answer"), s(a, "user_ans_html"), jsonStr(a.get("review")), jsonStr(a.get("loss")),
                    jsonStr(a.get("fix")), htmlToPlainMd(s(a, "solution")), htmlToPlainMd(s(a, "note")), ts(a.get("updated_at"))});

            String tagNote = s(a, "tag_note");
            if (tagNote != null && !tagNote.isBlank()) tagNotes.put(uid + ":" + qid, tagNote);
            int isOk = i(a.get("is_ok"));
            int poolOut = i(a.get("pool_out"));
            metas.add(new Object[]{uid, qid, i(a.get("starred")), tagNote, s(a, "chapter_override"),
                    isOk == 0 ? 1 : 0, poolOut});
        }
        execBatch("INSERT INTO studio_answer_record(uid,question_id,paper_id,got_score,max_score,is_ok,user_answer,user_ans_html,review_json,loss_json,fix_json,solution_md,note_md,judged_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)", recs);

        // 合并已有 meta 避免 (uid,question_id) 冲突
        Map<String, Object[]> metaByKey = new HashMap<>();
        for (Object[] m : metas) metaByKey.put(m[0] + ":" + m[1], m);
        execBatch("INSERT INTO studio_question_user_meta(uid,question_id,starred,personal_note,chapter_override,in_pool,pool_manual_out) VALUES(?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE starred=VALUES(starred), personal_note=COALESCE(VALUES(personal_note),personal_note), in_pool=VALUES(in_pool), pool_manual_out=VALUES(pool_manual_out)",
                new ArrayList<>(metaByKey.values()));

        // 时长统计（question_time）
        List<Object[]> timeLogs = new ArrayList<>();
        for (Map<String, Object> t : read("SELECT * FROM question_time")) {
            String bk = s(t, "bucket_key");
            Long qid = bk != null ? qIdMap.get(bk) : null;
            timeLogs.add(new Object[]{s(t, "uid"), qid, i(t.get("total_seconds")), "legacy"});
        }
        execBatch("INSERT INTO studio_study_time_log(uid,question_id,seconds,source) VALUES(?,?,?,?)", timeLogs);

        List<Object[]> ps = new ArrayList<>();
        for (Map<String, Object> p : read("SELECT * FROM paper_score")) {
            Long pid = resolvePaperId(s(p, "paper_id"));
            if (pid != null) ps.add(new Object[]{s(p, "uid"), pid, dec(p.get("earned"), "0"), ts(p.get("graded_at"))});
        }
        execBatch("INSERT INTO studio_paper_score(uid,paper_id,earned,graded_at) VALUES(?,?,?,?) ON DUPLICATE KEY UPDATE earned=VALUES(earned)", ps);

        conn.commit();
        log("判卷/错题池完成：首刷档案 " + recs.size() + "，用户题目元数据 " + metaByKey.size() + "（其中判错入池 " + recs.stream().filter(r -> Integer.valueOf(0).equals(r[5])).count() + "）");
    }

    // ---------------- 8. 视图与挂载 ----------------
    private static void migrateViewsAndMounts() throws Exception {
        for (Map<String, Object> v : read("SELECT * FROM view ORDER BY view_key")) {
            String vk = s(v, "view_key");
            if (vk == null) continue;
            String subj = s(v, "subject");
            Long subId = subj != null ? subIdMap.get(subj) : null;
            Long pid = resolvePaperId(s(v, "paper_id"), subj);
            Map<String, Object> cfg = new LinkedHashMap<>();
            for (String k : List.of("render", "layout", "blocks", "selector", "mount", "purpose", "origin", "review_state")) {
                Object val = v.get(k);
                if (val != null) cfg.put(k, val instanceof String s2 ? parseJsonOrStr(s2) : val);
            }
            if (s(v, "descr") != null) cfg.put("descr", s(v, "descr"));
            cfg.put("legacyPaperId", s(v, "paper_id"));
            long vid = insertAndGetId("INSERT INTO studio_view_def(view_key,name,icon,renderer,kind,subsystem_id,paper_id,config_json,enabled,sort_order,created_by) VALUES(?,?,'LayoutGrid',?,?,?,?,?,1,?,?)",
                    vk, s(v, "label"), pid != null ? "paper" : "mounted", pid != null ? "PAPER" : "MOUNT", subId, pid, toJson(cfg), i(v.get("rev")) + i(v.get("class_version")), s(v, "created_by"));
            viewIdMap.put(vk, vid);
        }

        // 给没有考试视图的试卷自动补一个 exam 视图并挂同名库
        for (Map.Entry<String, Long> e : paperIdMap.entrySet()) {
            Long pid = e.getValue();
            Integer cnt = toIntObj(jdbcVal("SELECT COUNT(*) FROM studio_view_def WHERE paper_id=" + pid));
            if (cnt == null || cnt == 0) {
                String title = paperTitleByLegacy.getOrDefault(e.getKey(), "试卷 " + pid);
                String vk = "exam-" + pid;
                long vid = insertAndGetId("INSERT INTO studio_view_def(view_key,name,icon,renderer,kind,subsystem_id,paper_id,config_json,enabled,sort_order) VALUES(?,?,'FileText','paper','PAPER',NULL,?,?,1,100)",
                        vk, title + " · 研习", pid, "{\"autoCreated\":true}");
                viewIdMap.put(vk, vid);
                Long pb = queryLong("SELECT id FROM studio_bank WHERE paper_id=" + pid);
                if (pb != null) jdbcUpdate("INSERT IGNORE INTO studio_view_bank(view_id,bank_id,sort_order) VALUES(?,?,0)", vid, pb);
            }
        }

        // 挂载迁移
        List<Object[]> vbRows = new ArrayList<>();
        List<Object[]> vqRows = new ArrayList<>();
        Set<String> vbSeen = new HashSet<>(), vqSeen = new HashSet<>();
        for (Map<String, Object> m : read("SELECT * FROM view_bank_mount")) {
            Long vid = viewIdMap.get(s(m, "view_key"));
            if (vid == null) continue;
            for (String bid : jsonStrList(m.get("bank_ids"))) {
                Long nb = oldBankToNew.get(bid);
                if (nb != null && vbSeen.add(vid + ":" + nb)) vbRows.add(new Object[]{vid, nb, vbRows.size() * 10});
            }
            for (String qid : jsonStrList(m.get("direct_qids"))) {
                Long nq = qIdMap.get(qid);
                if (nq != null && vqSeen.add(vid + ":" + nq)) vqRows.add(new Object[]{vid, nq, vqRows.size() * 10});
            }
        }
        // 试卷视图若还没有挂载同名库，自动挂载同名试卷库
        for (Map<String, Object> v : read("SELECT id, paper_id FROM studio_view_def WHERE paper_id IS NOT NULL")) {
            Long vid = ((Number) v.get("id")).longValue();
            Long pid = ((Number) v.get("paper_id")).longValue();
            List<Long> bks = jdbcLongList("SELECT id FROM studio_bank WHERE paper_id=" + pid);
            for (Long bk : bks) {
                Integer c = toIntObj(jdbcVal("SELECT COUNT(*) FROM studio_view_bank WHERE view_id=" + vid + " AND bank_id=" + bk));
                if (c == null || c == 0) {
                    jdbcUpdate("INSERT IGNORE INTO studio_view_bank(view_id,bank_id,sort_order) VALUES(?,?,?)", vid, bk, (vbRows.size() + 1) * 10);
                }
            }
        }
        execBatch("INSERT IGNORE INTO studio_view_bank(view_id,bank_id,sort_order) VALUES(?,?,?)", vbRows);
        execBatch("INSERT IGNORE INTO studio_view_question(view_id,question_id,sort_order) VALUES(?,?,?)", vqRows);

        // 复现四态（从 reproduce_instance_progress，state 归一化）
        List<Object[]> ds = new ArrayList<>();
        Map<String, Object[]> dmap = new HashMap<>();
        for (Map<String, Object> r : read("SELECT * FROM reproduce_instance_progress")) {
            Long qid = qIdMap.get(s(r, "qid"));
            if (qid == null) continue;
            String st = s(r, "state");
            if (st != null) st = st.toUpperCase(Locale.ROOT);
            if (!Set.of("UNSEEN", "OK", "WRONG", "SKIP").contains(st)) {
                st = "OK".equals(st) || "PASS".equals(st) ? "OK" : "NONE".equals(st) ? "UNSEEN" : st.contains("RIGHT") ? "OK" : "UNSEEN";
            }
            String uid = s(r, "uid");
            if (uid == null) continue;
            dmap.put(uid + ":" + qid, new Object[]{uid, qid, st});
        }
        ds.addAll(dmap.values());
        execBatch("INSERT INTO studio_drill_state(uid,question_id,state) VALUES(?,?,?) ON DUPLICATE KEY UPDATE state=VALUES(state)", ds);
        conn.commit();
        log("视图与挂载完成：视图 " + viewIdMap.size() + "，整库挂载 " + vbRows.size() + "，直挂题 " + vqRows.size() + "，复现状态 " + ds.size());
    }

    // ---------------- 9. AI 域 ----------------
    private static void migrateAiDomain() throws Exception {
        // 提供商
        String providersJson = docBody("ai-providers.json");
        String configJson = docBody("ai-config.json");
        int provCount = 0;
        try {
            if (providersJson != null) {
                JsonNode root = OM.readTree(providersJson);
                String active = root.path("active").asText("deepseek");
                Iterator<Map.Entry<String, JsonNode>> it = root.path("providers").fields();
                int sort = 0;
                while (it.hasNext()) {
                    Map.Entry<String, JsonNode> e = it.next();
                    JsonNode p = e.getValue();
                    String base = p.path("base").asText(p.path("baseUrl").asText("https://api.deepseek.com"));
                    String key = p.path("apiKey").asText("");
                    String model = p.path("model").asText("deepseek-chat");
                    String name = "deepseek".equals(e.getKey()) ? "DeepSeek 官方" : e.getKey();
                    jdbcUpdate("INSERT INTO studio_ai_provider(uid,name,base_url,api_key_cipher,model,enabled,is_active,sort_order) VALUES(NULL,?,?,?,?,1,?,?)",
                            name, base, encrypt(key), model, e.getKey().equals(active) ? 1 : 0, sort++);
                    provCount++;
                }
            } else if (configJson != null) {
                JsonNode c = OM.readTree(configJson);
                jdbcUpdate("INSERT INTO studio_ai_provider(uid,name,base_url,api_key_cipher,model,enabled,is_active,sort_order) VALUES(NULL,'DeepSeek',?,?,?,1,1,0)",
                        c.path("base").asText("https://api.deepseek.com"), encrypt(c.path("apiKey").asText("")), c.path("model").asText("deepseek-chat"));
                provCount++;
            }
        } catch (Exception ex) {
            log("AI 提供商迁移警告：" + ex.getMessage());
        }

        // 旧 ai_prompt 自定义版本作为新版本追加到同 slot_key（保留新系统内置提示词槽位）
        for (Map<String, Object> p : read("SELECT * FROM ai_prompt")) {
            String slot = s(p, "slot_key");
            String content = s(p, "content");
            if (slot == null || content == null) continue;
            Long pid = toLongObj(jdbcVal("SELECT id FROM studio_ai_prompt WHERE slot_key=?", slot));
            if (pid == null) {
                pid = insertAndGetId("INSERT INTO studio_ai_prompt(slot_key,title) VALUES(?,?)", slot, slot);
            }
            Integer maxV = toIntObj(jdbcVal("SELECT COALESCE(MAX(version_no),0) FROM studio_ai_prompt_version WHERE prompt_id=" + pid));
            long vid = insertAndGetId("INSERT INTO studio_ai_prompt_version(prompt_id,version_no,content,note,created_by) VALUES(?,?,?,?,?)",
                    pid, (maxV == null ? 0 : maxV) + 1, content, "旧系统提示词迁移", s(p, "updated_by"));
            jdbcUpdate("UPDATE studio_ai_prompt SET current_version_id=? WHERE id=? AND current_version_id IS NULL", vid, pid);
        }

        // AI 解析版本（documents 中 aiq/*.json）
        List<Map<String, Object>> docs = read("SELECT doc_key, body FROM documents WHERE doc_key LIKE '%aiq/%' AND doc_key NOT LIKE '%_keys%'");
        int verCount = 0;
        Set<String> seenVer = new HashSet<>();
        Map<String, Long> mathByCanon = new HashMap<>();
        for (Map<String, Object> r : read("SELECT id, qid FROM studio_question WHERE qid LIKE 'M-%'")) {
            String mq = s(r, "qid");
            java.util.regex.Matcher mm = java.util.regex.Pattern.compile("M-(\\d{4})-(?:选择|填空|解答)(\\d+)").matcher(mq);
            if (mm.matches()) mathByCanon.putIfAbsent("math-" + mm.group(1) + "-" + Integer.parseInt(mm.group(2)), ((Number) r.get("id")).longValue());
        }
        for (Map<String, Object> d : docs) {
            String body = (String) d.get("body");
            try {
                JsonNode root = OM.readTree(body);
                String qidStr = root.path("qid").asText("");
                if (qidStr.isEmpty()) {
                    String key = s(d, "doc_key");
                    qidStr = key.substring(key.lastIndexOf('/') + 1).replace(".json", "");
                }
                Long qid = qIdMap.get(qidStr);
                if (qid == null && qidStr.startsWith("math-")) {
                    String[] ps = qidStr.split("-");
                    if (ps.length == 3 && ps[2].matches("\\d+")) qid = mathByCanon.get("math-" + ps[1] + "-" + Integer.parseInt(ps[2]));
                }
                if (qid == null) {
                    UNMAPPED.add("AI解析题目不存在 qid=" + qidStr + " doc=" + s(d, "doc_key"));
                    continue;
                }
                String activeId = root.path("active").asText("v1");
                JsonNode versions = root.path("versions");
                if (!versions.isArray()) continue;
                for (JsonNode v : versions) {
                    String vidCode = v.path("id").asText("v1");
                    String dedupKey = qid + ":" + vidCode;
                    if (!seenVer.add(dedupKey)) vidCode = vidCode + "-" + Integer.toHexString(body.hashCode() & 0xffff);
                    List<Map<String, Object>> mdBlocks = convertAiBlocks(v.path("blocks"));
                    if (mdBlocks.isEmpty()) continue;
                    Long existVer = queryLong("SELECT COUNT(*) FROM studio_ai_answer_version WHERE question_id=" + qid + " AND (version_code='" + esc(vidCode) + "' OR version_code LIKE '" + esc(vidCode) + "-________' AND CHAR_LENGTH(version_code)=" + (vidCode.length() + 5) + ")");
                    if (existVer != null && existVer > 0) continue;
                    LocalDateTime createdAt = LocalDateTime.now();
                    if (v.hasNonNull("at")) {
                        try { createdAt = LocalDateTime.ofInstant(Instant.parse(v.get("at").asText()), java.time.ZoneId.of("Asia/Shanghai")); }
                        catch (Exception ignored) {}
                    }
                    jdbcUpdate("INSERT INTO studio_ai_answer_version(question_id,version_code,label,model,scope_json,blocks_json,is_active,created_by,created_at) VALUES(?,?,?,?,?,?,?,?,?)",
                            qid, vidCode, v.path("label").asText("AI 解析"), v.path("model").asText(""), jsonStr(v.path("scope").isMissingNode() ? null : v.path("scope").toString()),
                            OM.writeValueAsString(mdBlocks), v.path("id").asText("v1").equals(activeId) ? 1 : 0,
                            v.path("model").asText("ai"), ts(createdAt));
                    verCount++;
                }
            } catch (Exception ex) {
                UNMAPPED.add("AI解析解析异常 doc=" + s(d, "doc_key") + " err=" + ex.getMessage());
            }
        }

        // ai_task 迁移
        List<Object[]> tasks = new ArrayList<>();
        Set<String> tSeen = new HashSet<>();
        for (Map<String, Object> t : read("SELECT * FROM ai_task")) {
            String tc = s(t, "task_id");
            if (tc == null || !tSeen.add(tc)) continue;
            String st = s(t, "state");
            tasks.add(new Object[]{tc, qIdMap.get(s(t, "qid")), "CARD", st != null ? st.toUpperCase(Locale.ROOT) : "DONE", s(t, "model"), defaultUid, i(t.get("steps")), i(t.get("finished_steps")), jsonStr(t.get("detail")), s(t, "created_by"), ts(t.get("created_at")), ts(t.get("started_at")), ts(t.get("finished_at"))});
        }
        execBatch("INSERT INTO studio_ai_task(task_code,question_id,kind,state,model,uid,total_steps,finished_steps,detail_json,created_by,created_at,started_at,finished_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                new ArrayList<>(tasks));

        // agent_session → 会话与消息
        List<Object[]> msgs = new ArrayList<>();
        for (Map<String, Object> s : read("SELECT * FROM agent_session")) {
            String uid = s(s, "uid");
            if (uid == null || queryLong("SELECT COUNT(*) FROM studio_sys_user WHERE id='" + esc(uid) + "'") == 0) uid = defaultUid;
            Long sid = insertAndGetId("INSERT INTO studio_ai_chat_session(uid,title,created_at,updated_at) VALUES(?,?,?,?)",
                    uid, s(s, "title") != null ? s(s, "title") : "迁移会话", ts(s.get("created_at")), ts(s.get("updated_at")));
            try {
                JsonNode arr = OM.readTree(String.valueOf(s.get("messages")));
                if (arr.isArray()) {
                    for (JsonNode m : arr) {
                        String role = m.path("role").asText("user");
                        if (!Set.of("user", "assistant", "system").contains(role)) role = "user";
                        String content = m.path("content").asText(m.path("text").asText(""));
                        if (!content.isEmpty()) msgs.add(new Object[]{sid, role, content, ts(s.get("created_at"))});
                    }
                }
            } catch (Exception ignored) {}
        }
        execBatch("INSERT INTO studio_ai_chat_message(session_id,role,content,created_at) VALUES(?,?,?,?)", msgs);
        conn.commit();
        log("AI 域完成：提供商 " + provCount + "，AI 解析版本 " + verCount + "，任务 " + tasks.size() + "，会话消息 " + msgs.size() + "，未映射记录 " + UNMAPPED.size() + " 条（见报告）");
    }

    private static List<Map<String, Object>> convertAiBlocks(JsonNode blocks) throws Exception {
        List<Map<String, Object>> out = new ArrayList<>();
        if (blocks == null || blocks.isNull()) return out;
        List<JsonNode> nodes = new ArrayList<>();
        if (blocks.isArray()) blocks.forEach(nodes::add); else nodes.add(blocks);

        for (JsonNode n : nodes) {
            if (n.has("layout") && n.path("layout").isArray()) {
                for (JsonNode slot : n.path("layout")) {
                    String md = slotToMarkdown(slot);
                    if (!md.isBlank()) {
                        out.add(Map.of("type", "markdown", "title", slot.path("title").asText("解析"), "content", md));
                    }
                }
            } else {
                String md = slotToMarkdown(n);
                if (!md.isBlank()) {
                    out.add(Map.of("type", "markdown", "title", n.path("title").asText(n.path("key").asText("AI 解析")), "content", md));
                }
            }
        }
        return out;
    }

    private static String normalizeSvgHtml(String rawSvg) {
        if (rawSvg == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?i)viewBox=\"([0-9]+)\"").matcher(rawSvg);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String d = m.group(1);
            String vb = d;
            if (d.length() == 7) vb = "0 0 " + d.substring(0, 3) + " " + d.substring(3);
            else if (d.length() == 8) vb = d.charAt(0) + " " + d.charAt(1) + " " + d.substring(2, 5) + " " + d.substring(5);
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement("viewBox=\"" + vb + "\""));
        }
        m.appendTail(sb);
        return sb.toString().replaceAll("(?i)\\s(width|height)=\"[0-9.]+(px)?\"", "").replace("<svg ", "<svg style=\"max-width:100%;height:auto;display:block;margin:8px auto\" ");
    }

    private static String slotToMarkdown(JsonNode slot) {
        StringBuilder sb = new StringBuilder();
        if (slot.hasNonNull("svg") && !slot.path("svg").asText().isBlank()) sb.append(normalizeSvgHtml(slot.get("svg").asText())).append("\n\n");
        if (slot.hasNonNull("html")) {
            String h = slot.get("html").asText();
            sb.append(h.contains("<svg") ? normalizeSvgHtml(h) : htmlToPlainMd(h)).append("\n\n");
        }
        if (slot.hasNonNull("md")) sb.append(slot.get("md").asText()).append("\n\n");
        if (slot.hasNonNull("markdown")) sb.append(slot.get("markdown").asText()).append("\n\n");
        if (slot.hasNonNull("text")) sb.append(slot.get("text").asText()).append("\n\n");
        if (slot.has("rich") && slot.get("rich").isObject()) {
            JsonNode r = slot.get("rich");
            if (r.hasNonNull("cond")) sb.append("**核心条件**：").append(r.get("cond").asText()).append("\n\n");
            if (r.has("steps") && r.get("steps").isArray()) {
                int i = 1;
                for (JsonNode st : r.get("steps")) sb.append(i++).append(". ").append(st.asText()).append("\n");
                sb.append("\n");
            }
            if (r.hasNonNull("table")) sb.append(htmlToPlainMd(r.get("table").asText())).append("\n\n");
            if (r.hasNonNull("opt") || r.hasNonNull("opts")) {
                JsonNode o = r.hasNonNull("opt") ? r.get("opt") : r.get("opts");
                if (o.isObject()) {
                    o.fields().forEachRemaining(e -> sb.append("- **").append(e.getKey()).append("**：").append(e.getValue().asText()).append("\n"));
                    sb.append("\n");
                }
            }
        }
        if (slot.has("blocks") && slot.path("blocks").isArray()) {
            try {
                for (Map<String, Object> sub : convertAiBlocks(slot.path("blocks"))) sb.append(sub.get("content")).append("\n\n");
            } catch (Exception ignored) {}
        }
        return sb.toString().replaceAll("\n{3,}", "\n\n").trim();
    }

    // ---------------- 10. 模块/知识库/资料/每日一句/审计 ----------------
    private static void migrateModulesAndContent() throws Exception {
        Map<String, Long> cardModMap = new HashMap<>();
        for (Map<String, Object> m : read("SELECT * FROM card_module ORDER BY sort_order")) {
            String key = s(m, "card_module_key");
            long id = insertAndGetId("INSERT INTO studio_card_module(code,slot,title,descr,tone,color,is_fixed,enabled_by_default,is_multiple,sort_order,preset_md) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    key, s(m, "slot"), s(m, "title"), s(m, "descr"), s(m, "tone"), s(m, "color"), i(m.get("is_fixed")), i(m.get("enabled_by_default")) == 1, i(m.get("is_multiple")), i(m.get("sort_order")), htmlToPlainMd(s(m, "preset_html")));
            cardModMap.put(key, id);
        }
        List<Object[]> cmf = new ArrayList<>();
        for (Map<String, Object> f : read("SELECT * FROM card_module_field ORDER BY sort_order")) {
            Long mid = cardModMap.get(s(f, "card_module_key"));
            if (mid != null) cmf.add(new Object[]{mid, s(f, "field_key"), s(f, "label"), i(f.get("field_rows")), s(f, "placeholder"), s(f, "hint"),
                    i(f.get("wide")), i(f.get("mono")), i(f.get("required")), i(f.get("fallback")), i(f.get("sort_order"))});
        }
        execBatch("INSERT INTO studio_card_module_field(module_id,field_key,label,rows_count,placeholder,hint,wide,mono,required,fallback,sort_order) VALUES(?,?,?,?,?,?,?,?,?,?,?)", cmf);

        for (Map<String, Object> m : read("SELECT * FROM data_module")) {
            String key = s(m, "module_key");
            Map<String, Object> cfg = new LinkedHashMap<>();
            cfg.put("listConf", parseJsonOrStr(s(m, "list_conf")));
            cfg.put("sortConf", parseJsonOrStr(s(m, "sort_conf")));
            cfg.put("subject", s(m, "subject"));
            long mid = insertAndGetId("INSERT INTO studio_data_module(code,title,short_name,descr,icon,id_prefix,title_field,config_json,record_seq,deleted_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    key, s(m, "title"), s(m, "short"), s(m, "descr"), iconOrDefault(s(m, "icon")), s(m, "id_prefix"), s(m, "title_field"), toJson(cfg), l(m.get("record_seq")) == null ? 0L : l(m.get("record_seq")), ts(m.get("deleted_at")), ts(m.get("updated_at")));
            dmIdMap.put(key, mid);
        }
        List<Object[]> dmf = new ArrayList<>();
        for (Map<String, Object> f : read("SELECT * FROM data_module_field ORDER BY sort_order")) {
            Long mid = dmIdMap.get(s(f, "module_key"));
            if (mid != null) dmf.add(new Object[]{mid, s(f, "field_key"), s(f, "label"), s(f, "field_type"), i(f.get("required")), nullableInt(f.get("max_len")), nullableInt(f.get("min_val")), i(f.get("is_unique")), jsonStr(f.get("default_json")), s(f, "group_label"), s(f, "hint"), jsonStr(f.get("options")), i(f.get("sort_order"))});
        }
        execBatch("INSERT INTO studio_data_module_field(module_id,field_key,label,field_type,required,max_len,min_val,is_unique,default_json,group_label,hint,options_json,sort_order) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)", dmf);

        List<Object[]> dmr = new ArrayList<>();
        for (Map<String, Object> r : read("SELECT * FROM data_module_record ORDER BY sort_order")) {
            Long mid = dmIdMap.get(s(r, "module_key"));
            if (mid != null) dmr.add(new Object[]{mid, s(r, "record_id"), jsonStr(r.get("body")), l(r.get("sort_order")), ts(r.get("created_at")), ts(r.get("updated_at"))});
        }
        execBatch("INSERT INTO studio_data_module_record(module_id,record_key,body_json,sort_order,created_at,updated_at) VALUES(?,?,?,?,?,?)", dmr);

        List<Object[]> kb = new ArrayList<>();
        for (Map<String, Object> k : read("SELECT * FROM kb_doc")) {
            String uid = s(k, "owner_uid");
            if (uid == null || uid.isBlank()) uid = s(k, "created_by");
            if (uid == null || queryLong("SELECT COUNT(*) FROM studio_sys_user WHERE id='" + esc(uid) + "'") == 0) uid = defaultUid;
            String content = s(k, "content");
            String md = content != null && (content.contains("<p") || content.contains("<div")) ? htmlToPlainMd(content) : (content != null ? content : "");
            kb.add(new Object[]{s(k, "space_key") != null ? s(k, "space_key") : "default", uid, s(k, "title"), s(k, "category"), md, i(k.get("pinned")), ts(k.get("created_at")), ts(k.get("updated_at"))});
        }
        execBatch("INSERT INTO studio_kb_doc(space_key,uid,title,category,content_md,pinned,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?)", kb);

        for (Map<String, Object> p : read("SELECT * FROM profile")) {
            String uid = s(p, "account_id");
            if (uid == null || queryLong("SELECT COUNT(*) FROM studio_sys_user WHERE id='" + esc(uid) + "'") == 0) uid = defaultUid;
            jdbcUpdate("INSERT INTO studio_profile(user_id,name,gender,birthday,phone,email,city,hometown,school,major,degree,grade,target_school,target_major,target_region,target_type,target_code,exam_name,exam_date,prep_start,exam_room,daily_goal_hours,daily_goal_qs,subjects_json,extra_json) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE name=VALUES(name)",
                    uid, s(p, "name"), s(p, "gender"), p.get("birthday"), s(p, "phone"), s(p, "email"), s(p, "city"), s(p, "hometown"), s(p, "school"), s(p, "major"), s(p, "degree"), s(p, "grade"),
                    s(p, "target_school"), s(p, "target_major"), s(p, "target_region"), s(p, "target_type"), s(p, "target_code"), s(p, "exam_name"), p.get("exam_date"), p.get("prep_start"), s(p, "exam_room"),
                    p.get("daily_goal_hours"), p.get("daily_goal_qs"), jsonStr(p.get("subjects")), jsonStr(p.get("extra")));
        }

        for (Map<String, Object> c : read("SELECT * FROM daily_category ORDER BY sort_order")) {
            int enabledVal = i(c.get("enabled")) == 0 ? 0 : 1;
            long cid = insertAndGetId("INSERT INTO studio_daily_category(code,label,work,kind,enabled,sort_order,comment_enabled,comment,descr) VALUES(?,?,?,?,?,?,?,?,?)",
                    s(c, "cat_key"), s(c, "label"), s(c, "work"), s(c, "kind"), enabledVal, i(c.get("sort_order")), i(c.get("comment_enabled")), s(c, "comment"), s(c, "descr"));
            dailyCatMap.put(s(c, "cat_key"), cid);
        }
        for (Map<String, Object> l : read("SELECT * FROM daily_line")) {
            Long cid = dailyCatMap.get(s(l, "cat_key"));
            if (cid == null) continue;
            long lid = insertAndGetId("INSERT INTO studio_daily_line(category_id,text,character_name,source,note) VALUES(?,?,?,?,?)",
                    cid, s(l, "text"), s(l, "character_name"), s(l, "source"), s(l, "note"));
            dailyLineMap.put(s(l, "line_id"), lid);
        }
        List<Object[]> dq = new ArrayList<>();
        for (Map<String, Object> q : read("SELECT * FROM daily_quote_day")) {
            Long cid = dailyCatMap.get(s(q, "cat_key"));
            if (cid == null || q.get("day_date") == null) continue;
            dq.add(new Object[]{q.get("day_date"), cid, dailyLineMap.get(s(q, "line_id")), s(q, "text"), s(q, "comment"), i(q.get("verified"))});
        }
        execBatch("INSERT IGNORE INTO studio_daily_quote_day(day_date,category_id,line_id,text,comment,verified) VALUES(?,?,?,?,?,?)", dq);

        List<Object[]> audit = new ArrayList<>();
        for (Map<String, Object> a : read("SELECT * FROM audit_logs ORDER BY id DESC LIMIT 5000")) {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("detail", s(a, "detail"));
            detail.put("ua", s(a, "ua"));
            detail.put("result", s(a, "result"));
            audit.add(new Object[]{s(a, "actor_id"), s(a, "actor_name"), s(a, "action") != null ? s(a, "action") : "legacy", null, s(a, "target"), toJson(detail), s(a, "ip"), ts(a.get("created_at"))});
        }
        execBatch("INSERT INTO studio_audit_log(uid,username,action,target_type,target_id,detail_json,ip,created_at) VALUES(?,?,?,?,?,?,?,?)", audit);

        conn.commit();
        log("运维与内容域完成：题卡模块 " + cardModMap.size() + "（字段 " + cmf.size() + "），数据模块 " + dmIdMap.size() + "（记录 " + dmr.size() + "），知识库 " + kb.size() + "，每日一句分类 " + dailyCatMap.size() + " 句子 " + dailyLineMap.size() + "，审计 " + audit.size());
    }

    // ---------------- 核对与报告 ----------------
    private static void verifyAndReport() throws Exception {
        log("\n== 迁移后核对 ==");
        checkCount("题目总数", "SELECT COUNT(*) FROM question", "SELECT COUNT(*) FROM studio_question");
        checkCount("试卷总数", "SELECT COUNT(*) FROM paper", "SELECT COUNT(*) FROM studio_paper");
        checkCount("用户总数", "SELECT COUNT(*) FROM users", "SELECT COUNT(*) FROM studio_sys_user");
        checkCount("首刷作答记录", "SELECT COUNT(*) FROM question_answer", "SELECT COUNT(*) FROM studio_answer_record");
        checkCount("试卷题库+自建题库", "SELECT COUNT(*) FROM pool_bank WHERE kind<>'wrong'", "SELECT COUNT(*) FROM studio_bank WHERE kind<>'WRONG'");

        Long wrongCount = queryLong("SELECT COUNT(*) FROM studio_bank WHERE kind='WRONG'");
        log("全局错题库唯一性：kind='WRONG' 数量 = " + wrongCount + (wrongCount == 1 ? " [PASS]" : " [FAIL]"));

        Long svgLeftInStem = queryLong("SELECT COUNT(*) FROM studio_question WHERE stem_md LIKE '%<svg%'");
        Long mdImgs = queryLong("SELECT COUNT(*) FROM studio_question WHERE stem_md LIKE '%![%' OR stem_md LIKE '%](/uploads/%')");
        log("题干残留 <svg> 标签数 = " + svgLeftInStem + "（应为 0，已全部转外部图片）；含图片链接的题目数 = " + mdImgs + "；独立 SVG 文件数 = " + svgExtractedCount);

        Long paperIdLikeYear = queryLong("SELECT COUNT(*) FROM studio_paper WHERE code = CAST(year AS CHAR) OR code LIKE '%-200%' OR code LIKE '%-202%'");
        log("试卷 code 与年份绑定检查异常数 = " + paperIdLikeYear + "（应为 0）");

        Long globalWrongMembers = queryLong("SELECT COUNT(DISTINCT question_id) FROM (" +
                "SELECT question_id FROM studio_question_user_meta WHERE in_pool=1 AND pool_manual_out=0" +
                " UNION SELECT question_id FROM studio_bank_item WHERE bank_id=" + globalWrongBankId + ") t");
        log("全局唯一错题库实际成员题数 = " + globalWrongMembers + "（旧 is_ok=0 题数 = " + queryLong("SELECT COUNT(*) FROM question_answer WHERE is_ok=0") + "）");

        // 题卡铁律核查
        Long multiFallback = queryLong("SELECT COUNT(*) FROM (SELECT m.slot FROM studio_card_module m JOIN studio_card_module_field f ON f.module_id=m.id WHERE m.slot<>'' GROUP BY m.slot HAVING SUM(f.fallback)=0) t");
        log("题卡槽位缺少兜底字段数量 = " + multiFallback + "（旧数据铁律校验）");

        if (!UNMAPPED.isEmpty()) {
            log("\n未映射/异常明细（前 30 条，共 " + UNMAPPED.size() + " 条）：");
            UNMAPPED.stream().limit(30).forEach(u -> REPORT.append("  - ").append(u).append("\n"));
        }
        log("== 全部核对项输出完毕 ==");
    }

    private static void checkCount(String label, String oldSql, String newSql) throws Exception {
        Long oc = queryLong(oldSql), nc = queryLong(newSql);
        log(label + "：旧 " + oc + " → 新 " + nc + " " + (Objects.equals(oc, nc) ? "[PASS]" : "[DIFF-需说明]"));
    }

    // ---------------- 通用工具 ----------------
    private static String htmlToMdWithSvg(String html, String qidHint) {
        if (html == null || html.isBlank()) return "";
        if (!html.contains("<svg") && !html.contains("<SVG")) return htmlToPlainMd(html);
        try {
            Document doc = Jsoup.parseBodyFragment(html);
            doc.outputSettings().syntax(Document.OutputSettings.Syntax.html);
            List<Element> svgs = new ArrayList<>();
            doc.select("svg").forEach(svgs::add);
            int idx = 0;
            for (Element svg : svgs) {
                idx++;
                if (!svg.hasAttr("xmlns")) svg.attr("xmlns", "http://www.w3.org/2000/svg");
                String safeName = Integer.toHexString((qidHint + "-" + idx).hashCode() & 0x7fffffff) + "-" + (System.nanoTime() % 100000) + ".svg";
                Path file = uploadDir.resolve("migrated").resolve(safeName);
                Files.writeString(file, svg.outerHtml(), StandardCharsets.UTF_8);
                svgExtractedCount++;

                Element img = new Element("img");
                img.attr("src", "/uploads/migrated/" + safeName);
                img.attr("alt", "原卷图示");
                Element parent = svg.parent();
                if (parent != null && "div".equalsIgnoreCase(parent.tagName()) && parent.text().isBlank()
                        && parent.select("svg").size() == 1) {
                    parent.replaceWith(img);
                } else {
                    svg.replaceWith(img);
                }
            }
            return cleanMd(MD.convert(doc.body().html()));
        } catch (Exception e) {
            return htmlToPlainMd(html);
        }
    }

    private static String htmlToPlainMd(String html) {
        if (html == null || html.isBlank()) return "";
        if (!html.contains("<")) return html.trim();
        try {
            Document doc = Jsoup.parseBodyFragment(html);
            return cleanMd(MD.convert(doc.body().html()));
        } catch (Exception e) {
            return html.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
        }
    }

    private static String cleanMd(String s) {
        if (s == null) return "";
        return s.replace("\r\n", "\n").replaceAll("\n{3,}", "\n\n").trim();
    }

    private static List<Map<String, Object>> read(String sql) throws Exception {
        List<Map<String, Object>> list = new ArrayList<>();
        try (Statement st = conn.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
            st.setFetchSize(1000);
            try (ResultSet rs = st.executeQuery(sql)) {
                ResultSetMetaData md = rs.getMetaData();
                int cols = md.getColumnCount();
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    for (int i = 1; i <= cols; i++) m.put(md.getColumnLabel(i).toLowerCase(Locale.ROOT), rs.getObject(i));
                    list.add(m);
                }
            }
        }
        return list;
    }

    private static long insertAndGetId(String sql, Object... args) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            for (int i = 0; i < args.length; i++) setParam(ps, i + 1, args[i]);
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) {
                if (rs.next()) return rs.getLong(1);
            }
        }
        throw new IllegalStateException("未返回自增主键：" + sql);
    }

    private static void execBatch(String sql, List<Object[]> rows) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int cnt = 0;
            for (Object[] row : rows) {
                for (int i = 0; i < row.length; i++) setParam(ps, i + 1, row[i]);
                ps.addBatch();
                if (++cnt % 500 == 0) ps.executeBatch();
            }
            ps.executeBatch();
        }
    }

    private static void batchInsert(String sql, List<Map<String, Object>> rows, java.util.function.Function<Map<String, Object>, Object[]> fn) throws Exception {
        List<Object[]> arr = new ArrayList<>();
        for (Map<String, Object> r : rows) arr.add(fn.apply(r));
        execBatch(sql, arr);
    }

    private static void setParam(PreparedStatement ps, int idx, Object v) throws Exception {
        if (v instanceof Boolean b) ps.setBoolean(idx, b);
        else ps.setObject(idx, v);
    }

    private static void exec(String sql) throws Exception {
        try (Statement st = conn.createStatement()) { st.execute(sql); }
    }

    private static Long queryLong(String sql) throws Exception {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : null;
        }
    }

    private static List<Long> jdbcQueryLongList(String sql) throws Exception {
        List<Long> out = new ArrayList<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) out.add(rs.getLong(1));
        }
        return out;
    }

    private static String s(Map<String, Object> m, String... keys) {
        for (String k : keys) {
            Object v = m.get(k.toLowerCase(Locale.ROOT));
            if (v != null) return String.valueOf(v);
        }
        return null;
    }

    private static int i(Object v) {
        if (v == null) return 0;
        if (v instanceof Boolean b) return b ? 1 : 0;
        if (v instanceof Number n) return n.intValue();
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? 0 : (int) Double.parseDouble(s);
    }

    private static Integer nullableInt(Object v) { return v == null ? null : i(v); }

    private static Long l(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        try { return Long.valueOf(String.valueOf(v)); } catch (Exception e) { return null; }
    }

    private static BigDecimal dec(Object v, String def) {
        if (v == null) return new BigDecimal(def);
        try { return new BigDecimal(String.valueOf(v)); } catch (Exception e) { return new BigDecimal(def); }
    }

    private static Object ts(Object v) {
        if (v == null) return null;
        if (v instanceof Timestamp t) return t;
        if (v instanceof LocalDateTime t) return Timestamp.valueOf(t);
        if (v instanceof java.util.Date d) return new Timestamp(d.getTime());
        try { return Timestamp.valueOf(LocalDateTime.parse(String.valueOf(v).replace('T', ' ').substring(0, 19))); } catch (Exception e) { return null; }
    }

    private static String normQType(String t) {
        if (t == null) return "choice";
        if (Set.of("choice", "fill", "essay").contains(t)) return t;
        return t.contains("选") ? "choice" : t.contains("填") ? "fill" : "essay";
    }

    private static String iconOrDefault(String icon) {
        if (icon == null || icon.isBlank() || icon.length() > 40) return "Circle";
        return icon;
    }

    private static String str(String s) { return s == null ? "" : s; }

    private static String b(Object v) { return i(v) == 1 ? "1" : "0"; }

    private static String esc(String s) { return s == null ? "" : s.replace("'", "''"); }

    private static String jsonStr(Object v) {
        if (v == null) return null;
        if (v instanceof String s2) return s2.isBlank() ? null : s2;
        return toJson(v);
    }

    private static String toJson(Object v) {
        try { return OM.writeValueAsString(v); } catch (Exception e) { return "{}"; }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseMap(String s) {
        if (s == null || s.isBlank()) return new LinkedHashMap<>();
        try { return OM.readValue(s, LinkedHashMap.class); } catch (Exception e) { return new LinkedHashMap<>(); }
    }

    private static Object parseJsonOrStr(String s) {
        if (s == null || s.isBlank()) return null;
        try { return OM.readValue(s, Object.class); } catch (Exception e) { return s; }
    }

    private static List<String> jsonStrList(Object v) {
        if (v == null) return List.of();
        try {
            List<String> out = new ArrayList<>();
            OM.readTree(String.valueOf(v)).forEach(n -> out.add(n.asText()));
            return out;
        } catch (Exception e) { return List.of(); }
    }

    private static String docBody(String suffix) throws Exception {
        List<Map<String, Object>> r = read("SELECT body FROM documents WHERE doc_key LIKE '%" + suffix + "' LIMIT 1");
        return r.isEmpty() ? null : (String) r.get(0).get("body");
    }

    private static Long resolvePaperId(String raw) { return resolvePaperId(raw, null); }

    private static Long resolvePaperId(String raw, String subj) {
        if (raw == null || raw.isBlank()) return null;
        if (paperIdMap.containsKey(raw)) return paperIdMap.get(raw);
        if (subj != null && subj.length() > 0 && paperBySubYear.containsKey(subj + ":" + raw)) return paperBySubYear.get(subj + ":" + raw);
        for (Map.Entry<String, Long> e : paperIdMap.entrySet()) {
            if (e.getKey().endsWith("-" + raw)) return e.getValue();
        }
        return null;
    }

    private static Object jdbcVal(String sql, Object... args) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) setParam(ps, i + 1, args[i]);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getObject(1) : null; }
        }
    }
    private static List<Long> jdbcLongList(String sql) throws Exception {
        List<Long> out = new ArrayList<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) out.add(rs.getLong(1));
        }
        return out;
    }
    private static void jdbcUpdate(String sql, Object... args) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) setParam(ps, i + 1, args[i]);
            ps.executeUpdate();
        }
    }
    private static Long toLongObj(Object o) { return o == null ? null : ((Number) o).longValue(); }
    private static Integer toIntObj(Object o) { return o == null ? null : ((Number) o).intValue(); }
    private static String encrypt(String plain) {
        if (plain == null || plain.isEmpty()) return "";
        try {
            byte[] key = MessageDigest.getInstance("SHA-256").digest(aiSecret.getBytes(StandardCharsets.UTF_8));
            byte[] iv = new byte[12];
            new SecureRandom().nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            byte[] enc = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] all = new byte[iv.length + enc.length];
            System.arraycopy(iv, 0, all, 0, iv.length);
            System.arraycopy(enc, 0, all, iv.length, enc.length);
            return Base64.getEncoder().encodeToString(all);
        } catch (Exception e) { return ""; }
    }

    private static void log(String msg) {
        REPORT.append(msg).append("\n");
        System.out.println(msg);
    }
}
