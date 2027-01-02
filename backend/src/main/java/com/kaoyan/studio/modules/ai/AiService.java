package com.kaoyan.studio.modules.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.ai.entity.AiProvider;
import com.kaoyan.studio.modules.ai.mapper.AiProviderMapper;
import com.kaoyan.studio.modules.audit.AuditService;
import com.kaoyan.studio.modules.bank.entity.Question;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.*;

@Service
public class AiService {
    private final AiProviderMapper providerMapper;
    private final CryptoUtil crypto;
    private final com.kaoyan.studio.modules.ai.v2.AiModelGateway gateway;
    private final AiServiceProviderHolder holder;
    private final PromptService promptService;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final AuditService auditService;
    private final KbContextService kbContextService;

    public AiService(AiProviderMapper providerMapper, CryptoUtil crypto,
                     com.kaoyan.studio.modules.ai.v2.AiModelGateway gateway,
                     PromptService promptService, JdbcTemplate jdbc, ObjectMapper objectMapper,
                     AuditService auditService, AiServiceProviderHolder holder, KbContextService kbContextService) {
        this.providerMapper = providerMapper;
        this.crypto = crypto;
        this.gateway = gateway;
        this.holder = holder;
        this.promptService = promptService;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.auditService = auditService;
        this.kbContextService = kbContextService;
        holder.setAiService(this);
    }

    /**
     * 判分前注入知识库上下文（同章节题目、相关笔记），让 AI 判分口径与用户自己的知识体系一致。
     * 任一环节失败都直接跳过，知识层不得成为判分可用性的瓶颈。
     */
    private String withKbForGrade(String systemPrompt, Object question) {
        try {
            String query = "";
            if (question instanceof com.kaoyan.studio.modules.bank.entity.Question q) {
                query = (q.getChapterName() == null ? "" : q.getChapterName()) + " "
                        + (q.getSubjectCode() == null ? "" : q.getSubjectCode()) + " "
                        + (q.getQid() == null ? "" : q.getQid());
            }
            if (query.isBlank()) return systemPrompt;
            KbContextService.Context ctx = kbContextService.build("GRADE", query, 700);
            if (ctx.empty()) return systemPrompt;
            return systemPrompt + "\n\n" + ctx.promptText()
                    + "\n\n【判卷硬约束】上述知识材料仅作背景补充与讲解参考；判分必须严格以本题官方参考答案、标准选项与评分规则为准，知识材料不得覆盖或改变官方答案与判分程序。";
        } catch (Exception e) {
            return systemPrompt;
        }
    }

    /** 按需查看本人已存密钥明文：严格校验本人归属（含管理员也不可查看他人），仅审计记录操作行为不记明文 */
    public String revealProviderKey(long id) {
        AiProvider p = providerMapper.selectById(id);
        checkProviderOwnership(p);
        String plain = crypto.decrypt(p.getApiKeyCipher());
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("name", p.getName());
        auditService.record("ai.key-reveal", "ai_provider", String.valueOf(id), detail);
        return plain;
    }

    // ---------------- 提供商 CRUD / 切换（模型配置由 AI 精讲、AI 聊天、判卷共用） ----------------

    private void checkProviderOwnership(AiProvider p) {
        if (p == null) throw new BizException(404, "模型提供商配置不存在");
        String uid = CurrentUser.uidOrNull();
        // 密钥全私有：不提供公共提供商，任何账号（含管理员）都只能操作本人名下的配置
        if (uid == null || p.getUid() == null || !p.getUid().equals(uid)) {
            throw new BizException(403, "只能操作你自己的 AI 模型配置（每个用户必须使用自己的密钥）");
        }
    }

