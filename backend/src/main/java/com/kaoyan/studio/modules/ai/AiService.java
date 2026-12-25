package com.kaoyan.studio.modules.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.ai.entity.AiProvider;
import com.kaoyan.studio.modules.ai.mapper.AiProviderMapper;
import com.kaoyan.studio.modules.bank.entity.Question;
import com.kaoyan.studio.modules.bank.mapper.QuestionMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.Executor;

@Service
public class AiService {
    private final AiProviderMapper providerMapper;
    private final CryptoUtil crypto;
    private final AiEngine engine;
    private final PromptService promptService;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final Executor taskExecutor;
    private final QuestionMapper questionMapper;

    public AiService(AiProviderMapper providerMapper, CryptoUtil crypto, AiEngine engine,
                     PromptService promptService, JdbcTemplate jdbc, ObjectMapper objectMapper,
                     @Autowired(required = false) Executor taskExecutor, QuestionMapper questionMapper,
                     AiServiceProviderHolder holder) {
        this.providerMapper = providerMapper;
        this.crypto = crypto;
        this.engine = engine;
        this.promptService = promptService;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.taskExecutor = taskExecutor != null ? taskExecutor : Runnable::run;
        this.questionMapper = questionMapper;
        holder.setAiService(this);
    }

    // ---------------- 提供商 CRUD / 切换 ----------------

    public List<AiProvider> listProviders() {
        List<AiProvider> list = providerMapper.selectList(new LambdaQueryWrapper<AiProvider>().orderByAsc(AiProvider::getSortOrder, AiProvider::getId));
        for (AiProvider p : list) p.setApiKeyMasked(crypto.mask(crypto.decrypt(p.getApiKeyCipher())));
        return list;
    }

    @Transactional
    public AiProvider saveProvider(AiProvider body) {
        if (body.getName() == null || body.getName().isBlank()) throw new BizException("提供商名称不能为空（支持自定义改名）");
        if (body.getBaseUrl() == null || body.getBaseUrl().isBlank()) throw new BizException("Base URL 不能为空");
        if (body.getModel() == null || body.getModel().isBlank()) throw new BizException("模型名称 model 不能为空");
        if (body.getEnabled() == null) body.setEnabled(true);
        if (body.getSortOrder() == null) body.setSortOrder(100);
        if (body.getId() == null) {
            if (body.getApiKeyInput() == null || body.getApiKeyInput().isBlank()) throw new BizException("新增提供商必须填写 API Key");
            body.setApiKeyCipher(crypto.encrypt(body.getApiKeyInput().trim()));
            body.setUid(CurrentUser.uidOrNull());
            body.setIsActive(false);
            providerMapper.insert(body);
        } else {
            AiProvider old = providerMapper.selectById(body.getId());
            if (old == null) throw new BizException(404, "提供商不存在");
            body.setApiKeyCipher((body.getApiKeyInput() != null && !body.getApiKeyInput().isBlank())
                    ? crypto.encrypt(body.getApiKeyInput().trim()) : old.getApiKeyCipher());
            body.setIsActive(old.getIsActive());
            body.setUid(old.getUid());
            providerMapper.updateById(body);
        }
        body.setApiKeyInput(null);
        body.setApiKeyMasked(crypto.mask(crypto.decrypt(body.getApiKeyCipher())));
        return body;
    }

    @Transactional
    public void activateProvider(long id) {
        AiProvider p = providerMapper.selectById(id);
        if (p == null) throw new BizException(404, "提供商不存在");
        if (!Boolean.TRUE.equals(p.getEnabled())) {
            p.setEnabled(true);
        }
        jdbc.update("UPDATE studio_ai_provider SET is_active = 0");
        p.setIsActive(true);
        providerMapper.updateById(p);
    }

    @Transactional
    public void toggleProvider(long id, boolean enabled) {
        AiProvider p = providerMapper.selectById(id);
        if (p == null) throw new BizException(404, "提供商不存在");
        p.setEnabled(enabled);
        if (!enabled) p.setIsActive(false);
        providerMapper.updateById(p);
    }

    public void deleteProvider(long id) {
        // 支持单家删除与改名，不做只增不减限制
        providerMapper.deleteById(id);
    }

