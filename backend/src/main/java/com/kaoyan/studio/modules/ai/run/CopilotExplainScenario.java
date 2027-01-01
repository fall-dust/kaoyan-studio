package com.kaoyan.studio.modules.ai.run;

import com.kaoyan.studio.modules.ai.v2.AiModelGateway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 全站学习 Copilot「只解释」模式（方案 10.1）：单一只读步骤 explain，纯模型讲解，不检索、不写库。
 *
 * <p>与「检索依据」「生成草稿」共用同一套运行事实源、上下文提取与 OUTCOME_UNKNOWN 重试门禁；
 * 讲解内容不采信、不声称知识库引用，需要引用时明确引导用户走检索依据模式。</p>
 */
@Component
public class CopilotExplainScenario implements AiRunScenario {

    public static final String KIND = "copilot_explain";
    public static final String PROMPT_KEY = "copilot_explain";
    private static final int MAX_ANSWER_CHARS = 4000;

    private static final String SYSTEM_PROMPT =
            "你是考研学习搭子，只负责解释题目或知识点，不执行任何写操作、不检索知识库、不编造引用编号。"
                    + "如需知识库依据，请提示用户改用「检索依据」模式。请用清晰的 Markdown 分点讲解，必要时举例，语言简洁准确。";

    private final AiModelGateway gateway;
    private final JdbcTemplate jdbc;

    public CopilotExplainScenario(AiModelGateway gateway, JdbcTemplate jdbc) {
        this.gateway = gateway;
        this.jdbc = jdbc;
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
        return List.of(StepDef.read("explain"));
    }

    @Override
    public StepResult executeReadStep(RunContext ctx, StepDef step) {
        if (!"explain".equals(step.key())) return StepResult.fail("未知只读步骤：" + step.key());
        return explain(ctx);
    }

    @Override
    public Map<String, Object> buildWriteArgs(RunContext ctx, StepDef step) {
        throw new IllegalStateException("只解释场景不包含任何写步骤");
    }

    private StepResult explain(RunContext ctx) {
        String query = CopilotRunSupport.queryOf(ctx);
        if (query.isBlank()) return StepResult.fail("缺少需要解释的题目或知识点内容");

        // 重试三态区分（方案 7.4）：OUTCOME_UNKNOWN 不盲目重放，需显式 allowUnknownRetry
        if (CopilotRunSupport.outcomeUnknown(jdbc, ctx, "explain") && !CopilotRunSupport.allowUnknownRetry(ctx)) {
            return StepResult.fail(CopilotRunSupport.OUTCOME_UNKNOWN_MESSAGE);
        }
        String idemKey = CopilotRunSupport.nextIdempotencyKey(jdbc, ctx, "explain");
        String user = "【需要解释的题目/知识点】\n" + query + "\n\n"
                + "请直接给出讲解；不要虚构引用编号，不要声称引用了知识库。";

        AiModelGateway.ModelCallRequest req = new AiModelGateway.ModelCallRequest(
                null, String.valueOf(ctx.runId()), "explain", ctx.uid(), "COPILOT",
                null, List.of("TEXT"), "PRIVATE",
                PROMPT_KEY, null, null,
                2000, null, 0, null, null,
                idemKey,
                SYSTEM_PROMPT, user, List.of());
        try {
            AiModelGateway.ModelCallResult r = gateway.call(req);
            String answer = r.content() == null ? "" : r.content().trim();
            if (answer.isEmpty()) return StepResult.fail("模型未返回解释内容，可重试");
            if (answer.length() > MAX_ANSWER_CHARS) answer = answer.substring(0, MAX_ANSWER_CHARS);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("answerMd", answer);
            out.put("model", r.model());
            out.put("question", query);
            out.put("citedKb", false);
            return StepResult.ok(out);
        } catch (Exception e) {
            // 模型故障不得拖垮页面：以失败步骤呈现，可重试
            return StepResult.fail(e.getMessage() == null ? "模型调用失败" : e.getMessage());
        }
    }
}
