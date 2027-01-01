package com.kaoyan.studio.modules.ai.run;

import com.kaoyan.studio.modules.study.v2.MasteryService;
import com.kaoyan.studio.modules.study.v2.StudyPlanService;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 学习诊断与计划场景（方案 10.2）：diagnose（程序重算证据化学习状态） →
 * recommend（生成带理由与证据的练习推荐，纯预演不写库） →
 * save（L2 能力 study.plan.activate，ActionIntent 确认后生效）。
 */
@Component
public class StudyPlanScenario implements AiRunScenario {

    public static final String KIND = "study_plan";

    private final MasteryService masteryService;
    private final StudyPlanService studyPlanService;

    public StudyPlanScenario(MasteryService masteryService, StudyPlanService studyPlanService) {
        this.masteryService = masteryService;
        this.studyPlanService = studyPlanService;
    }

    @Override public String kind() { return KIND; }
    @Override public int schemaVersion() { return 1; }

    @Override public List<StepDef> steps() {
        return List.of(StepDef.read("diagnose"), StepDef.read("recommend"),
                StepDef.write("save", "study.plan.activate"));
    }

    @Override
    public StepResult executeReadStep(RunContext ctx, StepDef step) {
        if ("diagnose".equals(step.key())) {
            List<Map<String, Object>> states = masteryService.recomputeAndSave(ctx.uid());
            long weak = states.stream().filter(s -> "WEAK".equals(s.get("status"))).count();
            long insuff = states.stream().filter(s -> "INSUFFICIENT".equals(s.get("status"))).count();
            return StepResult.ok(Map.of("totalKps", states.size(), "weakCount", weak, "insufficientCount", insuff));
        }
        if ("recommend".equals(step.key())) {
            int limit = 12;
            Object l = ctx.context().get("limit");
            if (l instanceof Number n) limit = n.intValue();
            else if (l != null) {
                try { limit = Integer.parseInt(String.valueOf(l)); } catch (Exception ignored) { }
            }
            return StepResult.ok(studyPlanService.recommend(ctx.uid(), limit));
        }
        return StepResult.fail("未知步骤：" + step.key());
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Object> buildWriteArgs(RunContext ctx, StepDef step) {
        Map<String, Object> rec = ctx.outputs().getOrDefault("recommend", Map.of());
        Object items = rec.get("items");
        if (!(items instanceof List<?> list) || list.isEmpty()) {
            throw new com.kaoyan.studio.common.BizException(400, "当前没有可推荐的练习题目，未生成空计划");
        }
        String title = ctx.context().get("title") instanceof String s && !s.isBlank() ? s : String.valueOf(rec.getOrDefault("title", "学习计划"));
        String goal = ctx.context().get("goal") instanceof String s && !s.isBlank() ? s : String.valueOf(rec.getOrDefault("goal", ""));
        String summary = String.valueOf(rec.getOrDefault("diagnosisSummary", ""));
        return Map.of(
                "runId", ctx.runId(),
                "title", title.length() > 190 ? title.substring(0, 190) : title,
                "goal", goal.length() > 450 ? goal.substring(0, 450) : goal,
                "items", items,
                "diagnosisSummary", summary.length() > 1000 ? summary.substring(0, 1000) : summary);
    }
}
