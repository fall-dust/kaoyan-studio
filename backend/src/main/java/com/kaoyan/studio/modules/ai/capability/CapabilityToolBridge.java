package com.kaoyan.studio.modules.ai.capability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 能力 ↔ 模型 的协议桥：AiEngine 不支持原生 function calling，这里用「JSON 协议」等效实现。
 * 1) 把当前账号可用能力清单注入提示词；
 * 2) 解析模型返回的 {"calls":[{key,args,why}]}；
 * 3) 把执行结果回填给模型做最终回答。
 */
@Service
public class CapabilityToolBridge {

    public record Call(String key, Map<String, Object> args, String why) {}

    /**
     * 命中这些词时先走能力循环，否则直接回答，避免每句话都多花一次模型调用。
     * 刻意不用「把 / 最近 / 上次」这类日常高频字——否则几乎每句中文都会误触发能力决策。
     */
    private static final List<String> ACTION_WORDS = List.of(
            "帮我", "请帮我", "替我", "新建", "创建", "添加", "加一道", "改一下", "修改一下", "更新一下",
            "挪到", "移到", "调整顺序", "重排", "排序",
            "删除", "删掉", "移除", "重命名", "改名",
            "记住", "忘掉", "忘记这条",
            "检索知识", "搜一下知识", "知识库里", "在知识库",
            "我的笔记", "列出笔记", "我的题目", "查题", "看一下题",
            "学习画像", "薄弱章节", "错题池",
            "我有哪些菜单", "菜单列表", "调整菜单",
            "重建索引", "同步索引", "发布共享", "撤回共享", "下架共享");

    private final CapabilityRegistry registry;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public CapabilityToolBridge(CapabilityRegistry registry) {
        this.registry = registry;
    }

    public boolean looksLikeAction(String text) {
        if (text == null || text.isBlank()) return false;
        String t = text.trim();
        // 过短的闲聊不触发；纯概念问答通常不会以操作动词开头且不含清单词
        if (t.length() < 4) return false;
        return ACTION_WORDS.stream().anyMatch(t::contains);
    }

    /** 给模型的决策提示词：要么输出调用 JSON，要么明确回答「无需操作」。 */
    public String decisionSystemPrompt() {
        StringBuilder sb = new StringBuilder();
        sb.append("你是系统能力调度器。判断用户最新消息是否需要在系统内执行操作（查询/新建/修改/删除/排序等）。\n");
        sb.append("若需要操作，只输出一个 JSON 对象，不要任何解释、不要 Markdown 代码块：\n");
        sb.append("{\"calls\":[{\"key\":\"能力键\",\"args\":{...},\"why\":\"一句理由\"}]}\n");
        sb.append("单轮最多 3 个调用；参数必须是 JSON 值；不要发明未列出的能力键。\n");
        sb.append("若不需要操作（纯聊天、概念讲解、写作），只输出 {\"calls\":[]}。\n\n");
        sb.append("当前账号可用的能力清单（只有这些可调用）：\n");
        for (Capability c : registry.listFor(authorities())) {
            sb.append("- ").append(c.key()).append("：").append(c.desc())
                    .append("｜参数：").append(c.paramsBrief());
            String constraint = c.constraintBrief();
            if (!constraint.isEmpty()) sb.append("｜取值约束：").append(constraint);
            sb.append("｜风险：").append(c.riskLevel()).append('\n');
        }
        return sb.toString();
    }

    private java.util.Collection<String> authorities() {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (auth == null) return List.of();
        return auth.getAuthorities().stream().map(a -> a.getAuthority()).toList();
    }

    /** 能力清单提示词片段（注入正式回答，让模型知道本次可以做什么）。 */
    public String catalogPrompt() {
        List<Capability> list = registry.listFor(authorities());
        if (list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("【本账号可用的系统操作能力（通过后端能力注册表执行，权限与界面一致）】\n");
        for (Capability c : list) sb.append("- ").append(c.title()).append("（").append(c.key()).append("）：").append(c.desc()).append('\n');
        return sb.toString();
    }

    public List<Call> parse(String modelOutput) {
        List<Call> out = new ArrayList<>();
        String json = extractJson(modelOutput);
        if (json == null) return out;
        try {
            JsonNode root = objectMapper.readTree(json);
            JsonNode calls = root.path("calls");
            if (!calls.isArray()) return out;
            for (JsonNode node : calls) {
                String key = node.path("key").asText("");
                if (key.isBlank()) continue;
                Map<String, Object> args = new LinkedHashMap<>();
                JsonNode argsNode = node.path("args");
                if (argsNode.isObject()) {
                    argsNode.fieldNames().forEachRemaining(f -> {
                        JsonNode v = argsNode.get(f);
                        args.put(f, toJava(v));
                    });
                }
                out.add(new Call(key.trim(), args, node.path("why").asText("")));
                if (out.size() >= 3) break;
            }
        } catch (Exception ignored) {
            // 模型输出不是合法 JSON：视为无需操作
        }
        return out;
    }

    private Object toJava(JsonNode v) {
        if (v == null || v.isNull()) return null;
        if (v.isNumber()) return v.numberValue();
        if (v.isBoolean()) return v.booleanValue();
        if (v.isArray()) {
            List<Object> list = new ArrayList<>();
            v.forEach(x -> list.add(toJava(x)));
            return list;
        }
        if (v.isObject()) {
            Map<String, Object> m = new LinkedHashMap<>();
            v.fieldNames().forEachRemaining(f -> m.put(f, toJava(v.get(f))));
            return m;
        }
        return v.asText();
    }

    /** 从可能夹带 Markdown 代码块的输出中抠出第一个完整的 JSON 对象。 */
    private String extractJson(String text) {
        if (text == null) return null;
        int start = text.indexOf('{');
        if (start < 0) return null;
        int depth = 0;
        boolean inStr = false;
        boolean esc = false;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inStr) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inStr = false;
                continue;
            }
            if (c == '"') inStr = true;
            else if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) return text.substring(start, i + 1);
            }
        }
        return null;
    }

    /** 执行结果回填块（供最终回答引用）。 */
    public String renderOutcomes(List<Map<String, Object>> outcomes) {
        if (outcomes.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("【系统操作执行结果（由后端能力注册表真实执行，请据此如实汇报，不要编造未执行的动作）】\n");
        for (Map<String, Object> o : outcomes) {
            sb.append("- ").append(o.getOrDefault("title", o.get("key")))
                    .append(o.get("ok") == Boolean.FALSE ? " 失败：" + o.getOrDefault("error", "未知错误")
                            : Boolean.TRUE.equals(o.get("needConfirm")) ? " 需用户确认：" + previewSummary(o) : " 已执行成功")
                    .append('\n');
            if (o.get("undoBatchCode") != null) sb.append("  可撤销批次：").append(o.get("undoBatchCode")).append('\n');
        }
        return sb.toString();
    }

    private String previewSummary(Map<String, Object> o) {
        Object p = o.get("preview");
        if (p instanceof Map<?, ?> m && m.get("summary") != null) return String.valueOf(m.get("summary"));
        return "影响面较大";
    }
}
