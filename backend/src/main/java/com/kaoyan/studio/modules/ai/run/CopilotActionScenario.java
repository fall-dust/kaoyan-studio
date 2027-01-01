package com.kaoyan.studio.modules.ai.run;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.ai.capability.Capability;
import com.kaoyan.studio.modules.ai.capability.CapabilityRegistry;
import com.kaoyan.studio.modules.ai.v2.AiModelGateway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 全站学习 Copilot「执行操作」模式（切片 11，方案 10.1）：
 * 只读步骤 plan 由模型把用户指令解析为「受限白名单内的一个写操作 + 参数」，
 * 服务端完成白名单 / 注册 / 当前权限 / Schema / 领域护栏校验；
 * 写步骤 execute 为动态能力步骤，经统一 ActionIntent 冻结 → 确认（L2）→ 幂等执行 → 结果引用。
 *
 * <p>模型只负责提出操作与参数，不能绕过白名单、不能直接写库、也不能伪造题目关联
 * （保存笔记的题目关联一律取页面上下文 questionIds）。</p>
 */
@Component
public class CopilotActionScenario implements AiRunScenario {

    public static final String KIND = "copilot_action";
    static final String PROMPT_KEY = "copilot_action_plan";
    private static final int MAX_SUMMARY_CHARS = 200;
    private static final int MAX_TITLE_CHARS = 120;
    private static final int MAX_CONTENT_CHARS = 1900;
    private static final int MAX_ARRAY_ITEMS = 50;

    /** 允许 Copilot 执行操作模式选择的写能力白名单（均为可校验、可追溯、非破坏性操作）。 */
    static final Set<String> ALLOWED = Set.of(
            "note.create.confirmed", "note.update", "kb.doc.create", "memory.remember");

    private final AiModelGateway gateway;
    private final JdbcTemplate jdbc;
    private final ObjectMapper om;
    private final CapabilityRegistry registry;
    private final PlanValidator planValidator;

    public CopilotActionScenario(AiModelGateway gateway, JdbcTemplate jdbc, ObjectMapper om,
                                 CapabilityRegistry registry, PlanValidator planValidator) {
        this.gateway = gateway;
        this.jdbc = jdbc;
        this.om = om;
        this.registry = registry;
        this.planValidator = planValidator;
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
        // execute 为动态能力写步骤：真实能力键由 plan 步骤输出解析，运行时必须通过白名单与权限校验
        return List.of(StepDef.read("plan"), new StepDef("execute", null, true));
    }

    @Override
    public Set<String> allowedDynamicCapabilities() {
        return ALLOWED;
    }

    @Override
    public String resolveWriteCapability(RunContext ctx, StepDef step) {
        Map<String, Object> plan = ctx.outputs() == null ? null : ctx.outputs().get("plan");
        return plan == null ? null : str(plan.get("capabilityKey"));
    }

    @Override
    public StepResult executeReadStep(RunContext ctx, StepDef step) {
        if (!"plan".equals(step.key())) return StepResult.fail("未知步骤：" + step.key());
        try {
            return plan(ctx);
        } catch (BizException e) {
            return StepResult.fail(e.getMessage() == null ? "操作意图解析失败" : e.getMessage());
        } catch (Exception e) {
            return StepResult.fail("操作意图解析失败，可重试（已自动脱敏）");
        }
    }