    public AiEngine.ProviderConfig activeProvider() {
        List<AiProvider> list = providerMapper.selectList(new LambdaQueryWrapper<AiProvider>()
                .eq(AiProvider::getEnabled, true).orderByDesc(AiProvider::getIsActive, AiProvider::getSortOrder).last("LIMIT 1"));
        if (list.isEmpty()) return null;
        AiProvider p = list.get(0);
        return new AiEngine.ProviderConfig(p.getId(), p.getName(), p.getBaseUrl(), crypto.decrypt(p.getApiKeyCipher()), p.getModel());
    }

    // ---------------- AI 解析多版本 ----------------

    public List<Map<String, Object>> versionsOf(long questionId) {
        return jdbc.queryForList("SELECT id, question_id AS questionId, version_code AS versionCode, label, model, is_active AS isActive, scope_json AS scopeJson, created_at AS createdAt FROM studio_ai_answer_version WHERE question_id=? ORDER BY id DESC", questionId);
    }

    public Map<String, Object> versionDetail(long versionId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_ai_answer_version WHERE id=?", versionId);
        if (rows.isEmpty()) throw new BizException(404, "版本不存在");
        Map<String, Object> m = new LinkedHashMap<>(rows.get(0));
        m.put("blocks", readList(String.valueOf(m.get("blocks_json"))));
        return m;
    }

    @Transactional
    public void activateVersion(long questionId, long versionId) {
        jdbc.update("UPDATE studio_ai_answer_version SET is_active=0 WHERE question_id=?", questionId);
        jdbc.update("UPDATE studio_ai_answer_version SET is_active=1 WHERE id=? AND question_id=?", versionId, questionId);
    }

    @Transactional
    public void saveVersion(long questionId, String label, List<Map<String, Object>> blocks, boolean makeActive) {
        if (blocks == null || blocks.isEmpty()) throw new BizException("AI 内容块不能为空");
        String code = "v" + System.currentTimeMillis();
        String modelName = activeProvider() != null ? activeProvider().model() : "manual";
        if (makeActive) jdbc.update("UPDATE studio_ai_answer_version SET is_active=0 WHERE question_id=?", questionId);
        jdbc.update("INSERT INTO studio_ai_answer_version(question_id, version_code, label, model, blocks_json, is_active, created_by, created_at) VALUES(?,?,?,?,?,?,?,NOW(3))",
                questionId, code, label != null ? label : code, modelName, writeJson(blocks), makeActive ? 1 : 0, CurrentUser.uidOrNull());
        Long vid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        if (!makeActive) {
            // 新版本默认直接激活（用户可回滚）
            activateVersion(questionId, vid);
        }
    }

    @Transactional
    public void applyVersionToQuestion(long questionId, long versionId) {
        Map<String, Object> ver = versionDetail(versionId);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> blocks = (List<Map<String, Object>>) ver.get("blocks");
        StringBuilder analysis = new StringBuilder();
        Map<String, Object> modules = new LinkedHashMap<>();
        for (Map<String, Object> b : blocks) {
            String type = String.valueOf(b.getOrDefault("type", "markdown"));
            String title = b.get("title") != null ? String.valueOf(b.get("title")) : "";
            String md = String.valueOf(b.getOrDefault("md", b.getOrDefault("content", "")));
            if ("image".equals(type) && b.get("url") != null) {
                String img = "![]( " + b.get("url") + " )".replace(" ", "");
                analysis.append("\n\n").append(img).append("\n\n");
                if (!title.isBlank()) modules.put("ai_" + title, img);
            } else {
                analysis.append("## ").append(title.isBlank() ? "讲解" : title).append("\n\n").append(md).append("\n\n");
                if (!title.isBlank()) modules.put("ai_" + title, md);
            }
        }
        jdbc.update("UPDATE studio_question SET analysis_md = ?, modules_json = ?, qrev = qrev + 1 WHERE id = ?",
                analysis.toString(), writeJson(modules), questionId);
    }

    // ---------------- 固定 DAG 分步生成任务（每步一次模型调用，可单步重试） ----------------

