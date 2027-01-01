package com.kaoyan.studio.modules.ai.run;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.ai.v2.AiModelGateway;
import com.kaoyan.studio.modules.ai.v2.AuditRedactor;
import com.kaoyan.studio.modules.kb.v2.EmbeddingService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 题库候选导入场景（方案 10.5，切片 4）：
 * extract（从文档文本调统一模型网关抽题，或直接接收结构化候选）
 * → validate（程序 Schema/题型/数值校验 + 与本人题库做规范化精确查重与 2-gram 近似查重）
 * → save（L2 能力 question.import.confirmed，经 ActionIntent 用户确认后复用 QuestionService.saveQuestion 入库）。
 *
 * <p>本类不做任何业务表写入；题目入库只发生在确认后的能力执行中。</p>
 */
@Component
public class QuestionImportScenario implements AiRunScenario {

    public static final String KIND = "question_import";
    public static final int MAX_ITEMS = 50;
    private static final Set<String> VALID_TYPES = Set.of("choice", "multi", "fill", "essay");
    private static final double SIMILAR_THRESHOLD = 0.85;

    private final AiModelGateway gateway;
    private final JdbcTemplate jdbc;
    private final ObjectMapper om;

    public QuestionImportScenario(AiModelGateway gateway, JdbcTemplate jdbc, ObjectMapper om) {
        this.gateway = gateway;
        this.jdbc = jdbc;
        this.om = om;
    }

    @Override public String kind() { return KIND; }
    @Override public int schemaVersion() { return 1; }

    @Override public List<StepDef> steps() {
        return List.of(StepDef.read("extract"), StepDef.read("validate"),
                StepDef.write("save", "question.import.confirmed"));
    }

    @Override
    public StepResult executeReadStep(RunContext ctx, StepDef step) {
        if ("extract".equals(step.key())) return extract(ctx);
        if ("validate".equals(step.key())) return validate(ctx);
        return StepResult.fail("未知步骤：" + step.key());
    }

    private StepResult extract(RunContext ctx) {
        Object given = ctx.context().get("candidates");
        if (given instanceof List<?> list && !list.isEmpty()) {
            return StepResult.ok(Map.of("source", "INPUT",
                    "candidates", normalizeRaw(list.subList(0, Math.min(list.size(), 200)))));
        }
        String text = ctx.context().get("text") == null ? "" : String.valueOf(ctx.context().get("text")).trim();
        if (text.isEmpty()) return StepResult.fail("缺少待抽取的文档文本 text（也未提供 candidates 候选数组）");
        boolean truncated = text.length() > 20000;
        String body = truncated ? text.substring(0, 20000) : text;
        try {
            String sys = "你是考研题库整理助手。从给定资料中抽取完整题目，只输出严格 JSON 对象："
                    + "{\"questions\":[{\"qid\":\"可选原题号\",\"stemMd\":\"题干Markdown\",\"qType\":\"choice|fill|essay\","
                    + "\"chapterName\":\"章节或考点\",\"answerMd\":\"参考答案\",\"analysisMd\":\"解析\",\"maxScore\":2}] }。"
                    + "选择题 qType 用 choice（题干或解析里保留 A/B/C/D 选项文本），填空题用 fill，解答/论述等主观题用 essay。"
                    + "资料中没有完整题目时返回 {\"questions\":[]}，不要编造资料外题目。";
            String user = (ctx.context().get("subjectCode") instanceof String sc && !sc.isBlank()
                    ? "科目代码参考：" + sc + "\n\n" : "") + "资料正文：\n" + body;
            AiModelGateway.ModelCallResult res = gateway.call(new AiModelGateway.ModelCallRequest(
                    UUID.randomUUID().toString(), String.valueOf(ctx.runId()), "extract", ctx.uid(), "CHAT", null,
                    List.of("JSON", "TEXT"), "PRIVATE", "question_import_extract", null, null,
                    8192, 120000, 0, null, null, "qimport-" + ctx.runId() + "-extract-a" + attemptSuffix(ctx),
                    sys, user, List.of()));
            List<Map<String, Object>> parsed = parseQuestions(res.content());
            List<Map<String, Object>> norm = normalizeRaw(parsed);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("source", "MODEL");
            out.put("candidates", norm);
            out.put("truncated", truncated);
            out.put("model", res.model());
            out.put("traceId", res.traceId());
            return StepResult.ok(out);
        } catch (Exception e) {
            return StepResult.fail("候选题目抽取失败：" + AuditRedactor.redactText(e.getMessage() == null ? "模型调用异常" : e.getMessage()));
        }
    }