    private StepResult plan(RunContext ctx) throws Exception {
        String query = CopilotRunSupport.queryOf(ctx);
        if (query.isBlank()) return StepResult.fail("请填写要执行的操作指令（例如：把这段内容保存为笔记…）");

        List<Capability> allowed = new ArrayList<>();
        for (String key : ALLOWED) {
            Capability cap = registry.find(key);
            if (cap != null && canUse(cap, ctx.auth())) allowed.add(cap);
        }
        if (allowed.isEmpty()) return StepResult.fail("当前账号没有可执行的 Copilot 操作权限");

        StringBuilder catalog = new StringBuilder();
        for (Capability cap : allowed) {
            catalog.append("- ").append(cap.key()).append("（").append(cap.title()).append("）：")
                    .append(cap.desc()).append("；参数定义 ").append(om.writeValueAsString(cap.params())).append('\n');
        }
        List<Long> contextQids = contextQuestionIds(ctx);
        String system = "你是考研书斋的 Copilot 操作规划器。根据用户指令，只从「允许的操作」中选择一个最匹配的操作，"
                + "并严格按参数定义抽取 args。你只能提出操作，不能声称已经执行或已经保存。"
                + "只输出 JSON 对象，格式为 {\"operation\":\"能力键\",\"args\":{...},\"summary\":\"一句话说明将执行什么\"}，"
                + "不要输出 JSON 以外的任何内容。";
        String user = "允许的操作：\n" + catalog
                + "页面上下文题目 ID：" + (contextQids.isEmpty() ? "（无）" : contextQids.toString()) + "\n"
                + "用户指令：" + query;

        if (CopilotRunSupport.outcomeUnknown(jdbc, ctx, "plan") && !CopilotRunSupport.allowUnknownRetry(ctx)) {
            return StepResult.fail(CopilotRunSupport.OUTCOME_UNKNOWN_MESSAGE);
        }
        String idem = CopilotRunSupport.nextIdempotencyKey(jdbc, ctx, "plan");
        AiModelGateway.ModelCallRequest req = new AiModelGateway.ModelCallRequest(
                "run-" + ctx.runId() + "-copilot-action-plan", String.valueOf(ctx.runId()), "plan", ctx.uid(),
                "COPILOT", null, List.of("TEXT", "JSON"), "PRIVATE",
                PROMPT_KEY, null, null, 2000, 30000, 0, "low", "NONE",
                idem, system, user, List.of());
        AiModelGateway.ModelCallResult res = gateway.call(req);
        if (!res.ok() || res.content() == null || res.content().isBlank()) {
            return StepResult.fail("模型未能解析操作意图，请重试");
        }
        Map<String, Object> parsed = parseObject(res.content());
        if (parsed == null) return StepResult.fail("模型返回的操作意图不是合法 JSON，请重试");

        String operation = str(parsed.get("operation"));
        if (operation == null || operation.isBlank()) operation = str(parsed.get("capabilityKey"));
        if (operation == null || !ALLOWED.contains(operation)) {
            return StepResult.fail("当前执行操作模式不支持该操作：" + operation + "（仅支持保存笔记、修改笔记、新建知识文档、记住一条记忆）");
        }
        // 白名单 / 已注册 / 当前账号权限
        planValidator.validateDynamicWrite(this, operation, ctx.auth());
        Capability cap = registry.find(operation);

        Map<String, Object> rawArgs = parsed.get("args") instanceof Map<?, ?> m ? castMap(m) : new LinkedHashMap<>();
        Map<String, Object> args;
        try {
            args = normalizeArgs(cap, rawArgs, contextQids);
        } catch (BizException e) {
            return StepResult.fail(e.getMessage());
        }
        AiRunScenario.StepDef execDef = new AiRunScenario.StepDef("execute", operation, true);
        try {
            planValidator.validateWriteArgs(execDef, args);
        } catch (BizException e) {
            return StepResult.fail(e.getMessage() == null ? "操作参数校验失败" : e.getMessage());
        }

        String summary = str(parsed.get("summary"));
        if (summary == null || summary.isBlank()) summary = cap.title();
        if (summary.length() > MAX_SUMMARY_CHARS) summary = summary.substring(0, MAX_SUMMARY_CHARS);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("capabilityKey", operation);
        out.put("capabilityTitle", cap.title());
        out.put("args", args);
        out.put("summary", summary);
        out.put("model", res.model());
        return StepResult.ok(out);
    }

    @Override
    public Map<String, Object> buildWriteArgs(RunContext ctx, StepDef step) {
        Map<String, Object> plan = ctx.outputs() == null ? null : ctx.outputs().get("plan");
        if (plan == null || !(plan.get("args") instanceof Map<?, ?> m)) return Map.of();
        return castMap(m);
    }

    // ==================== 参数规范化与领域护栏 ====================