    public Map<String, Object> createTask(long questionId, List<String> moduleTitles) {
        Question q = questionMapper.selectById(questionId);
        if (q == null) throw new BizException(404, "题目不存在");
        List<String> steps = moduleTitles == null || moduleTitles.isEmpty()
                ? List.of("考点拆解", "解题思路", "逐步精讲", "易错警示", "举一反三") : moduleTitles;
        String code = "task-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String modelName = activeProvider() != null ? activeProvider().model() : "";
        jdbc.update("INSERT INTO studio_ai_task(task_code, question_id, kind, state, model, uid, total_steps, finished_steps, created_by, started_at) VALUES(?,?,?,?,?,?,?,0,?,NOW(3))",
                code, questionId, "CARD", "RUNNING", modelName, CurrentUser.uidOrNull(), steps.size(), CurrentUser.uidOrNull());
        Long tid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        int i = 0;
        for (String s : steps) {
            jdbc.update("INSERT INTO studio_ai_task_step(task_id, step_key, title, step_order, state) VALUES(?,?,?,?,?)",
                    tid, "step_" + (i++), s, i - 1, "PENDING");
        }
        runTaskAsync(tid);
        return taskDetail(tid);
    }

    public void runTaskAsync(long taskId) {
        taskExecutor.execute(() -> runPendingSteps(taskId, false));
    }

    public void retryStep(long taskId, String stepKey) {
        jdbc.update("UPDATE studio_ai_task_step SET state='PENDING' WHERE task_id=? AND step_key=?", taskId, stepKey);
        jdbc.update("UPDATE studio_ai_task SET state='RUNNING' WHERE id=?", taskId);
        runTaskAsync(taskId);
    }

    public void runPendingSteps(long taskId, boolean onlySpecified) {
        List<Map<String, Object>> taskRows = jdbc.queryForList("SELECT * FROM studio_ai_task WHERE id=?", taskId);
        if (taskRows.isEmpty()) return;
        Map<String, Object> task = taskRows.get(0);
        Long qid = task.get("question_id") == null ? null : ((Number) task.get("question_id")).longValue();
        String stem = qid != null ? String.valueOf(jdbc.queryForObject("SELECT stem_md FROM studio_question WHERE id=?", String.class, qid)) : "";
        String answer = qid != null ? String.valueOf(jdbc.queryForObject("SELECT COALESCE(answer_md,'') FROM studio_question WHERE id=?", String.class, qid)) : "";
        String baseSys = promptService.getActiveContent("module_gen");

        List<Map<String, Object>> steps = jdbc.queryForList("SELECT * FROM studio_ai_task_step WHERE task_id=? ORDER BY step_order", taskId);
        for (Map<String, Object> step : steps) {
            String state = String.valueOf(step.get("state"));
            if (!"PENDING".equals(state)) continue;
            long sid = ((Number) step.get("id")).longValue();
            jdbc.update("UPDATE studio_ai_task_step SET state='RUNNING', started_at=NOW(3) WHERE id=?", sid);
            String promptText = "题目题干：\n" + stem + "\n\n参考答案：\n" + answer + "\n\n请生成本题「" + step.get("title") + "」模块内容。";
            try {
                String out = engine.callText(baseSys, promptText, 16384);
                jdbc.update("UPDATE studio_ai_task_step SET state='SUCCESS', prompt_text=?, output_text=?, finished_at=NOW(3) WHERE id=?",
                        promptText, out, sid);
            } catch (Exception e) {
                jdbc.update("UPDATE studio_ai_task_step SET state='FAILED', prompt_text=?, output_text=? WHERE id=?",
                        promptText, "生成失败：" + e.getMessage(), sid);
                jdbc.update("UPDATE studio_ai_task SET state='FAILED', detail_json=? WHERE id=?",
                        writeJson(Map.of("error", String.valueOf(e.getMessage()), "failedStep", step.get("title"))), taskId);
                return;
            }
        }
        // 全部步骤成功 → 组装块序列生成新版本
        List<Map<String, Object>> done = jdbc.queryForList("SELECT title, output_text FROM studio_ai_task_step WHERE task_id=? AND state='SUCCESS' ORDER BY step_order", taskId);
        int total = steps.size();
        jdbc.update("UPDATE studio_ai_task SET finished_steps=?, state=? WHERE id=?",
                done.size(), done.size() >= total ? "SUCCESS" : "FAILED", taskId);
        if (qid != null && done.size() >= total) {
            List<Map<String, Object>> blocks = new ArrayList<>();
            for (Map<String, Object> d : done) {
                Map<String, Object> b = new LinkedHashMap<>();
                b.put("type", "markdown");
                b.put("title", d.get("title"));
                b.put("md", String.valueOf(d.get("output_text")));
                blocks.add(b);
            }
            saveVersion(qid, "AI 生成 " + LocalDateTime.now().toString().substring(0, 16), blocks, true);
        }
    }

