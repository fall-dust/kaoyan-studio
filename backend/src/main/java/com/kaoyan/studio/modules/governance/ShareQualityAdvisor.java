package com.kaoyan.studio.modules.governance;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 共享包质量与敏感信息预检（方案 10.5、12，切片 4）。
 *
 * <p>铁律：本服务只输出「建议与风险提示」，绝不调用发布/下架/上架接口；
 * 实际发布仍由 SharePackService.publish + L3 确认（confirmPublic）完成。
 * 敏感信息只报告规则名称与定位，不把命中的完整密钥/号码回显到卡片或日志。</p>
 */
@Service
public class ShareQualityAdvisor {

    private record Rule(String name, String severity, String label, Pattern pattern) {}

    private static final List<Rule> RULES = List.of(
            new Rule("API_KEY", "HIGH", "疑似 API 密钥（sk-…）", Pattern.compile("sk-[A-Za-z0-9]{16,}")),
            new Rule("GITHUB_TOKEN", "HIGH", "疑似访问令牌", Pattern.compile("ghp_[A-Za-z0-9]{20,}")),
            new Rule("PRIVATE_KEY", "HIGH", "疑似私钥内容", Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----")),
            new Rule("ID_CARD", "HIGH", "疑似身份证号", Pattern.compile("(?<!\\d)\\d{17}[\\dXx](?!\\d)")),
            new Rule("PHONE", "WARN", "疑似手机号码", Pattern.compile("(?<!\\d)1[3-9]\\d{9}(?!\\d)")),
            new Rule("EMAIL", "WARN", "疑似邮箱地址", Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")),
            new Rule("LOCAL_PATH", "WARN", "包含本机个人目录路径", Pattern.compile("[A-Za-z]:\\\\Users\\\\[^\\s]+|/home/[a-z0-9_]+/"))
    );

    private final JdbcTemplate jdbc;

    public ShareQualityAdvisor(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Map<String, Object> precheck(String uid, List<Long> questionIds, String title, String description) {
        List<Long> ids = questionIds == null ? List.of() : questionIds.stream().distinct().limit(200).toList();
        List<Map<String, Object>> findings = new ArrayList<>();
        List<Long> forbiddenIds = new ArrayList<>();
        int missingAnswer = 0;

        scanText(title, null, "标题", findings);
        scanText(description, null, "简介", findings);

        if (!ids.isEmpty()) {
            String in = String.join(",", ids.stream().map(String::valueOf).toList());
            for (Map<String, Object> q : jdbc.queryForList(
                    "SELECT id, q_type, stem_md, answer_md, analysis_md, scope_type, uid FROM studio_question WHERE id IN (" + in + ")")) {
                long qid = ((Number) q.get("id")).longValue();
                String owner = q.get("uid") == null ? "" : String.valueOf(q.get("uid"));
                String scope = q.get("scope_type") == null ? "" : String.valueOf(q.get("scope_type"));
                if (!("USER".equals(scope) && owner.equals(uid))) {
                    forbiddenIds.add(qid);
                    addFinding(findings, "NOT_OWNED", "HIGH", qid, "该题不是本人私有题，公开发布将被权限校验拒绝");
                    continue;
                }
                String stem = str(q.get("stem_md"));
                String ans = str(q.get("answer_md"));
                String ana = str(q.get("analysis_md"));
                if (ans.isBlank()) {
                    missingAnswer++;
                    addFinding(findings, "NO_ANSWER", "WARN", qid, "缺少参考答案，建议补充后再公开发布");
                }
                if (ana.isBlank()) {
                    addFinding(findings, "NO_ANALYSIS", "INFO", qid, "缺少解析说明，补充解析有助于购买者理解");
                }
                scanText(stem, qid, "题干", findings);
                scanText(ans, qid, "答案", findings);
                scanText(ana, qid, "解析", findings);
            }
        }

        long highCount = findings.stream().filter(f -> "HIGH".equals(f.get("severity"))).count();
        long warnCount = findings.stream().filter(f -> "WARN".equals(f.get("severity"))).count();
        StringBuilder summary = new StringBuilder();
        summary.append("质检建议（仅供参考，不会自动发布）：共检查 ").append(ids.size()).append(" 题，")
                .append("高风险提醒 ").append(highCount).append(" 项、一般提醒 ").append(warnCount)
                .append(" 项、提示 ").append(findings.size() - highCount - warnCount).append(" 项");
        if (highCount > 0 || !forbiddenIds.isEmpty()) {
            summary.append("；建议先处理敏感信息或归属问题再确认发布");
        } else if (warnCount > 0) {
            summary.append("；确认无隐私泄露后可继续走正常发布确认");
        } else {
            summary.append("；未发现明显敏感信息");
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("questionCount", ids.size());
        out.put("forbiddenIds", forbiddenIds);
        out.put("missingAnswerCount", missingAnswer);
        out.put("highCount", highCount);
        out.put("warnCount", warnCount);
        out.put("findings", findings.stream().limit(50).toList());
        out.put("findingTruncated", findings.size() > 50);
        out.put("summary", summary.toString());
        out.put("autoPublished", false);
        return out;
    }

    private void scanText(String text, Long qid, String part, List<Map<String, Object>> findings) {
        if (text == null || text.isEmpty()) return;
        for (Rule r : RULES) {
            if (r.pattern().matcher(text).find()) {
                addFinding(findings, r.name(), r.severity(), qid, part + "中" + r.label + "，公开发布前请确认或脱敏");
            }
        }
    }

    private static void addFinding(List<Map<String, Object>> list, String type, String severity, Long qid, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("severity", severity);
        if (qid != null) m.put("questionId", qid);
        m.put("message", message);
        list.add(m);
    }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }
}