    public List<AiProvider> listProviders() {
        String uid = CurrentUser.uid();
        LambdaQueryWrapper<AiProvider> qw = new LambdaQueryWrapper<AiProvider>()
                .eq(AiProvider::getUid, uid)
                .orderByAsc(AiProvider::getSortOrder, AiProvider::getId);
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
            body.setUid(CurrentUser.uid());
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
        String uid = CurrentUser.uid();
        AiProvider p = providerMapper.selectById(id);
        checkProviderOwnership(p);
        if (!Boolean.TRUE.equals(p.getEnabled())) {
            p.setEnabled(true);
        }
        jdbc.update("UPDATE studio_ai_provider SET is_active = 0 WHERE uid = ?", uid);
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

    @Transactional
    public void deleteProvider(long id) {
        AiProvider p = providerMapper.selectById(id);
        checkProviderOwnership(p);
        providerMapper.deleteById(id);
    }

    public Map<String, Object> testProvider(Map<String, Object> body) {
        long start = System.currentTimeMillis();
        Long pid = body.get("providerId") != null && !String.valueOf(body.get("providerId")).isBlank()
                ? Long.valueOf(String.valueOf(body.get("providerId"))) : null;
        AiProvider saved = pid != null ? providerMapper.selectById(pid) : null;
        if (pid != null) checkProviderOwnership(saved);
        String baseUrl = strOr(body.get("baseUrl"), saved != null ? saved.getBaseUrl() : null);
        String model = strOr(body.get("model"), saved != null ? saved.getModel() : null);
        String apiKey = strOr(body.get("apiKey"), body.get("apiKeyInput") != null ? String.valueOf(body.get("apiKeyInput")) : null);
        boolean usingSavedKey = apiKey == null || apiKey.isBlank();
        if (usingSavedKey && saved != null) apiKey = crypto.decrypt(saved.getApiKeyCipher());
        // 防已存密钥外泄：未显式填写新 Key 时，只允许请求该配置原保存的 Base URL，禁止改指向第三方地址
        if (usingSavedKey && saved != null && baseUrl != null
                && !baseUrl.trim().replaceAll("/+$", "").equalsIgnoreCase(saved.getBaseUrl().trim().replaceAll("/+$", ""))) {
            throw new BizException("为保护已存密钥安全，更换接口地址测试时请同时填写新的 API Key（未填新 Key 时只能测试原地址）");
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("model", model);
        res.put("baseUrl", baseUrl);
        if (pid != null) res.put("providerId", pid);
        try {
            if (baseUrl == null || baseUrl.isBlank() || model == null || model.isBlank() || apiKey == null || apiKey.isBlank()) {
                throw new BizException("测试参数不完整：需要 baseUrl、model 以及可用的 API Key");
            }
            AiEngine.ProviderConfig cfg = new AiEngine.ProviderConfig(pid, saved != null ? saved.getName() : "draft", baseUrl, apiKey.trim(), model.trim());
            PromptService.RenderedPrompt pingPrompt = promptService.render("provider_ping", Map.of());
            String reply = gateway.callText(com.kaoyan.studio.modules.ai.v2.AiModelGateway.legacyRequest(
                    CurrentUser.uidOrNull(), "PROVIDER_TEST", cfg, pingPrompt.system(), pingPrompt.user(), List.of()), 32, cfg).content();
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

    /** 非对话模型名称特征（向量嵌入/重排/绘图/视频/语音/3D/审核等），用于剔除不兼容 /chat/completions 的模型 */
    private static final java.util.regex.Pattern NON_CHAT_MODEL_RE = java.util.regex.Pattern.compile(
            "embedding|bge[-_/]|rerank|text-embedding|dall-e|flux[-_.]|stable-diffusion|sdxl|seedream|seedance|seed3d|hitem3d|hyper3d|tts[-_]|whisper|cosyvoice|sensevoice|paraformer|moderation|text-to-image|image-generation|video-generation",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    /** 拉取 OpenAI 兼容服务商可用于对话的模型列表（GET {baseUrl}/models），自动剔除向量/绘图/语音等非对话模型；返回 [{id, vision}] */
    public List<Map<String, Object>> listRemoteModels(Map<String, Object> body) {
        Long pid = body.get("providerId") != null && !String.valueOf(body.get("providerId")).isBlank()
                ? Long.valueOf(String.valueOf(body.get("providerId"))) : null;
        AiProvider saved = pid != null ? providerMapper.selectById(pid) : null;
        if (pid != null) checkProviderOwnership(saved);
        String baseUrl = strOr(body.get("baseUrl"), saved != null ? saved.getBaseUrl() : null);
        String apiKey = strOr(body.get("apiKey"), body.get("apiKeyInput") != null ? String.valueOf(body.get("apiKeyInput")) : null);
        boolean usingSavedKey = apiKey == null || apiKey.isBlank();
        if (usingSavedKey && saved != null) apiKey = crypto.decrypt(saved.getApiKeyCipher());
        if (usingSavedKey && saved != null && baseUrl != null
                && !baseUrl.trim().replaceAll("/+$", "").equalsIgnoreCase(saved.getBaseUrl().trim().replaceAll("/+$", ""))) {
            throw new BizException("为保护已存密钥安全，更换接口地址拉取模型时请同时填写新的 API Key（未填新 Key 时只能拉取原地址）");
        }
        if (baseUrl == null || baseUrl.isBlank()) throw new BizException("请先填写接口地址 Base URL");
        String base = baseUrl.trim().replaceAll("/+$", "");
        if (!base.startsWith("http://") && !base.startsWith("https://")) {
            throw new BizException("接口地址必须以 http:// 或 https:// 开头");
        }
        String url = base.endsWith("/models") ? base : base + "/models";
        java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder()
                .version(java.net.http.HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(12))
                .followRedirects(java.net.http.HttpClient.Redirect.NORMAL)
                .build();
        java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                .timeout(Duration.ofSeconds(18))
                .header("Authorization", "Bearer " + (apiKey == null ? "" : apiKey.trim()))
                .header("Accept", "application/json")
                .GET()
                .build();
        try {
            java.net.http.HttpResponse<String> resp = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofString(java.nio.charset.StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                String msg = extractApiErrorMessage(resp.body());
                throw new BizException("拉取模型列表失败（HTTP " + resp.statusCode() + "）" + (msg.isEmpty() ? "" : "：" + msg));
            }
            // id -> { vision: Boolean|null, publishedFirst: int }，LinkedHashMap 存候选，最后排序输出
            Map<String, Map<String, Object>> candidates = new TreeMap<>();
            com.fasterxml.jackson.databind.JsonNode root = objectMapper.readTree(resp.body());
            com.fasterxml.jackson.databind.JsonNode arr = root != null ? root.path("data") : null;
            if ((arr == null || !arr.isArray()) && root != null) arr = root.path("models");
            if (arr != null && arr.isArray()) {
                for (com.fasterxml.jackson.databind.JsonNode n : arr) {
                    String id = n.isTextual() ? n.asText() : n.path("id").asText(n.path("name").asText(""));
                    if (id == null || id.isBlank()) continue;
                    id = id.trim();
                    if (NON_CHAT_MODEL_RE.matcher(id).find()) continue;

                    if (!n.isTextual()) {
                        // 平台给出明确接口能力声明（如火山方舟 api_supported）：只支持 embeddings/images/contents 等而不支持 chat/completions 的剔除
                        com.fasterxml.jackson.databind.JsonNode apiSup = n.path("api_supported");
                        if (apiSup.isObject() && apiSup.size() > 0) {
                            boolean canChat = apiSup.path("chat/completions").asBoolean(false) || apiSup.path("messages").asBoolean(false);
                            if (!canChat) continue;
                        }
                        // 明确输出模态为纯 embedding/image/video/audio 且非 text 的兜底剔除
                        com.fasterxml.jackson.databind.JsonNode outMod = n.path("modalities").path("output_modalities");
                        if (outMod.isArray() && outMod.size() > 0) {
                            boolean hasTextOut = false;
                            for (com.fasterxml.jackson.databind.JsonNode om : outMod) if ("text".equalsIgnoreCase(om.asText())) hasTextOut = true;
                            if (!hasTextOut) continue;
                        }
                    }

                    Boolean vision = null;
                    com.fasterxml.jackson.databind.JsonNode inMod = n.isTextual() ? null : n.path("modalities").path("input_modalities");
                    if (inMod != null && inMod.isArray() && inMod.size() > 0) {
                        boolean hasImg = false;
                        for (com.fasterxml.jackson.databind.JsonNode im : inMod) if ("image".equalsIgnoreCase(im.asText())) hasImg = true;
                        vision = hasImg;
                    }
                    Map<String, Object> info = new HashMap<>();
                    info.put("id", id);
                    info.put("vision", vision);
                    info.put("published", "Retiring".equalsIgnoreCase(n.path("status").asText("")) ? 1 : 0);
                    candidates.putIfAbsent(id, info);
                }
            }
            List<Map<String, Object>> out = new ArrayList<>(candidates.values());
            out.sort((a, b) -> {
                int pa = (int) a.get("published"), pb = (int) b.get("published");
                if (pa != pb) return Integer.compare(pa, pb);
                return String.valueOf(a.get("id")).compareTo(String.valueOf(b.get("id")));
            });
            for (Map<String, Object> m : out) m.remove("published");
            if (out.isEmpty()) throw new BizException("未筛选到可用于对话的模型（已剔除向量/绘图/语音等非对话模型）；若你使用的是接入点，请直接在模型框输入 ep- 接入点 ID");
            return out;
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            String m = String.valueOf(e.getMessage());
            if (m.length() > 160) m = m.substring(0, 160);
            throw new BizException("无法连接该接口地址（" + m + "），请检查 Base URL 或网络，也可直接手动输入模型名");
        }
    }

    private String extractApiErrorMessage(String body) {
        if (body == null || body.isBlank()) return "";
        try {
            com.fasterxml.jackson.databind.JsonNode n = objectMapper.readTree(body);
            String m = n.path("error").path("message").asText("");
            if (m.isBlank()) m = n.path("message").asText("");
            if (m.isBlank() && n.has("error") && n.get("error").isTextual()) m = n.get("error").asText("");
            if (!m.isBlank()) return m.length() > 200 ? m.substring(0, 200) : m;
        } catch (Exception ignored) {}
        String s = body.replaceAll("\\s+", " ").trim();
        return s.length() > 160 ? s.substring(0, 160) : s;
    }

    /** 当前登录人本人激活且启用的模型配置；未配置时返回 null（绝不回退到公共或他人密钥） */
    public AiEngine.ProviderConfig activeProvider() {
        return activeProviderForUid(CurrentUser.uidOrNull());
    }

    /** 指定用户本人激活且启用的模型配置（供异步任务显式携带用户归属调用） */
    public AiEngine.ProviderConfig activeProviderForUid(String uid) {
        if (uid == null || uid.isBlank()) return null;
        LambdaQueryWrapper<AiProvider> pq = new LambdaQueryWrapper<AiProvider>()
                .eq(AiProvider::getUid, uid)
                .eq(AiProvider::getEnabled, true)
                .eq(AiProvider::getIsActive, true)
                .orderByAsc(AiProvider::getSortOrder)
                .orderByAsc(AiProvider::getId)
                .last("LIMIT 1");
        List<AiProvider> list = providerMapper.selectList(pq);
        if (list.isEmpty()) return null;
        AiProvider p = list.get(0);
        return new AiEngine.ProviderConfig(p.getId(), p.getName(), p.getBaseUrl(), crypto.decrypt(p.getApiKeyCipher()), p.getModel());
    }

    /**
     * 指定用户名下按提供商名称取启用的模型配置（模型灰度版本用：仍只使用该用户自己的私有密钥，
     * 找不到或未配置密钥返回 null，由调用方回落默认模型）。
     */
    public AiEngine.ProviderConfig providerForUidByName(String uid, String providerName) {
        if (uid == null || uid.isBlank() || providerName == null || providerName.isBlank()) return null;
        LambdaQueryWrapper<AiProvider> pq = new LambdaQueryWrapper<AiProvider>()
                .eq(AiProvider::getUid, uid)
                .eq(AiProvider::getEnabled, true)
                .eq(AiProvider::getName, providerName.trim())
                .orderByDesc(AiProvider::getIsActive)
                .orderByAsc(AiProvider::getSortOrder)
                .orderByAsc(AiProvider::getId)
                .last("LIMIT 1");
        List<AiProvider> list = providerMapper.selectList(pq);
        if (list.isEmpty()) return null;
        AiProvider p = list.get(0);
        String key = crypto.decrypt(p.getApiKeyCipher());
        if (key == null || key.isBlank()) return null;
        return new AiEngine.ProviderConfig(p.getId(), p.getName(), p.getBaseUrl(), key, p.getModel());
    }

    // ---------------- 判卷 AI 支持（主观题 AI 判分与复现看图判题） ----------------

    public Map<String, Object> gradeSubjective(Question q, String userAnswer, boolean english) {
        return gradeSubjective(q, userAnswer, english, List.of());
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> gradeSubjective(Question q, String userAnswer, boolean english, List<String> images) {
        double max = q.getMaxScore() == null ? 10 : q.getMaxScore().doubleValue();
        String answerText = userAnswer == null ? "" : userAnswer.trim();
        boolean hasImg = images != null && !images.isEmpty();
        // 空作答复核：既无文字又无图片时绝不交模型（否则模型会凭想象给分），直接判 0 并让调用方按错题入池。
        if (answerText.isEmpty() && !hasImg) {
            Map<String, Object> zero = new LinkedHashMap<>();
            zero.put("score", 0.0);
            zero.put("maxScore", max);
            zero.put("isOk", false);
            zero.put("noAnswer", true);
            zero.put("scoreSource", "no-answer");
            zero.put("points", List.of());
            zero.put("rightPoints", List.of());
            zero.put("lostPoints", List.of("本题未作答（无文字、无作答图片），按 0 分计"));
            zero.put("comment", "本题未作答：既没有输入文字，也没有上传作答图片，按 0 分计并自动进入错题库。");
            zero.put("solutionMd", q.getAnswerMd() == null ? "" : q.getAnswerMd());
            return zero;
        }
        String slot = english ? "grade_english" : "grade_subjective";
        String imageNote = hasImg
                ? "\n\n【图像作答】考生另上传了 " + images.size() + " 张作答图片。请逐张仔细识别图片中的文字、公式、推导步骤与作图，与文本作答合并为一份完整作答来判分；不得忽略图片中写出的得分点，若某张图片内容模糊无法辨认须在 comment 中明确说明。"
                : "";
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("maxScore", q.getMaxScore());
        vars.put("stem", q.getStemMd());
        vars.put("answer", q.getAnswerMd());
        vars.put("analysis", q.getAnalysisMd() == null ? "" : q.getAnalysisMd());
        vars.put("answerText", answerText.isEmpty() ? "（见考生上传的作答图片）" : userAnswer);
        vars.put("imageNote", imageNote);
        vars.put("subjectCode", q.getSubjectCode());
        PromptService.RenderedPrompt rp = promptService.render(slot, vars);
        String sys = withKbForGrade(rp.system(), q);
        boolean kbUsed = !sys.equals(rp.system());
        String prompt = rp.user();
        AiEngine.RichCallOptions opts = new AiEngine.RichCallOptions(8192, "medium", null, 180, GRADING_TEMPERATURE, 0);
        com.kaoyan.studio.modules.ai.v2.AiModelGateway.ModelCallResult rr;
        String out;
        try {
            AiEngine.ProviderConfig gradeCfg = holder.activeProvider();
            rr = gateway.callGrading(com.kaoyan.studio.modules.ai.v2.AiModelGateway.legacyRequest(
                    CurrentUser.uidOrNull(), "GRADE", gradeCfg, sys, prompt, hasImg ? images : List.of(), true),
                    opts, gradeCfg);
            out = requireGradingContent(rr, "AI 判卷");
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            throw new BizException("AI 判卷调用失败（本题未记分）：" + briefError(e));
        }
        Map<String, Object> m = parseGradeJson(out);
        double score = Math.max(0, Math.min(max, parseRequiredScore(m.get("score"))));
        // 评分点逐条自洽：points 全部合法时作为分数的第二重约束，与模型总分矛盾超过 0.5 分以逐点合计为准（防止总分与评分点互相打架）
        List<Map<String, Object>> points = normalizeScorePoints(m.get("points"));
        if (!points.isEmpty()) {
            double sum = 0;
            for (Map<String, Object> p : points) sum += ((Number) p.get("score")).doubleValue();
            sum = Math.round(sum * 10.0) / 10.0;
            if (sum >= 0 && sum <= max && Math.abs(sum - score) > 0.51) {
                score = sum;
                m.put("scoreSource", "points");
            } else {
                m.put("scoreSource", "model");
            }
            m.put("points", points);
            m.put("pointsTotal", sum);
        } else {
            m.remove("points");
            m.put("scoreSource", "model");
        }
        m.put("score", score);
        m.put("maxScore", max);
        m.put("isOk", score >= max - 0.0001);
        m.put("model", rr.model());
        m.put("temperature", GRADING_TEMPERATURE);
        m.put("promptSlot", slot);
        m.put("promptVersionId", rp.versionId());
        m.put("promptVersionNo", rp.versionNo());
        m.put("knowledgeUsed", kbUsed);
        m.put("rawText", out);
        return m;
    }

    /**
     * 判分统一温度：判分属于强确定性任务，采样温度必须为 0，避免同一份作答多次判分出不同分数。
     * 模型或厂商不支持 temperature 时由引擎自动剥离该参数重试，不影响判分可用性。
     */
    private static final double GRADING_TEMPERATURE = 0.0;

    private static Double gradingNum(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) {
            double d = n.doubleValue();
            return Double.isFinite(d) ? d : null;
        }
        String s = String.valueOf(v).trim();
        if (s.isEmpty() || "NaN".equalsIgnoreCase(s) || "Infinity".equalsIgnoreCase(s)) return null;
        try {
            double d = Double.parseDouble(s);
            return Double.isFinite(d) ? d : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 归一化模型返回的评分点：任一条缺少合法数字 score 即整体不作为计分依据（避免半截 points 把分数带偏）。 */
    private static List<Map<String, Object>> normalizeScorePoints(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> pm)) return List.of();
            Double sc = gradingNum(pm.get("score"));
            if (sc == null) return List.of();
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("point", pm.get("point") == null ? "" : String.valueOf(pm.get("point")));
            p.put("max", gradingNum(pm.get("max")));
            p.put("score", sc);
            p.put("hit", pm.get("hit"));
            p.put("reason", pm.get("reason") == null ? "" : String.valueOf(pm.get("reason")));
            out.add(p);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> gradeDrillImages(Question q, List<String> images, String textAnswer) {
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("maxScore", q.getMaxScore());
        vars.put("qType", q.getQType() == null ? "" : q.getQType());
        vars.put("stem", q.getStemMd());
        vars.put("answer", q.getAnswerMd());
        vars.put("answerText", textAnswer == null ? "" : textAnswer);
        vars.put("subjectCode", q.getSubjectCode());
        PromptService.RenderedPrompt rp = promptService.render("drill_vision", vars);
        double max = q.getMaxScore() == null ? 10 : q.getMaxScore().doubleValue();
        AiEngine.RichCallOptions opts = new AiEngine.RichCallOptions(4096, "low", null, 90, GRADING_TEMPERATURE, 0);
        String gradeSys = withKbForGrade(rp.system(), q);
        boolean kbUsed = !gradeSys.equals(rp.system());
        String out;
        com.kaoyan.studio.modules.ai.v2.AiModelGateway.ModelCallResult rr;
        try {
            AiEngine.ProviderConfig gradeCfg = holder.activeProvider();
            rr = gateway.callGrading(com.kaoyan.studio.modules.ai.v2.AiModelGateway.legacyRequest(
                    CurrentUser.uidOrNull(), "GRADE", gradeCfg, gradeSys, rp.user(), images, true),
                    opts, gradeCfg);
            out = requireGradingContent(rr, "AI 看图识别作答");
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            throw new BizException("AI 看图判题调用失败（本题未记分）：" + briefError(e));
        }
        Map<String, Object> m = parseGradeJson(out);
        double score = Math.max(0, Math.min(max, parseRequiredScore(m.get("score"))));
        String verdict;
        Object vRaw = m.get("verdict");
        if (vRaw != null && !String.valueOf(vRaw).isBlank()) {
            verdict = String.valueOf(vRaw).trim().toUpperCase(Locale.ROOT);
            if (!verdict.equals("OK") && !verdict.equals("WRONG")) {
                throw new BizException("AI 判题返回非法 verdict（本题未记分），请重试或手动核定");
            }
        } else {
            verdict = score >= max - 0.0001 ? "OK" : "WRONG";
        }
        boolean isChoiceQ = q.getQType() != null && q.getQType().toLowerCase(Locale.ROOT).contains("choice");
        String rawRec = m.get("recognizedAnswer") == null ? "" : String.valueOf(m.get("recognizedAnswer")).trim();
        String recognized = isChoiceQ ? rawRec.toUpperCase(Locale.ROOT) : rawRec;
        m.put("verdict", verdict);
        m.put("score", score);
        m.put("maxScore", max);
        m.put("recognizedAnswer", recognized);
        Object rawBlanks = m.get("blanks");
        if (rawBlanks instanceof List<?> list) {
            List<String> cleanBlanks = new ArrayList<>();
            for (Object o : list) cleanBlanks.add(o == null ? "" : String.valueOf(o).trim());
            m.put("blanks", cleanBlanks);
        } else {
            m.remove("blanks");
        }
        m.put("model", rr.model());
        m.put("temperature", GRADING_TEMPERATURE);
        m.put("promptSlot", "drill_vision");
        m.put("promptVersionId", rp.versionId());
        m.put("knowledgeUsed", kbUsed);
        m.put("rawText", out);
        return m;
    }

    private static String requireGradingContent(com.kaoyan.studio.modules.ai.v2.AiModelGateway.ModelCallResult rr, String label) {
        String content = rr != null ? rr.content() : null;
        if (content == null || content.isBlank()) {
            if (rr != null && "length".equals(rr.finishReason())) {
                throw new BizException(label + "思考超出 token 上限，未产出判分正文（本题未记分），请手动核定分数");
            }
            throw new BizException(label + "模型返回正文为空（本题未记分），请确认当前模型支持视觉/JSON 输出");
        }
        return content;
    }

    private Map<String, Object> parseGradeJson(String out) {
        String text = out == null ? "" : out.trim();
        int s = text.indexOf('{');
        int e = text.lastIndexOf('}');
        if (s < 0 || e <= s) {
            throw new BizException("AI 判卷结果未包含合法 JSON（本题未记分），请重试或手动核定分数");
        }
        try {
            return objectMapper.readValue(text.substring(s, e + 1),
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        } catch (Exception ex) {
            throw new BizException("AI 判卷返回的 JSON 解析失败（本题未记分），请重试或手动核定分数");
        }
    }

    /** 严格解析 score：接受数字或可解析数字字符串，拒绝缺失、布尔、非数字文本、NaN/Infinity。 */
    private double parseRequiredScore(Object raw) {
        double val;
        if (raw instanceof Number n) {
            val = n.doubleValue();
        } else if (raw instanceof String s && !s.isBlank()) {
            String t = s.trim();
            if (t.endsWith("分")) t = t.substring(0, t.length() - 1).trim();
            try {
                val = Double.parseDouble(t);
            } catch (NumberFormatException ex) {
                throw new BizException("AI 判卷分数 score 不是有效数字（本题未记分），请重试或手动核定");
            }
        } else {
            throw new BizException("AI 判卷结果缺少有效 score 数值（本题未记分），请重试或手动核定");
        }
        if (!Double.isFinite(val)) {
            throw new BizException("AI 判卷分数 score 非有限数值（本题未记分），请重试或手动核定");
        }
        return val;
    }

    private static String briefError(Exception e) {
        String m = e.getMessage();
        if (m == null || m.isBlank()) m = e.getClass().getSimpleName();
        m = m.replaceAll("\\s+", " ").trim();
        return m.length() > 120 ? m.substring(0, 120) : m;
    }
}
