package com.kaoyan.studio.modules.ai.run;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.modules.ai.v2.AiModelGateway;
import com.kaoyan.studio.modules.kb.v2.HybridRetriever;
import com.kaoyan.studio.modules.kb.v2.KnowledgeStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 切片 3 的主链路场景：查依据 → 生成笔记草稿 → 确认保存 → 查看结果。
 *
 * <p>三个步骤只有两个只读步骤真正做事；save 步骤的参数在这里构造，
 * 写入统一由 {@link AiRunService} 走 L2 能力 note.create.confirmed 的确认卡。</p>
 *
 * <p>安全边界：保存用的 questionIds 只取用户页面上下文，绝不采信模型生成的 id；
 * 知识不可用时明确降级状态，不伪称「已检索到依据」。</p>
 */
@Component
public class CopilotNoteDraftScenario implements AiRunScenario {

    public static final String KIND = "copilot_note_draft";
    /** CapabilitySchemaValidator.MAX_STRING 为 2000，草稿正文留足余量避免确认前 Schema 拒绝。 */
    private static final int MAX_DRAFT_CHARS = 1900;
    private static final int MAX_TITLE_CHARS = 120;

    private final HybridRetriever retriever;
    private final AiModelGateway gateway;
    private final JdbcTemplate jdbc;
    private final ObjectMapper om;

    public CopilotNoteDraftScenario(HybridRetriever retriever, AiModelGateway gateway,
                                    JdbcTemplate jdbc, ObjectMapper om) {
        this.retriever = retriever;
        this.gateway = gateway;
        this.jdbc = jdbc;
        this.om = om;
    }

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public int schemaVersion() {
        return AiRunService.SCHEMA_VERSION;
    }

    @Override
    public List<StepDef> steps() {
        return List.of(StepDef.read("evidence"), StepDef.read("draft"),
                StepDef.write("save", "note.create.confirmed"));
    }

    @Override
    public StepResult executeReadStep(RunContext ctx, StepDef step) {
        return switch (step.key()) {
            case "evidence" -> evidence(ctx);
            case "draft" -> draft(ctx);
            default -> StepResult.fail("未知只读步骤：" + step.key());
        };
    }

    @Override
    public Map<String, Object> buildWriteArgs(RunContext ctx, StepDef step) {
        Map<String, Object> draft = ctx.outputs().get("draft");
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("title", draft == null ? "" : String.valueOf(draft.getOrDefault("title", "")));
        args.put("contentMd", draft == null ? "" : String.valueOf(draft.getOrDefault("contentMd", "")));
        // 题目关联只认页面上下文，模型给出的 id 一律不采信
        args.put("questionIds", questionIds(ctx));
        return args;
    }

    // ==================== 查依据 ====================

    private StepResult evidence(RunContext ctx) {
        String query = queryOf(ctx);
        if (query.isBlank()) return StepResult.fail("缺少题目或检索内容，无法查依据");
        if (questionIds(ctx).isEmpty()) return StepResult.fail("生成笔记草稿需要至少关联一道题目（questionIds）");
        String scope = ctx.context().get("scope") == null ? "all" : str(ctx.context().get("scope"));
        boolean canReadKb = ctx.auth() != null
                && (ctx.auth().contains("kb:read") || ctx.auth().contains("system:admin"));
        HybridRetriever.Result r = retriever.retrieve(new HybridRetriever.Request(
                ctx.uid(), query, scope, null, 5, knowledgeEnabled(ctx), canReadKb));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("retrievalId", r.retrievalId());
        out.put("knowledgeStatus", r.status().name());
        out.put("degraded", r.status() != KnowledgeStatus.READY);
        out.put("citations", r.hits().stream().map(HybridRetriever.Hit::toMap).toList());
        // 无依据不阻断草稿，但必须显式标记，禁止伪称有依据
        out.put("hasEvidence", r.status() == KnowledgeStatus.READY || r.status() == KnowledgeStatus.DEGRADED_LEXICAL);
        return StepResult.ok(out);
    }

    // ==================== 生成草稿 ====================