    private Map<String, Object> normalizeArgs(Capability cap, Map<String, Object> raw, List<Long> contextQids) {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, String> schema = cap.params() == null ? Map.of() : cap.params();
        for (Map.Entry<String, String> e : schema.entrySet()) {
            String name = e.getKey();
            String decl = e.getValue() == null ? "string" : e.getValue();
            boolean required = decl.endsWith("!");
            String type = required ? decl.substring(0, decl.length() - 1) : decl;
            Object v = raw.get(name);
            if (v == null) {
                // 保存笔记的题目关联只取页面上下文，模型无需也无法提供 questionIds
                if (required && !("note.create.confirmed".equals(cap.key()) && "questionIds".equals(name))) {
                    throw new BizException(400, "操作参数缺少必填项：" + name);
                }
                continue;
            }
            switch (type) {
                case "number" -> out.put(name, toLong(name, v));
                case "bool", "boolean" -> out.put(name, toBool(name, v));
                case "array" -> out.put(name, toLongList(name, v));
                default -> out.put(name, String.valueOf(v).trim());
            }
        }
        switch (cap.key()) {
            case "note.create.confirmed" -> {
                // 题目关联只取页面上下文，绝不采信模型生成的 ID
                if (contextQids.isEmpty()) throw new BizException(400, "保存笔记需要先关联页面上下文题目 ID");
                String content = str(out.get("contentMd"));
                if (content == null || content.isBlank()) throw new BizException(400, "笔记正文不能为空");
                if (content.length() > MAX_CONTENT_CHARS) {
                    throw new BizException(400, "笔记正文超过 " + MAX_CONTENT_CHARS + " 字上限，请缩短后再执行");
                }
                String title = str(out.get("title"));
                out.put("title", truncate(title == null || title.isBlank() ? "Copilot 操作笔记" : title, MAX_TITLE_CHARS));
                out.put("questionIds", new ArrayList<>(contextQids));
            }
            case "note.update" -> {
                boolean hasField = out.containsKey("title") || out.containsKey("contentMd") || out.containsKey("questionIds");
                if (!hasField) throw new BizException(400, "修改笔记至少需要提供 title、contentMd 或 questionIds 之一");
                if (out.containsKey("title")) out.put("title", truncate(String.valueOf(out.get("title")), MAX_TITLE_CHARS));
                if (out.containsKey("contentMd")) {
                    String content = String.valueOf(out.get("contentMd"));
                    if (content.isBlank()) throw new BizException(400, "笔记正文不能为空");
                    if (content.length() > MAX_CONTENT_CHARS) {
                        throw new BizException(400, "笔记正文超过 " + MAX_CONTENT_CHARS + " 字上限，请缩短后再执行");
                    }
                }
            }
            case "kb.doc.create" -> {
                String title = str(out.get("title"));
                String content = str(out.get("contentMd"));
                if (title == null || title.isBlank()) throw new BizException(400, "知识文档标题不能为空");
                if (content == null || content.isBlank()) throw new BizException(400, "知识文档正文不能为空");
                out.put("title", truncate(title, MAX_TITLE_CHARS));
            }
            case "memory.remember" -> {
                String content = str(out.get("content"));
                if (content == null || content.isBlank()) throw new BizException(400, "要记住的内容不能为空");
            }
            default -> { /* 白名单内其他能力仅走 Schema 校验 */ }
        }
        return out;
    }

    private static Long toLong(String name, Object v) {
        if (v instanceof Number n) {
            double d = n.doubleValue();
            if (d != Math.rint(d)) throw new BizException(400, "操作参数 " + name + " 必须是整数");
            return n.longValue();
        }
        String s = String.valueOf(v).trim();
        if (!s.matches("-?\\d+")) throw new BizException(400, "操作参数 " + name + " 必须是整数");
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            throw new BizException(400, "操作参数 " + name + " 超出整数范围");
        }
    }

    private static Boolean toBool(String name, Object v) {
        if (v instanceof Boolean b) return b;
        String s = String.valueOf(v).trim().toLowerCase();
        if ("true".equals(s)) return true;
        if ("false".equals(s)) return false;
        throw new BizException(400, "操作参数 " + name + " 必须是布尔值");
    }

    private static List<Long> toLongList(String name, Object v) {
        if (!(v instanceof Collection<?> c)) throw new BizException(400, "操作参数 " + name + " 必须是数组");
        if (c.size() > MAX_ARRAY_ITEMS) throw new BizException(400, "操作参数 " + name + " 最多 " + MAX_ARRAY_ITEMS + " 项");
        List<Long> out = new ArrayList<>();
        for (Object x : c) out.add(toLong(name, x));
        return out;
    }

    private static List<Long> contextQuestionIds(RunContext ctx) {
        Map<String, Object> context = ctx.context() == null ? Map.of() : ctx.context();
        Object raw = context.get("questionIds");
        if (!(raw instanceof Collection<?> c)) return List.of();
        List<Long> out = new ArrayList<>();
        for (Object x : c) {
            if (x instanceof Number n && n.longValue() > 0) out.add(n.longValue());
            else if (x instanceof String s && s.trim().matches("\\d+")) {
                long id = Long.parseLong(s.trim());
                if (id > 0) out.add(id);
            }
            if (out.size() >= MAX_ARRAY_ITEMS) break;
        }
        return out;
    }

    private static boolean canUse(Capability cap, Collection<String> auth) {
        Collection<String> a = auth == null ? List.of() : auth;
        return cap.perms().isEmpty() || a.contains("system:admin")
                || cap.perms().stream().anyMatch(a::contains);
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max);
    }

    private Map<String, Object> parseObject(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.startsWith("```")) {
            int first = s.indexOf('\n');
            int last = s.lastIndexOf("```");
            if (first > 0 && last > first) s = s.substring(first + 1, last).trim();
        }
        int l = s.indexOf('{');
        int r = s.lastIndexOf('}');
        if (l < 0 || r <= l) return null;
        try {
            return om.readValue(s.substring(l, r + 1), LinkedHashMap.class);
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Map<?, ?> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