    /** 2-gram Jaccard 近似度与精确查重全部在程序内完成，不依赖模型自报。 */
    private StepResult validate(RunContext ctx) {
        Map<String, Object> ext = ctx.outputs().getOrDefault("extract", Map.of());
        Object cObj = ext.get("candidates");
        if (!(cObj instanceof List<?> raw) || raw.isEmpty()) {
            return StepResult.ok(Map.of("validItems", List.of(), "skipped", List.of(), "validCount", 0,
                    "skippedCount", 0, "similarCount", 0, "summary", "没有抽取到候选题目"));
        }
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT id, stem_md FROM studio_question WHERE uid=? AND scope_type='USER' ORDER BY id DESC LIMIT 5000", ctx.uid());
        List<String> existingNorm = new ArrayList<>();
        List<Long> existingIds = new ArrayList<>();
        for (Map<String, Object> e : existing) {
            existingNorm.add(normStem(String.valueOf(e.get("stem_md"))));
            existingIds.add(((Number) e.get("id")).longValue());
        }

        List<Map<String, Object>> valid = new ArrayList<>();
        List<Map<String, Object>> skipped = new ArrayList<>();
        int similarCount = 0;
        boolean includeDup = Boolean.TRUE.equals(ctx.context().get("includeDuplicates"));
        Set<String> seenBatch = new HashSet<>();

        for (int i = 0; i < raw.size() && valid.size() + skipped.size() < 200; i++) {
            Object o = raw.get(i);
            if (!(o instanceof Map<?, ?> m0)) {
                skipped.add(skip(i, "候选项不是对象", null));
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) m0;
            String stem = m.get("stemMd") == null ? "" : String.valueOf(m.get("stemMd")).trim();
            if (stem.length() < 4) {
                skipped.add(skip(i, "题干为空或过短（少于 4 字）", null));
                continue;
            }
            String qt = normalizeType(m.get("qType"));
            if (!VALID_TYPES.contains(qt)) {
                skipped.add(skip(i, "不支持的题型：" + m.get("qType") + "（仅支持 choice/multi/fill/essay）", null));
                continue;
            }
            double maxScore = m.get("maxScore") instanceof Number n ? n.doubleValue() : ("choice".equals(qt) || "fill".equals(qt) ? 2.0 : 10.0);
            if (!Double.isFinite(maxScore) || maxScore < 0 || maxScore > 1000) {
                skipped.add(skip(i, "满分不合法：" + maxScore, null));
                continue;
            }

            String ns = normStem(stem);
            Long dupOf = null;
            for (int j = 0; j < existingNorm.size(); j++) {
                if (!ns.isEmpty() && ns.equals(existingNorm.get(j))) { dupOf = existingIds.get(j); break; }
            }
            Long batchDup = null;
            if (dupOf == null && !seenBatch.add(ns)) {
                for (Map<String, Object> v : valid) {
                    if (normStem(String.valueOf(v.get("stemMd"))).equals(ns)) { batchDup = -1L; break; }
                }
            }

            if (dupOf != null && !includeDup) {
                skipped.add(skip(i, "与本人题库已有题目题干完全重复（已有题 id=" + dupOf + "）", dupOf));
                continue;
            }
            if (batchDup != null) {
                skipped.add(skip(i, "与本批次前序候选题干重复", null));
                continue;
            }

            // 近似查重：2-gram Jaccard >= 0.85 提示用户，不擅自丢弃
            Long similarTo = null;
            if (ns.length() >= 20) {
                Set<String> grams = grams(ns);
                for (int j = 0; j < existingNorm.size(); j++) {
                    String en = existingNorm.get(j);
                    if (en.length() < 20 || Math.abs(en.length() - ns.length()) > ns.length() * 0.4) continue;
                    if (jaccard(grams, grams(en)) >= SIMILAR_THRESHOLD) { similarTo = existingIds.get(j); break; }
                }
            }
            if (similarTo != null) similarCount++;

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("qid", m.get("qid") == null ? "" : String.valueOf(m.get("qid")).trim());
            item.put("stemMd", stem.length() > 15000 ? stem.substring(0, 15000) : stem);
            item.put("qType", qt);
            item.put("chapterName", m.get("chapterName") == null ? "" : String.valueOf(m.get("chapterName")).trim());
            if (m.get("subjectCode") != null && !String.valueOf(m.get("subjectCode")).isBlank()) {
                item.put("subjectCode", String.valueOf(m.get("subjectCode")).trim());
            } else if (ctx.context().get("subjectCode") != null) {
                item.put("subjectCode", String.valueOf(ctx.context().get("subjectCode")));
            }
            item.put("answerMd", m.get("answerMd") == null ? "" : String.valueOf(m.get("answerMd")).trim());
            item.put("analysisMd", m.get("analysisMd") == null ? "" : String.valueOf(m.get("analysisMd")).trim());
            item.put("maxScore", BigDecimal.valueOf(maxScore).stripTrailingZeros().doubleValue());
            item.put("stemHash", EmbeddingService.sha256(ns));
            item.put("duplicateOf", dupOf);
            item.put("similarTo", similarTo);
            item.put("origIndex", i);
            valid.add(item);
            if (valid.size() >= MAX_ITEMS) break;
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("validItems", valid);
        out.put("skipped", skipped);
        out.put("validCount", valid.size());
        out.put("skippedCount", skipped.size());
        out.put("similarCount", similarCount);
        out.put("summary", "可入库候选 " + valid.size() + " 道，去重/格式跳过 " + skipped.size()
                + " 道，近似相似提醒 " + similarCount + " 道（确认后仅入库通过校验的题目）");
        return StepResult.ok(out);
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Object> buildWriteArgs(RunContext ctx, StepDef step) {
        Map<String, Object> val = ctx.outputs().getOrDefault("validate", Map.of());
        Object items = val.get("validItems");
        if (!(items instanceof List<?> list) || list.isEmpty()) {
            throw new BizException(400, "校验后没有可入库的候选题目（全部为空、格式非法或重复）");
        }
        // 能力参数只带业务字段（去掉仅展示用的 duplicateOf/similarTo/origIndex 中的可省项，保留提示用字段也无妨）
        List<Map<String, Object>> clean = new ArrayList<>();
        for (Object o : list) {
            Map<String, Object> m = new LinkedHashMap<>((Map<String, Object>) o);
            clean.add(m);
        }
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("runId", ctx.runId());
        args.put("items", clean);
        args.put("includeDuplicates", Boolean.TRUE.equals(ctx.context().get("includeDuplicates")));
        return args;
    }

    /** 供 L2 能力 question.import.confirmed 内部规范化题干 hash 复核复用。 */
    public static String normStemPublic(String stem) { return normStem(stem); }

    private static String normalizeType(Object raw) {
        String s = raw == null ? "choice" : String.valueOf(raw).trim().toLowerCase();
        if ("subjective".equals(s)) return "essay"; // 系统真实主观题题型为 essay
        if (s.contains("fill")) return "fill";
        return s;
    }

    private static Map<String, Object> skip(int index, String reason, Long dupOf) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("index", index);
        m.put("reason", reason);
        if (dupOf != null) m.put("duplicateOf", dupOf);
        return m;
    }

    private static String normStem(String s) {
        return s == null ? "" : s.replaceAll("!\\[[^\\]]*\\]\\([^)]*\\)", " ")
                .replaceAll("<[^>]+>", " ").replaceAll("\\$+", "")
                .replaceAll("[\\s\\p{Punct}，。；：、？！（）【】《》“”‘’—…·]+", "")
                .toLowerCase();
    }

    private static Set<String> grams(String s) {
        Set<String> out = new HashSet<>();
        for (int i = 0; i + 2 <= s.length(); i++) out.add(s.substring(i, i + 2));
        return out;
    }

    private static double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) return 0;
        int inter = 0;
        for (String x : a) if (b.contains(x)) inter++;
        return inter * 1.0 / (a.size() + b.size() - inter);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> parseQuestions(String content) {
        if (content == null) throw new BizException("模型未返回内容");
        String t = content.trim().replaceFirst("^```(?:json)?\\s*", "").replaceFirst("\\s*```$", "").trim();
        try {
            Object root = om.readValue(t, Object.class);
            if (root instanceof List<?> l) return om.convertValue(l, new TypeReference<>() {});
            if (root instanceof Map<?, ?> m) {
                Object qs = ((Map<String, Object>) m).get("questions");
                if (qs instanceof List<?> l) return om.convertValue(l, new TypeReference<>() {});
            }
        } catch (Exception ignored) { }
        throw new BizException("模型返回不是合法题目 JSON（应为 questions 数组）");
    }

    private List<Map<String, Object>> normalizeRaw(List<?> list) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) continue;
            Map<String, Object> row = new LinkedHashMap<>();
            Object v;
            if ((v = m.get("qid")) != null) row.put("qid", cut(String.valueOf(v), 60));
            if ((v = m.get("stemMd")) != null) row.put("stemMd", cut(String.valueOf(v), 15000));
            if ((v = m.get("qType")) != null) row.put("qType", String.valueOf(v));
            if ((v = m.get("chapterName")) != null) row.put("chapterName", cut(String.valueOf(v), 120));
            if ((v = m.get("subjectCode")) != null) row.put("subjectCode", cut(String.valueOf(v), 32));
            if ((v = m.get("answerMd")) != null) row.put("answerMd", cut(String.valueOf(v), 20000));
            if ((v = m.get("analysisMd")) != null) row.put("analysisMd", cut(String.valueOf(v), 20000));
            if (m.get("maxScore") instanceof Number n) row.put("maxScore", n.doubleValue());
            out.add(row);
        }
        return out;
    }

    private static String cut(String s, int n) { return s.length() <= n ? s : s.substring(0, n); }
    private static String attemptSuffix(RunContext ctx) { return "-" + UUID.randomUUID().toString().substring(0, 8); }
}
