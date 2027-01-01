package com.kaoyan.studio.modules.ai.run;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 全站学习 Copilot「发起后台任务」模式（切片 11，方案 10.1）：
 * 只读步骤 prepare 校验页面上下文里的本人题目 ID（1–50 道），
 * 写步骤 start 通过统一能力 {@code tutor.start}（L2 确认）调用 TutorService 既有入队逻辑：
 * 1 题为单题 AI 精讲，多题为批量 AI 精讲；入队后进度 / 取消 / 结果全部由后台任务中心承接。
 *
 * <p>题目 ID 与任务要求只取页面上下文，不采信模型生成；模型调用发生在真正执行精讲的后台任务中，
 * 本运行本身只负责「经用户确认后安全发起任务」。</p>
 */
@Component
public class CopilotBackgroundTaskScenario implements AiRunScenario {

    public static final String KIND = "copilot_background_task";
    private static final int MAX_QUESTIONS = 50;
    private static final int MAX_FEEDBACK_CHARS = 1000;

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
        return List.of(StepDef.read("prepare"), StepDef.write("start", "tutor.start"));
    }

    @Override
    public StepResult executeReadStep(RunContext ctx, StepDef step) {
        if (!"prepare".equals(step.key())) return StepResult.fail("未知步骤：" + step.key());
        Map<String, Object> context = ctx.context() == null ? Map.of() : ctx.context();
        List<Long> ids = contextQuestionIds(context);
        if (ids.isEmpty()) {
            return StepResult.fail("发起 AI 精讲后台任务需要至少一道页面上下文题目 ID");
        }
        if (ids.size() > MAX_QUESTIONS) {
            return StepResult.fail("单次最多为 " + MAX_QUESTIONS + " 道题发起 AI 精讲后台任务");
        }
        String feedback = feedbackOf(context);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("questionIds", ids);
        out.put("count", ids.size());
        out.put("taskType", ids.size() == 1 ? "single" : "batch");
        out.put("feedback", feedback);
        return StepResult.ok(out);
    }

    @Override
    public Map<String, Object> buildWriteArgs(RunContext ctx, StepDef step) {
        Map<String, Object> prep = ctx.outputs() == null ? null : ctx.outputs().get("prepare");
        if (prep == null) return Map.of();
        Map<String, Object> args = new LinkedHashMap<>();
        Object ids = prep.get("questionIds");
        args.put("questionIds", ids instanceof List<?> l ? new ArrayList<>(l) : List.of());
        String feedback = prep.get("feedback") == null ? "" : String.valueOf(prep.get("feedback"));
        if (!feedback.isBlank()) args.put("feedback", feedback);
        return args;
    }

    private static List<Long> contextQuestionIds(Map<String, Object> context) {
        Object raw = context.get("questionIds");
        if (!(raw instanceof List<?> list)) return List.of();
        List<Long> out = new ArrayList<>();
        for (Object o : list) {
            if (o == null) continue;
            long id;
            if (o instanceof Number n) id = n.longValue();
            else {
                String s = String.valueOf(o).trim();
                if (!s.matches("\\d+")) continue;
                try {
                    id = Long.parseLong(s);
                } catch (NumberFormatException e) {
                    continue;
                }
            }
            if (id > 0 && !out.contains(id)) out.add(id);
        }
        return out;
    }

    private static String feedbackOf(Map<String, Object> context) {
        Object v = context.get("question");
        if (v == null) v = context.get("query");
        if (v == null) v = context.get("instruction");
        if (v == null) return "";
        String s = String.valueOf(v).trim();
        return s.length() > MAX_FEEDBACK_CHARS ? s.substring(0, MAX_FEEDBACK_CHARS) : s;
    }
}