    public List<Map<String, Object>> listTasks(int limit) {
        List<Map<String, Object>> list = jdbc.queryForList("SELECT * FROM studio_ai_task ORDER BY id DESC LIMIT " + Math.min(Math.max(limit, 1), 200));
        for (Map<String, Object> t : list) {
            t.put("steps", jdbc.queryForList("SELECT id, step_key, title, step_order, state, retry_count, output_text, prompt_text, finished_at FROM studio_ai_task_step WHERE task_id=? ORDER BY step_order", t.get("id")));
        }
        return list;
    }

    public Map<String, Object> taskDetail(long taskId) {
        List<Map<String, Object>> list = jdbc.queryForList("SELECT * FROM studio_ai_task WHERE id=?", taskId);
        if (list.isEmpty()) throw new BizException(404, "任务不存在");
        Map<String, Object> m = new LinkedHashMap<>(list.get(0));
        m.put("steps", jdbc.queryForList("SELECT id, step_key, title, step_order, state, retry_count, output_text, prompt_text, finished_at FROM studio_ai_task_step WHERE task_id=? ORDER BY step_order", taskId));
        return m;
    }

    // ---------------- 判卷 AI 支持 ----------------

    @SuppressWarnings("unchecked")
    public Map<String, Object> gradeSubjective(Question q, String userAnswer, boolean english) {
        String slot = english ? "grade_english" : "grade_subjective";
        String sys = promptService.getActiveContent(slot);
        String prompt = "题目满分：" + q.getMaxScore() + "\n题干：\n" + q.getStemMd() + "\n\n参考答案：\n" + q.getAnswerMd() + "\n\n原解析：\n" + q.getAnalysisMd() + "\n\n考生作答：\n" + userAnswer;
        String out = engine.callText(sys, prompt, 8192);
        try {
            int s = out.indexOf('{');
            int e = out.lastIndexOf('}');
            String json = (s >= 0 && e > s) ? out.substring(s, e + 1) : "{}";
            Map<String, Object> m = objectMapper.readValue(json, Map.class);
            double max = q.getMaxScore() == null ? 10 : q.getMaxScore().doubleValue();
            double score = m.get("score") instanceof Number n ? n.doubleValue() : 0;
            score = Math.max(0, Math.min(max, score));
            m.put("score", score);
            m.put("maxScore", max);
            m.put("isOk", score >= max - 0.0001);
            m.put("rawText", out);
            return m;
        } catch (Exception ex) {
            return Map.of("score", 0.0, "maxScore", q.getMaxScore().doubleValue(), "isOk", false, "comment", out);
        }
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> gradeDrillImages(Question q, List<String> images, String textAnswer) {
        String sys = promptService.getActiveContent("drill_vision");
        String prompt = "题目满分：" + q.getMaxScore() + "，题型：" + q.getQType() + "\n题干：\n" + q.getStemMd()
                + "\n\n参考答案：\n" + q.getAnswerMd() + "\n\n考生文本补充作答：\n" + (textAnswer == null ? "" : textAnswer);
        String out = engine.callVision(sys, prompt, images, 8192);
        try {
            int s = out.indexOf('{');
            int e = out.lastIndexOf('}');
            String json = (s >= 0 && e > s) ? out.substring(s, e + 1) : "{}";
            Map<String, Object> m = objectMapper.readValue(json, Map.class);
            String verdict = String.valueOf(m.getOrDefault("verdict", "WRONG")).toUpperCase();
            if (!verdict.equals("OK")) verdict = "WRONG";
            double max = q.getMaxScore() == null ? 10 : q.getMaxScore().doubleValue();
            double score = m.get("score") instanceof Number n ? n.doubleValue() : (verdict.equals("OK") ? max : 0);
            score = Math.max(0, Math.min(max, score));
            m.put("verdict", verdict);
            m.put("score", score);
            m.put("maxScore", max);
            return m;
        } catch (Exception ex) {
            return Map.of("verdict", "WRONG", "score", 0, "maxScore", q.getMaxScore().doubleValue(), "comment", out);
        }
    }

    public String writeJson(Object o) {
        try { return objectMapper.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }

    private List<Map<String, Object>> readList(String s) {
        try { return objectMapper.readValue(s, List.class); } catch (Exception e) { return List.of(); }
    }
}
