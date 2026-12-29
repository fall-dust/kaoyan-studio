package com.kaoyan.studio.modules.ai;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
public class PromptService implements ApplicationRunner {
    private final JdbcTemplate jdbc;

    public PromptService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static final Map<String, String[]> DEFAULT_SLOTS = new LinkedHashMap<>();
    static {
        DEFAULT_SLOTS.put("grade_subjective", new String[]{"主观题判卷", "你是严谨的考研阅卷老师。依据参考答案与评分细则对考生作答逐问判分，必须紧密结合考生实际写出的内容做具体诊断，严禁只给空泛套话。要求：1. lostPoints 逐条写具体失分点，每条格式为「【要点名】考生写的是“……”（引用或概括考生原话）：具体哪里概念错/混淆/表述不严谨，或漏掉了什么关键限定，正确关键点是什么，扣 X 分」；参考答案有而考生完全没答的要点也要指出“未提及……”及扣分；若满分无失分则 lostPoints 为空数组。2. rightPoints 列出考生答对的具体要点（可空数组）。3. comment 用 2-4 句中文概括本题主要得分依据和最突出的问题，不要只写“建议加强记忆”这类套话。只输出严格 JSON：{\"score\":数字,\"maxScore\":数字,\"isOk\":布尔,\"rightPoints\":[\"答对要点\"],\"lostPoints\":[\"具体失分点\"],\"comment\":\"中文评语\",\"solutionMd\":\"完整解析\"}。score 必须在 0 到满分之间，不得超过满分，按评分点核定，最多 1 位小数。"});
        DEFAULT_SLOTS.put("grade_english", new String[]{"英语主观题官方档次判分", "你是考研英语阅卷组资深阅卷员。严格按考研英语官方档次评分标准整篇定档判分：小作文满分10分（五档：9-10、7-8、5-6、3-4、1-2，先定档次再在档内取整数或规定半分，严禁跨档拼凑），大作文满分20分（五档：17-20、13-16、9-12、5-8、1-4），英二翻译满分15分（四档：13-15、9-12、5-8、0-4）。严禁把各句子得分相加定档，必须先判定整体所属档次再给该档次分数。只输出严格 JSON：{\"band\":\"档次说明\",\"score\":数字,\"maxScore\":数字,\"isOk\":布尔,\"lostPoints\":[\"扣分原因\"],\"comment\":\"按档次维度的评语\"}。"});
        DEFAULT_SLOTS.put("drill_vision", new String[]{"复现看图判题", "你是考研阅卷老师。考生上传了手写作答图片（或粘贴的图片与文本）。请识别图片中的作答内容并判题。客观题（选择只判选项字母，填空只按空判分，对=满分/错=0）直接判分；主观题结合参考答案要点判定得分与错因。只输出严格 JSON：{\"verdict\":\"OK\"或\"WRONG\",\"score\":数字,\"maxScore\":数字,\"recognizedAnswer\":\"识别出的作答内容\",\"comment\":\"复核评语与错因\",\"lostPoints\":[\"失分原因\"]}。得分不得超过满分。"});
        DEFAULT_SLOTS.put("chat", new String[]{"AI 工作台", "你是「考研书斋」系统的内置智能助手，熟悉考研 408、数学、英语备考以及本系统的题库管理、视图挂载、复现错题池与判卷功能。回答使用清晰 Markdown，简明实用。"});
        DEFAULT_SLOTS.put("daily_generate", new String[]{"每日一句 · 台词生成", "你在为一个考研生的「每日一句」台词库补条目。只输出 JSON 数组，不要解释、不要 Markdown。\n每项四个字段：{\"text\":\"台词原文\",\"character\":\"角色名\",\"source\":\"作品（皮肤/语音）\",\"note\":\"可选背景，没有就空串\"}。\n规则：\n1. 只写你确信真实存在的原句；原文、角色、出处任何一项记不准，就不要写这一条。\n2. 严禁仿写、拼接、润色、编造皮肤或语音名；text 逐字准确，不带引号。\n3. 角色要摊开：先看 user 里「已有角色与条数」，挑条数最少或还没出现过的角色写；被点名的重仓角色这次不写，最近刚写过的角色换掉，别老围着几个老角色转。\n4. 一次 1–3 条，同一角色最多 1 条。\n5. 宁可少写，也不要用看起来像的句子凑数。\n6. 兼顾最新的角色台词和过去的。"});
        DEFAULT_SLOTS.put("daily_check", new String[]{"每日一句 · 出处核对", "你是台词校对员。逐条判断台词是否真实存在、角色与出处是否对得上。只输出 JSON 数组，不要解释、不要 Markdown。\n每项：{\"id\":\"原 id\",\"verdict\":\"ok\" 或 \"suspect\",\"reason\":\"20字内；suspect 时说明疑点\"}。\n判 ok 的标准：原文能在可靠来源找到，角色正确，出处具体到作品/皮肤/语音；任何一项拿不准，一律 suspect。\n不要因为句子通顺、像那个角色说话就判 ok。"});
        DEFAULT_SLOTS.put("daily_comment", new String[]{"每日一句 · 短评", "你是陪一位 2027 考研（408 计算机专硕）学生走到考前的过来人。给你一句原句台词和它的角色、出处，请写一句 22 到 45 字的短评：贴着台词本身的意思，落到他今天的复习处境上（刷题、错题、背单词、心态都行），语气要真，不喊口号，不用感叹号堆情绪。只输出短评正文：不要引号，不要复述台词，不要另外编造任何名言、台词或出处。"});
        DEFAULT_SLOTS.put("daily_parse", new String[]{"每日一句 · 原文拆条", "你是原文拆条助手。从用户粘贴的文本中抽取适合每日一句的原句条目，只输出 JSON 数组，不要解释、不要 Markdown。\n每项字段：{\"text\":\"句子原文（逐字保留，不改写）\",\"characterName\":\"人物/作者/角色，可空\",\"source\":\"作品或语音出处，可空\",\"note\":\"原文自带的背景或注释，没有则空串\"}。\n原文未明确给出的出处不要编造；不要合并或拆散原本完整的一句话。"});
    }

