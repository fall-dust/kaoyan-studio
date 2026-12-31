package com.kaoyan.studio.modules.ai;

import com.kaoyan.studio.modules.kb.KbSearchService;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 统一「知识上下文」构建器：所有 AI 调用点（对话 / 精讲 / 判分）在生成前都经过这里，
 * 保证「懂业务、知系统、有记忆」的口径一致，并且知识片段一定带可点击的引用来源。
 * 无命中时返回空提示词（不注入任何占位文字），避免污染模型输出。
 */
@Service
public class KbContextService {

    public record Context(String promptText, List<Map<String, Object>> citations) {
        public boolean empty() {
            return promptText == null || promptText.isBlank();
        }
    }

    private final KbSearchService searchService;

    public KbContextService(KbSearchService searchService) {
        this.searchService = searchService;
    }

    /**
     * @param intent  CHAT / TUTOR / GRADE / GENERATE / EXPLAIN，决定检索侧重
     * @param query   检索词（通常是用户最新问题或题目关键信息）
     * @param budget  提示词预算（约等于中文字符数上限）
     */
    public Context build(String intent, String query, int budget) {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) return new Context("", List.of());
        String intentKey = intent == null ? "CHAT" : intent.toUpperCase();
        int limit = "GRADE".equals(intentKey) ? 4 : 6;
        int budgetChars = Math.max(400, budget);

        List<KbSearchService.Hit> hits = new ArrayList<>();
        if ("GRADE".equals(intentKey) || "TUTOR".equals(intentKey)) {
            hits.addAll(searchService.search(q, "question", null, limit));
            hits.addAll(searchService.search(q, "note", null, 2));
        } else if ("DOC".equals(intentKey)) {
            hits.addAll(searchService.search(q, "doc", null, limit));
        } else {
            hits.addAll(searchService.search(q, "all", null, limit));
        }
        // 去重（同 chunk 只保留一次）并截断到预算
        Map<Long, KbSearchService.Hit> uniq = new LinkedHashMap<>();
        for (KbSearchService.Hit h : hits) uniq.putIfAbsent(h.chunkId(), h);

        StringBuilder sb = new StringBuilder();
        List<Map<String, Object>> citations = new ArrayList<>();
        int used = 0;
        int idx = 1;
        for (KbSearchService.Hit h : uniq.values()) {
            String body = h.text().replace("\n", " ");
            int budgetPerHit = Math.max(160, budgetChars / Math.max(1, Math.min(uniq.size(), 6)));
            if (body.length() > budgetPerHit) body = body.substring(0, budgetPerHit) + "…";
            if (used + body.length() > budgetChars && idx > 1) break;
            used += body.length();
            String label = switch (h.refType() == null ? "DOC" : h.refType()) {
                case "QUESTION" -> "题目 " + (h.refName() == null ? h.docTitle() : h.refName());
                case "NOTE" -> "笔记《" + h.refName() + "》";
                case "STATS" -> "学习画像";
                default -> "文档《" + h.docTitle() + "》" + (h.heading().isBlank() ? "" : " · " + h.heading());
            };
            sb.append("[K").append(idx).append("] 来源：").append(label).append("  片段：").append(body).append('\n');
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("no", "K" + idx);
            c.put("chunkId", h.chunkId());
            c.put("docId", h.docId());
            c.put("docTitle", h.docTitle());
            c.put("heading", h.heading());
            c.put("refType", h.refType() == null ? "DOC" : h.refType());
            c.put("refId", h.refId());
            c.put("refName", h.refName());
            c.put("snippet", h.snippet());
            citations.add(c);
            idx++;
        }
        if (sb.isEmpty()) return new Context("", List.of());
        String prompt = "【系统知识检索结果（按相关度排序，共 " + citations.size() + " 条；引用时请在句末标注编号，如 [K1]）】\n"
                + sb
                + "引用规则：只允许使用上面出现过的编号；若上面没有可用知识，禁止编造编号与来源。\n";
        return new Context(prompt, citations);
    }
}
