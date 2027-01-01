package com.kaoyan.studio.modules.ai.run;

import com.kaoyan.studio.modules.kb.v2.HybridRetriever;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 全站学习 Copilot「检索依据」模式（方案 10.1）：单一只读步骤 evidence，
 * 走统一混合检索并返回 retrievalId 与 [K1]… 引用，不调用模型、不写库。
 *
 * <p>与笔记草稿的 evidence 步骤复用同一份检索口径（CopilotRunSupport.retrieveEvidence），
 * 权限判断下推检索器，降级/无依据显式标注。</p>
 */
@Component
public class CopilotEvidenceScenario implements AiRunScenario {

    public static final String KIND = "copilot_evidence";
    private static final int EVIDENCE_LIMIT = 8;

    private final HybridRetriever retriever;

    public CopilotEvidenceScenario(HybridRetriever retriever) {
        this.retriever = retriever;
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
        return List.of(StepDef.read("evidence"));
    }

    @Override
    public StepResult executeReadStep(RunContext ctx, StepDef step) {
        if (!"evidence".equals(step.key())) return StepResult.fail("未知只读步骤：" + step.key());
        String query = CopilotRunSupport.queryOf(ctx);
        if (query.isBlank()) return StepResult.fail("缺少检索内容，无法查依据");
        Map<String, Object> out = CopilotRunSupport.retrieveEvidence(retriever, ctx, EVIDENCE_LIMIT);
        out.put("query", query);
        return StepResult.ok(out);
    }

    @Override
    public Map<String, Object> buildWriteArgs(RunContext ctx, StepDef step) {
        throw new IllegalStateException("检索依据场景不包含任何写步骤");
    }
}