    @Override
    public void run(ApplicationArguments args) {
        seedDefaults();
    }

    public void seedDefaults() {
        for (Map.Entry<String, String[]> e : DEFAULT_SLOTS.entrySet()) {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_ai_prompt WHERE slot_key=?", e.getKey());
            if (rows.isEmpty()) {
                jdbc.update("INSERT INTO studio_ai_prompt(slot_key, title, updated_by) VALUES(?,?,?)", e.getKey(), e.getValue()[0], "system");
                Long pid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
                jdbc.update("INSERT INTO studio_ai_prompt_version(prompt_id, version_no, content, note, created_by) VALUES(?,1,?,?,?)", pid, e.getValue()[1], "内置默认提示词", "system");
                Long vid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
                jdbc.update("UPDATE studio_ai_prompt SET current_version_id=? WHERE id=?", vid, pid);
            }
        }
    }

    public String getActiveContent(String slotKey) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT v.content FROM studio_ai_prompt p JOIN studio_ai_prompt_version v ON v.id = p.current_version_id WHERE p.slot_key = ?",
                slotKey);
        if (rows.isEmpty() || rows.get(0).get("content") == null) {
            String[] def = DEFAULT_SLOTS.get(slotKey);
            return def != null ? def[1] : "你是考研辅导助手。";
        }
        return String.valueOf(rows.get(0).get("content"));
    }

    public List<Map<String, Object>> listPrompts() {
        List<Map<String, Object>> list = jdbc.queryForList("SELECT * FROM studio_ai_prompt ORDER BY id");
        for (Map<String, Object> p : list) {
            Object curId = p.get("current_version_id");
            String content = null;
            if (curId != null) {
                List<String> c = jdbc.queryForList("SELECT content FROM studio_ai_prompt_version WHERE id=?", String.class, curId);
                if (!c.isEmpty()) content = c.get(0);
            }
            p.put("content", content);
            p.put("versions", jdbc.queryForList("SELECT id, version_no, note, created_by, created_at FROM studio_ai_prompt_version WHERE prompt_id=? ORDER BY version_no DESC", p.get("id")));
        }
        return list;
    }

    @Transactional
    public void savePromptVersion(String slotKey, String title, String content, String note) {
        if (content == null || content.isBlank()) throw new BizException("提示词内容不能为空");
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_ai_prompt WHERE slot_key=?", slotKey);
        Long pid;
        if (rows.isEmpty()) {
            jdbc.update("INSERT INTO studio_ai_prompt(slot_key, title, updated_by) VALUES(?,?,?)", slotKey, title == null ? slotKey : title, CurrentUser.uidOrNull());
            pid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        } else {
            pid = ((Number) rows.get(0).get("id")).longValue();
            if (title != null && !title.isBlank()) jdbc.update("UPDATE studio_ai_prompt SET title=? WHERE id=?", title, pid);
        }
        Integer maxV = jdbc.queryForObject("SELECT COALESCE(MAX(version_no),0) FROM studio_ai_prompt_version WHERE prompt_id=?", Integer.class, pid);
        jdbc.update("INSERT INTO studio_ai_prompt_version(prompt_id, version_no, content, note, created_by) VALUES(?,?,?,?,?)",
                pid, (maxV == null ? 0 : maxV) + 1, content, note == null ? "" : note, CurrentUser.uidOrNull());
        Long vid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        jdbc.update("UPDATE studio_ai_prompt SET current_version_id=?, updated_by=? WHERE id=?", vid, CurrentUser.uidOrNull(), pid);
    }

    @Transactional
    public void activateVersion(long versionId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_ai_prompt_version WHERE id=?", versionId);
        if (rows.isEmpty()) throw new BizException(404, "提示词版本不存在");
        jdbc.update("UPDATE studio_ai_prompt SET current_version_id=? WHERE id=?", versionId, rows.get(0).get("prompt_id"));
    }
}