    private StepResult draft(RunContext ctx) {
        Map<String, Object> evidence = ctx.outputs().get("evidence");
        String status = evidence == null ? "UNAVAILABLE" : String.valueOf(evidence.get("knowledgeStatus"));
        String query = queryOf(ctx);

        StringBuilder user = new StringBuilder();
        user.append("【题目/上下文】\n").append(query).append("\n\n");
        user.append("【知识状态】").append(status).append("（若非 READY，不得在草稿里声称引用了完整依据）\n\n");
        if (evidence != null && evidence.get("citations") instanceof List<?> cites && !cites.isEmpty()) {
            user.append("【可用依据】\n");
            int i = 1;
            for (Object c : cites) {
                if (c instanceof Map<?, ?> m) {
                    user.append("[K").append(i++).append("] ")
                            .append(m.get("docTitle") == null ? "" : m.get("docTitle")).append(" · ")
                            .append(m.get("heading") == null ? "" : m.get("heading")).append("\n")
                            .append(m.get("snippet") == null ? "" : m.get("snippet")).append("\n\n");
                }
            }
        }
        // 重试三态区分（方案 7.4）：从未执行 / 失败可重试 / 结果未知（OUTCOME_UNKNOWN）不盲目重放。
        // 网关按 idempotencyKey 去重，因此每次合法重试用递增调用序号作为新幂等键。
        List<Map<String, Object>> priorCalls = jdbc.queryForList(
                "SELECT outcome FROM studio_ai_model_call_ledger WHERE uid=? AND run_id=? AND step_id='draft' ORDER BY id",
                ctx.uid(), String.valueOf(ctx.runId()));
        if (!priorCalls.isEmpty()
                && "OUTCOME_UNKNOWN".equals(String.valueOf(priorCalls.get(priorCalls.size() - 1).get("outcome")))
                && !Boolean.TRUE.equals(allowUnknownRetry(ctx))) {
            return StepResult.fail("上次模型调用结果未知（OUTCOME_UNKNOWN），为避免重复调用已暂停；"
                    + "确认未重复扣费后，可在上下文中设置 allowUnknownRetry=true 显式重试");
        }
        String idemKey = "run-" + ctx.runId() + "-draft-" + (priorCalls.size() + 1);

        user.append("请输出 JSON：{\"title\":\"...\",\"contentMd\":\"...\"}。contentMd 为考研笔记正文（Markdown，1500 字以内），")
                .append("只基于上面给出的题目与依据，不要编造引用编号，不要输出 JSON 以外的内容。");

        AiModelGateway.ModelCallRequest req = new AiModelGateway.ModelCallRequest(
                null, String.valueOf(ctx.runId()), "draft", ctx.uid(), "COPILOT",
                null, List.of("TEXT", "JSON"), "PRIVATE",
                "copilot_note_draft", null, null,
                4000, null, 0, null, null,
                idemKey,
                "你是考研学习搭子，负责把题目与检索到的依据整理成简洁、准确、可复习的笔记草稿。"
                        + "只输出 JSON，不得编造事实与引用，不得执行任何写操作。",
                user.toString(), List.of());
        try {
            AiModelGateway.ModelCallResult r = gateway.call(req);
            Map<String, Object> parsed = parseDraft(r.content());
            if (parsed == null) return StepResult.fail("模型草稿格式无法解析，可重试");
            String title = String.valueOf(parsed.getOrDefault("title", "")).trim();
            String content = String.valueOf(parsed.getOrDefault("contentMd", "")).trim();
            if (content.isEmpty()) return StepResult.fail("模型未生成有效草稿正文，可重试");
            if (title.length() > MAX_TITLE_CHARS) title = title.substring(0, MAX_TITLE_CHARS);
            if (content.length() > MAX_DRAFT_CHARS) content = content.substring(0, MAX_DRAFT_CHARS);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("title", title.isEmpty() ? "笔记草稿" : title);
            out.put("contentMd", content);
            out.put("model", r.model());
            out.put("knowledgeStatus", status);
            out.put("questionIds", questionIds(ctx));
            return StepResult.ok(out);
        } catch (Exception e) {
            // 模型故障不得拖垮核心页面：以失败步骤呈现，可重试，不落任何半成品笔记
            return StepResult.fail(e.getMessage() == null ? "模型调用失败" : e.getMessage());
        }
    }

    private Map<String, Object> parseDraft(String content) {
        if (content == null) return null;
        String s = content.trim();
        if (s.startsWith("```")) {
            int firstNl = s.indexOf('\n');
            if (firstNl > 0) s = s.substring(firstNl + 1);
            int end = s.lastIndexOf("```");
            if (end > 0) s = s.substring(0, end);
        }
        int begin = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (begin < 0 || end <= begin) return null;
        try {
            return om.readValue(s.substring(begin, end + 1), LinkedHashMap.class);
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== 上下文工具 ====================

    private String queryOf(RunContext ctx) {
        Object q = ctx.context().get("question");
        if (q == null) q = ctx.context().get("query");
        if (q == null) q = ctx.context().get("title");
        return q == null ? "" : String.valueOf(q);
    }

    private Object allowUnknownRetry(RunContext ctx) {
        Object v = ctx.context().get("allowUnknownRetry");
        return v != null && ("true".equalsIgnoreCase(String.valueOf(v)) || Boolean.TRUE.equals(v)) ? Boolean.TRUE : null;
    }

    private boolean knowledgeEnabled(RunContext ctx) {
        Object v = ctx.context().get("knowledgeEnabled");
        return v == null || !"false".equalsIgnoreCase(String.valueOf(v));
    }

    private List<Object> questionIds(RunContext ctx) {
        Object ids = ctx.context().get("questionIds");
        List<Object> out = new ArrayList<>();
        if (ids instanceof List<?> list) {
            for (Object o : list) {
                try {
                    out.add(Long.parseLong(String.valueOf(o).trim()));
                } catch (NumberFormatException ignored) {
                    // PlanValidator 已拦截非数字引用
                }
            }
        }
        return out;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
