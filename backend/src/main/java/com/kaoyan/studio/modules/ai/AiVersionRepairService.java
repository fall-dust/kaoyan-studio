package com.kaoyan.studio.modules.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 幂等修复旧库 documents 中 aiq/*.json 迁移到 studio_ai_answer_version 的四重丢失：
 *  1. 纯 SVG / 含 SVG 版本被剥离（svg 字段未读入）或整块跳过；
 *  2. math-* 与 M-题型* 的 qid 命名差异导致整文档未挂上题目；
 *  3. 旧 active 指针真实存在对应版本但新库 is_active 丢失；
 *  4. 版本 blocks 被压成单块，恢复 key/title 结构便于按模块预览与勾选回填。
 * 只处理迁移产生的行（version_code = legacyId 或 legacyId-4位hex后缀），绝不动用户后来自建的新版本。
 */
@Service
public class AiVersionRepairService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper om;
    private final TransactionTemplate txTemplate;

    public AiVersionRepairService(JdbcTemplate jdbc, ObjectMapper om, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.om = om;
        this.txTemplate = new TransactionTemplate(txManager);
    }

    public Map<String, Object> repair(boolean dryRun) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("dryRun", dryRun);

        List<Map<String, Object>> qs = jdbc.queryForList("SELECT id, qid FROM studio_question");
        Map<String, Long> exactQid = new HashMap<>();
        Map<String, List<Long>> mathBuckets = new HashMap<>();
        for (Map<String, Object> q : qs) {
            long id = ((Number) q.get("id")).longValue();
            String qid = String.valueOf(q.get("qid"));
            exactQid.put(qid, id);
            String mKey = mathCanonicalKey(qid);
            if (mKey != null) mathBuckets.computeIfAbsent(mKey, k -> new ArrayList<>()).add(id);
        }

        Map<Long, List<Map<String, Object>>> rowsByQuestion = new HashMap<>();
        Set<Long> questionIdsWithActive = new HashSet<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT id, question_id, version_code, blocks_json, is_active FROM studio_ai_answer_version")) {
            Long qid = ((Number) r.get("question_id")).longValue();
            rowsByQuestion.computeIfAbsent(qid, k -> new ArrayList<>()).add(r);
            Object act = r.get("is_active");
            if (isOne(act)) questionIdsWithActive.add(qid);
        }

        List<Map<String, Object>> docs = jdbc.queryForList(
                "SELECT doc_key, CAST(body AS CHAR) AS body FROM documents WHERE doc_key LIKE '%aiq/%' AND doc_key NOT LIKE '%_keys%'");

        List<Object[]> inserts = new ArrayList<>();
        List<Object[]> updates = new ArrayList<>();
        Set<Long> touchedQuestionsForActive = new LinkedHashSet<>();
        Map<Long, String> desiredActiveCode = new LinkedHashMap<>();
        int docCount = 0, orphanDocs = 0, totalLegacyVersions = 0, plannedInserts = 0, plannedUpdates = 0, svgRestoredRows = 0;
        int activeRestoreTargets = 0, activeAlreadyCorrect = 0, intentionallyInactiveDocs = 0, mathQidMappedVersions = 0, emptyLegacyVersions = 0;
        List<String> orphanSamples = new ArrayList<>(), mathMappedSamples = new ArrayList<>(), activeRestoreSamples = new ArrayList<>();
        Map<String, String> pendingNewActive = new HashMap<>();

        for (Map<String, Object> d : docs) {
            String docKey = String.valueOf(d.get("doc_key"));
            JsonNode root;
            try {
                root = om.readTree(String.valueOf(d.get("body")));
            } catch (Exception e) {
                continue;
            }
            String legacyQid = root.path("qid").asText("");
            if (legacyQid.isBlank() && docKey.startsWith("aiq/")) legacyQid = docKey.substring(4);
            Long questionId = exactQid.get(legacyQid);
            boolean viaMathCanonical = false;
            if (questionId == null) {
                String mk = mathCanonicalKey(legacyQid);
                List<Long> ids = mk != null ? mathBuckets.get(mk) : null;
                if (ids != null && ids.size() == 1) { questionId = ids.get(0); viaMathCanonical = true; }
            }
            docCount++;
            if (questionId == null) {
                orphanDocs++;
                if (orphanSamples.size() < 20) orphanSamples.add(legacyQid + "(" + docKey + ")");
                continue;
            }
            final Long fqid = questionId;
            JsonNode versions = root.path("versions");
            if (!versions.isArray()) continue;
            String activeId = root.path("active").asText("").trim();
            boolean legacyActiveMatchesVersion = false;
            for (JsonNode v : versions) {
                if (activeId.equals(v.path("id").asText(""))) legacyActiveMatchesVersion = true;
            }
            if (legacyActiveMatchesVersion) {
                desiredActiveCode.put(fqid, activeId);
            } else {
                intentionallyInactiveDocs++;
            }

            for (JsonNode v : versions) {
                String vidRaw = v.path("id").asText("").trim();
                if (vidRaw.isEmpty()) continue;
                String code = sanitizeCode(vidRaw);
                totalLegacyVersions++;
                ArrayNode blocks = convertBlocks(v.path("blocks"));
                if (blocks.isEmpty()) {
                    emptyLegacyVersions++;
                    continue;
                }
                if (viaMathCanonical) {
                    mathQidMappedVersions++;
                    if (mathMappedSamples.size() < 30) mathMappedSamples.add(legacyQid + ":" + code + " -> qidRow#" + fqid);
                }
                boolean hasSvg = containsSvg(blocks);
                String blocksStr;
                try { blocksStr = om.writeValueAsString(blocks); } catch (Exception e) { continue; }
                String label = v.path("label").asText(v.path("title").asText("版本 " + code));
                String model = v.path("model").asText("");
                JsonNode scope = v.path("scope");
                String scopeJson = scope.isArray() && !scope.isEmpty() ? scope.toString() : "[\"judge\",\"answer\",\"figure\",\"rich\"]";

                List<Map<String, Object>> matched = new ArrayList<>();
                Pattern codePat = Pattern.compile("^" + Pattern.quote(code) + "(-[0-9a-f]{4})?$");
                for (Map<String, Object> ex : rowsByQuestion.getOrDefault(fqid, List.of())) {
                    String exCode = String.valueOf(ex.get("version_code"));
                    if (codePat.matcher(exCode).matches()) matched.add(ex);
                }

                if (matched.isEmpty()) {
                    // dryRun 下也要让后续同 code 的重复文档/版本能被识别，避免重复计入
                    Map<String, Object> virtualRow = new HashMap<>();
                    virtualRow.put("id", null);
                    virtualRow.put("question_id", fqid);
                    virtualRow.put("version_code", code);
                    virtualRow.put("blocks_json", blocksStr);
                    virtualRow.put("is_active", activeId.equals(code) ? 1 : 0);
                    rowsByQuestion.computeIfAbsent(fqid, k -> new ArrayList<>()).add(virtualRow);
                    inserts.add(new Object[]{fqid, code, label, model, scopeJson, blocksStr});
                    plannedInserts++;
                    if (hasSvg) svgRestoredRows++;
                } else {
                    for (Map<String, Object> ex : matched) {
                        if (ex.get("id") == null) continue; // dryRun 虚拟行
                        String exBlocks = ex.get("blocks_json") != null ? String.valueOf(ex.get("blocks_json")) : "[]";
                        boolean differs = true;
                        try { differs = !om.readTree(exBlocks).equals(blocks); } catch (Exception ignored) {}
                        if (differs) {
                            updates.add(new Object[]{blocksStr, ((Number) ex.get("id")).longValue()});
                            plannedUpdates++;
                            if (hasSvg && !exBlocks.contains("<svg")) svgRestoredRows++;
                        }
                    }
                }
            }
        }

        // 统计激活态修复计划
        Set<Long> questionsActiveMismatch = new LinkedHashSet<>();
        for (Map.Entry<Long, String> en : desiredActiveCode.entrySet()) {
            Long qid = en.getKey();
            String wantCode = en.getValue();
            List<Map<String, Object>> rows = rowsByQuestion.getOrDefault(qid, List.of());
            boolean foundMatch = false, stateCorrect = true;
            Pattern pat = Pattern.compile("^" + Pattern.quote(wantCode) + "(-[0-9a-f]{4})?$");
            for (Map<String, Object> r : rows) {
                boolean want = pat.matcher(String.valueOf(r.get("version_code"))).matches();
                boolean isAct = isOne(r.get("is_active")) || (r.get("id") == null && want);
                if (want) {
                    foundMatch = true;
                    if (!isAct) stateCorrect = false;
                } else if (isAct) {
                    stateCorrect = false;
                }
            }
            if (!foundMatch) continue;
            if (stateCorrect) activeAlreadyCorrect++;
            else {
                activeRestoreTargets++;
                questionsActiveMismatch.add(qid);
                if (activeRestoreSamples.size() < 30) activeRestoreSamples.add("qRow#" + qid + " -> " + wantCode);
            }
        }
        // pendingNewActive 仅用于辅助诊断（无需额外字段）
        if (!pendingNewActive.isEmpty()) report.put("pendingCount", pendingNewActive.size());

        if (!dryRun) {
            txTemplate.execute(status -> {
                for (Object[] p : inserts) {
                    jdbc.update("INSERT INTO studio_ai_answer_version(question_id, version_code, label, model, scope_json, blocks_json, is_active, created_by) " +
                                    "VALUES(?,?,?,?,CAST(? AS JSON),CAST(? AS JSON),0,'legacy-repair')",
                            p[0], p[1], p[2], p[3], p[4], p[5]);
                }
                for (Object[] p : updates) {
                    jdbc.update("UPDATE studio_ai_answer_version SET blocks_json=CAST(? AS JSON) WHERE id=?", p[0], p[1]);
                }
                for (Map.Entry<Long, String> en : desiredActiveCode.entrySet()) {
                    Long qid = en.getKey();
                    String wantCode = en.getValue();
                    Pattern pat = Pattern.compile("^" + Pattern.quote(wantCode) + "(-[0-9a-f]{4})?$");
                    // 仅在该题存在匹配版本时调整；每个题目确保最多一行 is_active=1
                    List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, version_code, is_active FROM studio_ai_answer_version WHERE question_id=? ORDER BY id DESC", qid);
                    boolean anyMatch = rows.stream().anyMatch(r -> pat.matcher(String.valueOf(r.get("version_code"))).matches());
                    if (!anyMatch) continue;
                    boolean doneOne = false;
                    for (Map<String, Object> r : rows) {
                        long id = ((Number) r.get("id")).longValue();
                        boolean want = pat.matcher(String.valueOf(r.get("version_code"))).matches() && !doneOne;
                        if (want) doneOne = true;
                        jdbc.update("UPDATE studio_ai_answer_version SET is_active=? WHERE id=?", want ? 1 : 0, id);
                    }
                }
                return null;
            });
        }

        report.put("docsScanned", docCount);
        report.put("legacyVersionsOnMatchedQuestions", totalLegacyVersions);
        report.put("orphanDocsSkipped", orphanDocs);
        report.put("orphanSamples", orphanSamples);
        report.put("insertedVersions", plannedInserts);
        report.put("updatedBlocksRows", plannedUpdates);
        report.put("svgRestoredRows", svgRestoredRows);
        report.put("emptyLegacyVersionsSkipped", emptyLegacyVersions);
        report.put("mathCanonicalMappedVersions", mathQidMappedVersions);
        report.put("mathMappedSamples", mathMappedSamples);
        report.put("activeRestoredQuestions", activeRestoreTargets);
        report.put("activeAlreadyCorrectQuestions", activeAlreadyCorrect);
        report.put("legacyIntentionallyInactiveDocs", intentionallyInactiveDocs);
        report.put("activeRestoreSamples", activeRestoreSamples);
        report.put("questionsPreviouslyHavingActive", questionIdsWithActive.size());
        return report;
    }

    private int orphanSampleUnmatchedCount(List<Map<String, Object>> docs, Map<String, Long> exactQid, Map<String, List<Long>> mathBuckets) {
        int n = 0;
        for (Map<String, Object> d : docs) {
            try {
                JsonNode root = om.readTree(String.valueOf(d.get("body")));
                String q = root.path("qid").asText("");
                Long id = exactQid.get(q);
                if (id == null) {
                    String mk = mathCanonicalKey(q);
                    List<Long> ids = mk != null ? mathBuckets.get(mk) : null;
                    if (ids != null && ids.size() == 1) id = ids.get(0);
                }
                if (id == null) {
                    JsonNode vs = root.path("versions");
                    n += vs.isArray() ? vs.size() : 0;
                }
            } catch (Exception ignored) {}
        }
        return n;
    }

    /** 数组/单对象/字符串 JSON 三种 blocks 形态兼容，layout 编排展开为独立模块块并保留 key/title/svg */
    public ArrayNode convertBlocks(JsonNode rawBlocks) {
        ArrayNode out = om.createArrayNode();
        if (rawBlocks == null || rawBlocks.isMissingNode() || rawBlocks.isNull()) return out;
        JsonNode parsed = rawBlocks;
        if (rawBlocks.isTextual()) {
            String t = rawBlocks.asText().trim();
            if (t.startsWith("[") || t.startsWith("{")) {
                try { parsed = om.readTree(t); } catch (Exception ignored) {}
            }
        }
        List<JsonNode> nodes = new ArrayList<>();
        if (parsed.isArray()) parsed.forEach(nodes::add);
        else nodes.add(parsed);
        for (JsonNode n : nodes) {
            if (n == null || n.isNull()) continue;
            if (n.has("layout") && n.get("layout").isArray()) {
                for (JsonNode slot : n.get("layout")) emitSlot(out, slot, "解析");
            } else {
                emitSlot(out, n, "解析");
            }
        }
        return out;
    }

    private void emitSlot(ArrayNode out, JsonNode node, String defaultTitle) {
        if (node == null || !node.isObject()) return;
        String key = node.path("key").asText(node.path("slot").asText("")).trim();
        if (key.isEmpty()) {
            // 兼容只有 content/text/markdown 的极简块
            String simple = firstText(node, "content", "md", "markdown", "html", "text", "body");
            if (!simple.isEmpty()) {
                ObjectNode o = out.addObject();
                o.put("type", "markdown");
                o.put("key", "body");
                o.put("title", node.path("title").asText(defaultTitle));
                o.put("content", simple);
            }
            return;
        }
        String title = node.path("title").asText(defaultTitleForKey(key));
        if (title.isBlank()) title = defaultTitleForKey(key);
        List<String> parts = new ArrayList<>();
        String md = firstText(node, "md", "markdown", "html", "text", "body", "content");
        if (!md.isEmpty()) parts.add(md);
        if (node.has("rich") && !node.get("rich").isNull()) {
            String r = richToMarkdown(node.get("rich"));
            if (!r.isEmpty()) parts.add(r);
        }
        if (node.has("blocks") && node.get("blocks").isArray()) {
            StringBuilder b = new StringBuilder();
            for (JsonNode sub : node.get("blocks")) {
                String s = sub.isTextual() ? sub.asText() : sub.path("content").asText(sub.path("text").asText(""));
                if (!s.isEmpty()) b.append(s).append("\n\n");
            }
            if (!b.toString().isBlank()) parts.add(b.toString().trim());
        }
        String svg = "";
        if (node.hasNonNull("svg")) svg = node.path("svg").asText("").trim();
        else if (node.hasNonNull("figure") && node.path("figure").asText("").trim().startsWith("<svg")) svg = node.path("figure").asText().trim();
        if (!svg.isEmpty()) {
            parts.add(normalizeSvg(svg));
        }
        String content = String.join("\n\n", parts).trim();
        if (content.isEmpty()) return;
        ObjectNode o = out.addObject();
        o.put("type", "markdown");
        o.put("key", key);
        o.put("title", title);
        o.put("content", content);
    }

    private String defaultTitleForKey(String key) {
        return switch (key) {
            case "figure" -> "图示";
            case "official" -> "答案";
            case "judge", "concl" -> "判卷";
            case "kpnote" -> "易错点";
            case "rich" -> "精讲";
            case "steps" -> "步骤";
            default -> "解析";
        };
    }

    private String firstText(JsonNode n, String... keys) {
        for (String k : keys) {
            JsonNode v = n.get(k);
            if (v == null || v.isNull()) continue;
            if (v.isTextual() && !v.asText().isBlank()) return v.asText();
            if (v.isNumber() || v.isBoolean()) return String.valueOf(v.asText());
        }
        return "";
    }

    private String richToMarkdown(JsonNode r) {
        if (r == null || r.isNull()) return "";
        if (r.isTextual()) return r.asText();
        StringBuilder sb = new StringBuilder();
        if (r.isArray()) {
            for (JsonNode it : r) {
                String s = richItemText(it);
                if (!s.isEmpty()) sb.append("- ").append(s).append('\n');
            }
            return sb.toString().trim();
        }
        if (r.has("cond") || r.has("steps") || r.has("opt") || r.has("rows") || r.has("items")) {
            for (String field : List.of("cond", "opt", "steps", "items", "rows")) {
                JsonNode arr = r.get(field);
                if (arr == null || !arr.isArray()) continue;
                for (JsonNode it : arr) {
                    String s = richItemText(it);
                    if (!s.isEmpty()) sb.append("- ").append(s).append('\n');
                }
            }
        } else if (r.has("t") || r.has("text")) {
            sb.append(richItemText(r));
        }
        return sb.toString().trim();
    }

    private String richItemText(JsonNode it) {
        if (it == null || it.isNull()) return "";
        if (it.isTextual()) return it.asText();
        if (it.has("t") || it.has("text")) return it.path("t").asText(it.path("text").asText(""));
        try { return it.toString(); } catch (Exception e) { return ""; }
    }

    /** 修复粘连 viewBox（如 00520200 -> 0 0 520 200），去掉根固定宽高以便响应式缩放 */
    public String normalizeSvg(String svg) {
        String s = svg.trim();
        Matcher m = Pattern.compile("<svg\\b[^>]*>", Pattern.CASE_INSENSITIVE).matcher(s);
        if (m.find()) {
            String tag = m.group();
            Matcher vm = Pattern.compile("viewBox\\s*=\\s*([\"'])([^\"']+)\\1", Pattern.CASE_INSENSITIVE).matcher(tag);
            if (vm.find()) {
                String compact = vm.group(2).replaceAll("[\\s,]+", "");
                if (compact.matches("\\d{7,8}")) {
                    String fixed = "viewBox=\"" + String.join(" ", legacySplitViewBox(compact)) + "\"";
                    tag = tag.replace(vm.group(0), fixed);
                }
            }
            tag = tag.replaceAll("(?i)\\s+(width|height)\\s*=\\s*([\"'])[^\"']*\\2", "");
            if (tag.toLowerCase().contains("style=")) {
                tag = tag.replaceFirst("(?i)style=\"", "style=\"max-width:100%;height:auto;display:block;margin:8px auto;");
            } else {
                tag = tag.replaceFirst(">", " style=\"max-width:100%;height:auto;display:block;margin:8px auto;\">");
            }
            s = s.substring(0, m.start()) + tag + s.substring(m.end());
        }
        return s;
    }

    /** 与旧前端 core/svg.ts 的 splitLegacyViewBox 等价 */
    private String[] legacySplitViewBox(String digits) {
        int n = digits.length();
        if (n == 7) {
            return new String[]{"0", "0", String.valueOf(Integer.parseInt(digits.substring(0, 3))), String.valueOf(Integer.parseInt(digits.substring(3, 7)))};
        }
        if (n == 8) {
            return new String[]{String.valueOf(Integer.parseInt(digits.substring(0, 1))),
                    String.valueOf(Integer.parseInt(digits.substring(1, 2))),
                    String.valueOf(Integer.parseInt(digits.substring(2, 5))),
                    String.valueOf(Integer.parseInt(digits.substring(5, 8)))};
        }
        return new String[]{"0", "0", "520", "200"};
    }

    private boolean containsSvg(JsonNode blocks) {
        for (JsonNode b : blocks) {
            if (b.path("content").asText("").contains("<svg")) return true;
        }
        return false;
    }

    public static boolean isOne(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        String s = String.valueOf(v).trim();
        return "1".equals(s) || "true".equalsIgnoreCase(s);
    }

    public static String mathCanonicalKey(String qid) {
        if (qid == null) return null;
        Matcher m = Pattern.compile("^(?:M|math)-(\\d{4})-(.+)$", Pattern.CASE_INSENSITIVE).matcher(qid.trim());
        if (!m.matches()) return null;
        String suffix = m.group(2);
        Matcher nm = Pattern.compile("(\\d+)\\s*$").matcher(suffix);
        if (!nm.find()) return null;
        return "math-" + m.group(1) + "-" + Integer.parseInt(nm.group(1));
    }

    private String sanitizeCode(String s) {
        String c = s.replaceAll("[^A-Za-z0-9_-]", "_");
        return c.length() > 48 ? c.substring(0, 48) : c;
    }
}
