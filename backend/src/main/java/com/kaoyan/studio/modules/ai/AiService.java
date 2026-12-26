package com.kaoyan.studio.modules.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.ai.entity.AiProvider;
import com.kaoyan.studio.modules.ai.mapper.AiProviderMapper;
import com.kaoyan.studio.modules.bank.entity.Question;
import com.kaoyan.studio.modules.bank.mapper.QuestionMapper;
import com.kaoyan.studio.modules.undo.UndoService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.security.core.context.SecurityContextHolder;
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
    private final UndoService undoService;

    public AiService(AiProviderMapper providerMapper, CryptoUtil crypto, AiEngine engine,
                     PromptService promptService, JdbcTemplate jdbc, ObjectMapper objectMapper,
                     @Autowired(required = false) Executor taskExecutor, QuestionMapper questionMapper,
                     AiServiceProviderHolder holder, UndoService undoService) {
        this.undoService = undoService;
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

    private void checkProviderOwnership(AiProvider p) {
        if (p == null) throw new BizException(404, "提供商不存在");
        if (p.getUid() != null && !p.getUid().equals(CurrentUser.uidOrNull()) && !hasAuthority("system:admin")) {
            throw new BizException(403, "无权修改或删除其他用户私有配置的提供商");
        }
    }

    private boolean hasAuthority(String code) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities().stream().anyMatch(a -> a.getAuthority().equals(code));
    }

    public List<AiProvider> listProviders() {
        String uid = CurrentUser.uidOrNull();
        LambdaQueryWrapper<AiProvider> qw = new LambdaQueryWrapper<AiProvider>().orderByAsc(AiProvider::getSortOrder, AiProvider::getId);
        if (uid != null) qw.and(w -> w.isNull(AiProvider::getUid).or().eq(AiProvider::getUid, uid));
        List<AiProvider> list = providerMapper.selectList(qw);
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
            checkProviderOwnership(old);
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
        checkProviderOwnership(p);
        if (!Boolean.TRUE.equals(p.getEnabled())) {
            p.setEnabled(true);
        }
        if (p.getUid() == null) jdbc.update("UPDATE studio_ai_provider SET is_active = 0 WHERE uid IS NULL");
        else jdbc.update("UPDATE studio_ai_provider SET is_active = 0 WHERE uid = ?", p.getUid());
        p.setIsActive(true);
        providerMapper.updateById(p);
    }

    @Transactional
    public void toggleProvider(long id, boolean enabled) {
        AiProvider p = providerMapper.selectById(id);
        checkProviderOwnership(p);
        p.setEnabled(enabled);
        if (!enabled) p.setIsActive(false);
        providerMapper.updateById(p);
    }

    public void deleteProvider(long id) {
        // 支持单家删除与改名，不做只增不减限制；私有提供商仅本人或管理员可删
        AiProvider p = providerMapper.selectById(id);
        if (p != null) checkProviderOwnership(p);
        providerMapper.deleteById(id);
    }

    public Map<String, Object> testProvider(Map<String, Object> body) {
        long start = System.currentTimeMillis();
        Long pid = body.get("providerId") != null && !String.valueOf(body.get("providerId")).isBlank()
                ? Long.valueOf(String.valueOf(body.get("providerId"))) : null;
        AiProvider saved = pid != null ? providerMapper.selectById(pid) : null;
        if (saved != null) checkProviderOwnership(saved);
        String baseUrl = strOr(body.get("baseUrl"), saved != null ? saved.getBaseUrl() : null);
        String model = strOr(body.get("model"), saved != null ? saved.getModel() : null);
        String apiKey = strOr(body.get("apiKey"), body.get("apiKeyInput") != null ? String.valueOf(body.get("apiKeyInput")) : null);
        if ((apiKey == null || apiKey.isBlank()) && saved != null) apiKey = crypto.decrypt(saved.getApiKeyCipher());
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("model", model);
        res.put("baseUrl", baseUrl);
        if (pid != null) res.put("providerId", pid);
        try {
            if (baseUrl == null || baseUrl.isBlank() || model == null || model.isBlank() || apiKey == null || apiKey.isBlank()) {
                throw new BizException("测试参数不完整：需要 baseUrl、model 以及可用的 API Key");
            }
            AiEngine.ProviderConfig cfg = new AiEngine.ProviderConfig(pid, saved != null ? saved.getName() : "draft", baseUrl, apiKey.trim(), model.trim());
            String reply = engine.callTextWithConfig(cfg, "你是模型接口连通性测试助手，仅回复“连接正常”。", "请只回复：连接正常", 32);
            res.put("ok", true);
            res.put("reply", reply != null ? reply.trim() : "");
        } catch (Exception e) {
            String msg = String.valueOf(e.getMessage());
            if (apiKey != null && !apiKey.isBlank()) msg = msg.replace(apiKey, "***");
            res.put("ok", false);
            res.put("error", msg);
        }
        res.put("latencyMs", System.currentTimeMillis() - start);
        return res;
    }

    private String strOr(Object v, String fallback) {
        if (v == null) return fallback;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? fallback : s;
    }

    public AiEngine.ProviderConfig activeProvider() {
        String uid = CurrentUser.uidOrNull();
        LambdaQueryWrapper<AiProvider> pq = new LambdaQueryWrapper<AiProvider>().eq(AiProvider::getEnabled, true);
        if (uid != null) pq.and(w -> w.isNull(AiProvider::getUid).or().eq(AiProvider::getUid, uid));
        else pq.isNull(AiProvider::getUid);
        List<AiProvider> list = providerMapper.selectList(pq.orderByDesc(AiProvider::getIsActive, AiProvider::getSortOrder).last("LIMIT 1"));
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
        applyVersionToQuestion(questionId, versionId, null, true, true);
    }

    /**
     * 版本回填（支持按模块勾选 indices）：非破坏合并到 modules_json，绝不修改题干 stem_md。
     */
    @Transactional
    public Map<String, Object> applyVersionToQuestion(long questionId, long versionId, List<Integer> indices, boolean syncAnalysis, boolean setActive) {
        Map<String, Object> ver = versionDetail(versionId);
        Object rowQid = ver.get("question_id");
        if (rowQid != null && Long.parseLong(String.valueOf(rowQid)) != questionId) {
            throw new BizException("版本不属于该题目");
        }
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> allBlocks = (List<Map<String, Object>>) ver.get("blocks");
        List<Map<String, Object>> selected = new ArrayList<>();
        if (indices == null) selected.addAll(allBlocks);
        else {
            for (Integer idx : indices) {
                if (idx != null && idx >= 0 && idx < allBlocks.size()) selected.add(allBlocks.get(idx));
            }
        }
        if (selected.isEmpty()) throw new BizException("请至少勾选一个要回填的模块");

        List<Map<String, Object>> qRows = jdbc.queryForList("SELECT analysis_md, modules_json FROM studio_question WHERE id=?", questionId);
        if (qRows.isEmpty()) throw new BizException(404, "题目不存在");
        String existingModulesRaw = qRows.get(0).get("modules_json") != null ? String.valueOf(qRows.get(0).get("modules_json")) : "";

        LinkedHashMap<String, Map<String, Object>> merged = new LinkedHashMap<>();
        Set<String> originalTitles = new HashSet<>();
        if (!existingModulesRaw.isBlank()) {
            try {
                JsonNode root = objectMapper.readTree(existingModulesRaw);
                if (root.isArray()) {
                    for (JsonNode m : root) {
                        String t2 = m.path("title").asText("").trim();
                        if (t2.isEmpty()) continue;
                        originalTitles.add(t2);
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("title", t2);
                        if (m.hasNonNull("html") && !m.path("html").asText().isEmpty()) item.put("html", m.path("html").asText());
                        String c = m.hasNonNull("content") ? m.path("content").asText() : m.path("md").asText("");
                        item.put("content", c);
                        merged.put(t2, item);
                    }
                } else if (root.isObject()) {
                    var it = root.fields();
                    while (it.hasNext()) {
                        var en = it.next();
                        String t2 = en.getKey().replaceFirst("^ai_", "");
                        originalTitles.add(t2);
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("title", t2);
                        item.put("content", en.getValue().asText(""));
                        merged.put(t2, item);
                    }
                }
            } catch (Exception ignored) {}
        }

        StringBuilder analysis = new StringBuilder();
        int applied = 0;
        for (Map<String, Object> b : selected) {
            String type = String.valueOf(b.getOrDefault("type", "markdown"));
            String title = b.get("title") != null ? String.valueOf(b.get("title")) : "解析";
            if (title.isBlank()) title = "解析";
            String md;
            if ("image".equals(type) && b.get("url") != null) md = "![](" + b.get("url") + ")";
            else md = String.valueOf(b.getOrDefault("content", b.getOrDefault("md", b.getOrDefault("html", ""))));
            if (md.equals("null") || md.isBlank()) continue;
            String key = originalTitles.contains(title) ? title + "·AI" : title;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("title", key);
            item.put("content", md);
            merged.put(key, item);
            analysis.append("## ").append(key).append("\n\n").append(md).append("\n\n");
            applied++;
        }
        List<Map<String, Object>> moduleList = new ArrayList<>(merged.values());
        boolean writeAnalysis = syncAnalysis || (qRows.get(0).get("analysis_md") == null || String.valueOf(qRows.get(0).get("analysis_md")).isBlank());
        String newAnalysis = writeAnalysis ? analysis.toString() : String.valueOf(qRows.get(0).get("analysis_md") == null ? "" : qRows.get(0).get("analysis_md"));
        jdbc.update("UPDATE studio_question SET analysis_md=?, modules_json=CAST(? AS JSON), qrev=qrev+1 WHERE id=?",
                newAnalysis, writeJson(moduleList), questionId);
        if (setActive) activateVersion(questionId, versionId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("appliedModules", applied);
        out.put("totalModulesAfter", moduleList.size());
        out.put("analysisUpdated", writeAnalysis);
        out.put("versionId", versionId);
        return out;
    }

    @Transactional
    public Map<String, Object> deleteVersion(long versionId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, question_id, label FROM studio_ai_answer_version WHERE id=?", versionId);
        if (rows.isEmpty()) throw new BizException(404, "版本不存在");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("versionId", versionId);
        return undoService.executeDirect("AI_VERSION_DELETE", payload);
    }

    // ---------------- 固定 DAG 分步生成任务（每步一次模型调用，可单步重试） ----------------

    public Map<String, Object> createTask(long questionId, List<String> moduleTitles) {
        if (!hasAuth("content:write") && !hasAuth("system:admin")) throw new BizException(403, "全局题卡解析生成任务仅内容管理员可发起");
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

    private final java.util.Set<Long> runningTasks = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private boolean hasAuth(String authority) {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities().stream().anyMatch(a -> authority.equals(a.getAuthority()));
    }

    private Map<String, Object> checkTaskAccess(long taskId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_ai_task WHERE id=?", taskId);
        if (rows.isEmpty()) throw new BizException(404, "任务不存在");
        Map<String, Object> t = rows.get(0);
        String uid = CurrentUser.uidOrNull();
        if (!hasAuth("system:admin") && (t.get("uid") == null || !String.valueOf(t.get("uid")).equals(uid))) {
            throw new BizException(403, "无权操作其他用户的 AI 任务");
        }
        return t;
    }

    public Map<String, Object> cancelTask(long taskId) {
        checkTaskAccess(taskId);
        jdbc.update("UPDATE studio_ai_task SET state='CANCELLED', finished_at=NOW(3) WHERE id=? AND state IN ('RUNNING','PENDING')", taskId);
        jdbc.update("UPDATE studio_ai_task_step SET state='CANCELLED' WHERE task_id=? AND state IN ('PENDING','RUNNING')", taskId);
        return taskDetail(taskId);
    }

    public void deleteTask(long taskId) {
        checkTaskAccess(taskId);
        jdbc.update("UPDATE studio_ai_task SET state='CANCELLED' WHERE id=? AND state IN ('RUNNING','PENDING')", taskId);
        jdbc.update("DELETE FROM studio_ai_task_step WHERE task_id=?", taskId);
        jdbc.update("DELETE FROM studio_ai_task WHERE id=?", taskId);
    }

    public void runTaskAsync(long taskId) {
        if (!runningTasks.add(taskId)) return;
        taskExecutor.execute(() -> {
            try { runPendingSteps(taskId, false); }
            finally { runningTasks.remove(taskId); }
        });
    }

    public void retryStep(long taskId, String stepKey) {
        if (!hasAuth("content:write") && !hasAuth("system:admin")) throw new BizException(403, "全局题卡解析步骤重试仅内容管理员可操作");
        checkTaskAccess(taskId);
        if (runningTasks.contains(taskId)) throw new BizException(409, "任务正在执行中，请等待完成或先取消任务");
        jdbc.update("UPDATE studio_ai_task_step SET state='PENDING' WHERE task_id=? AND step_key=?", taskId, stepKey);
        jdbc.update("UPDATE studio_ai_task SET state='RUNNING' WHERE id=?", taskId);
        runTaskAsync(taskId);
    }

    public void runPendingSteps(long taskId, boolean onlySpecified) {
        List<Map<String, Object>> taskRows = jdbc.queryForList("SELECT * FROM studio_ai_task WHERE id=?", taskId);
        if (taskRows.isEmpty()) return;
        Map<String, Object> task = taskRows.get(0);
        if ("CANCELLED".equals(String.valueOf(task.get("state")))) return;
        Long qid = task.get("question_id") == null ? null : ((Number) task.get("question_id")).longValue();
        String stem = qid != null ? String.valueOf(jdbc.queryForObject("SELECT stem_md FROM studio_question WHERE id=?", String.class, qid)) : "";
        String answer = qid != null ? String.valueOf(jdbc.queryForObject("SELECT COALESCE(answer_md,'') FROM studio_question WHERE id=?", String.class, qid)) : "";
        String baseSys = promptService.getActiveContent("module_gen");

        List<Map<String, Object>> steps = jdbc.queryForList("SELECT * FROM studio_ai_task_step WHERE task_id=? ORDER BY step_order", taskId);
        for (Map<String, Object> step : steps) {
            String state = String.valueOf(step.get("state"));
            if (!"PENDING".equals(state)) continue;
            String curState = String.valueOf(jdbc.queryForObject("SELECT state FROM studio_ai_task WHERE id=?", String.class, taskId));
            if (!"RUNNING".equals(curState)) return; // 已被取消则立即停止后续模型调用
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
                jdbc.update("UPDATE studio_ai_task SET state='FAILED', detail_json=? WHERE id=?", writeJson(Map.of("error", String.valueOf(e.getMessage()), "failedStep", step.get("title"))), taskId);
                return;
            }
        }
        String endState = String.valueOf(jdbc.queryForObject("SELECT state FROM studio_ai_task WHERE id=?", String.class, taskId));
        if (!"RUNNING".equals(endState)) return;
        // 全部步骤成功 → 组装块序列生成新版本
        List<Map<String, Object>> done = jdbc.queryForList("SELECT title, output_text FROM studio_ai_task_step WHERE task_id=? AND state='SUCCESS' ORDER BY step_order", taskId);
        int total = steps.size();
        jdbc.update("UPDATE studio_ai_task SET finished_steps=?, state=?, finished_at=NOW(3) WHERE id=?",
                done.size(), done.size() >= total ? "SUCCESS" : "FAILED", taskId);
        if (qid != null && done.size() >= total) {
            List<Map<String, Object>> blocks = new ArrayList<>();
            for (Map<String, Object> d : done) {
                Map<String, Object> b = new LinkedHashMap<>();
                b.put("type", "markdown");
                b.put("title", d.get("title"));
                b.put("content", String.valueOf(d.get("output_text")));
                blocks.add(b);
            }
            saveVersion(qid, "AI 生成 " + LocalDateTime.now().toString().substring(0, 16), blocks, true);
        }
    }

    public List<Map<String, Object>> listTasks(int limit) {
        String uid = CurrentUser.uidOrNull();
        List<Map<String, Object>> list = hasAuth("system:admin")
                ? jdbc.queryForList("SELECT * FROM studio_ai_task ORDER BY id DESC LIMIT " + Math.min(Math.max(limit, 1), 200))
                : jdbc.queryForList("SELECT * FROM studio_ai_task WHERE uid=? ORDER BY id DESC LIMIT " + Math.min(Math.max(limit, 1), 200), uid);
        for (Map<String, Object> t : list) {
            t.put("steps", jdbc.queryForList("SELECT id, step_key, title, step_order, state, retry_count, output_text, prompt_text, finished_at FROM studio_ai_task_step WHERE task_id=? ORDER BY step_order", t.get("id")));
        }
        return list;
    }

    public Map<String, Object> taskDetail(long taskId) {
        checkTaskAccess(taskId);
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
