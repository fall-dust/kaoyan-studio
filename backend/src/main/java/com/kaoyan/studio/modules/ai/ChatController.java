package com.kaoyan.studio.modules.ai;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.common.NodeIdentity;
import com.kaoyan.studio.modules.paper.ViewService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
class ChatService {
    private final JdbcTemplate jdbc;
    private final com.kaoyan.studio.modules.ai.v2.AiModelGateway gateway;
    private final AiService aiService;
    private final PromptService promptService;
    private final ViewService viewService;
    private final com.kaoyan.studio.modules.subsystem.SubsystemService subsystemService;
    private final KbContextService kbContextService;
    private final MemoryService memoryService;
    private final com.kaoyan.studio.modules.ai.capability.CapabilityToolBridge capabilityToolBridge;
    private final com.kaoyan.studio.modules.ai.capability.CapabilityExecutor capabilityExecutor;
    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper = new com.fasterxml.jackson.databind.ObjectMapper();
    private final Map<Long, AtomicBoolean> cancelFlags = new ConcurrentHashMap<>();
    /** 本 JVM 当前持有流对应的 DB 租约令牌；释放/心跳只认令牌，旧流绝不误伤新流租约 */
    private final Map<Long, String> localStreamTokens = new ConcurrentHashMap<>();
    @Value("${kaoyan.node.id:}")
    private String configuredNodeId;
    @Value("${kaoyan.ai.chat.stream-lease-seconds:15}")
    private int streamLeaseSeconds = 15;
    @Value("${kaoyan.ai.chat.stream-poll-ms:300}")
    private long streamPollMs = 300L;

    /** 数据库级流租约 CAS：跨实例同一 sessionId 同一时刻只有一个持有者。 */
    public boolean tryAcquireStream(long sessionId) {
        checkOwn(sessionId);
        String token = NodeIdentity.newOwnerToken(NodeIdentity.resolve(configuredNodeId));
        int updated = jdbc.update("UPDATE studio_ai_chat_session SET stream_owner=?, "
                        + "stream_lease_until=DATE_ADD(NOW(3), INTERVAL ? SECOND), stream_heartbeat_at=NOW(3), stream_cancel_requested=0 "
                        + "WHERE id=? AND (stream_lease_until IS NULL OR stream_lease_until < NOW(3))",
                token, Math.max(5, streamLeaseSeconds), sessionId);
        if (updated != 1) return false;
        localStreamTokens.put(sessionId, token);
        cancelFlags.remove(sessionId);
        return true;
    }

    public void releaseStream(long sessionId) {
        String token = localStreamTokens.remove(sessionId);
        if (token == null) return;
        try {
            jdbc.update("UPDATE studio_ai_chat_session SET stream_owner=NULL, stream_lease_until=NULL WHERE id=? AND stream_owner=?",
                    sessionId, token);
        } catch (Exception ignored) { }
    }

    public ChatService(JdbcTemplate jdbc, com.kaoyan.studio.modules.ai.v2.AiModelGateway gateway, AiService aiService, PromptService promptService, ViewService viewService,
                       com.kaoyan.studio.modules.subsystem.SubsystemService subsystemService,
                       KbContextService kbContextService, MemoryService memoryService,
                       com.kaoyan.studio.modules.ai.capability.CapabilityToolBridge capabilityToolBridge,
                       com.kaoyan.studio.modules.ai.capability.CapabilityExecutor capabilityExecutor) {
        this.jdbc = jdbc;
        this.gateway = gateway;
        this.aiService = aiService;
        this.promptService = promptService;
        this.viewService = viewService;
        this.subsystemService = subsystemService;
        this.kbContextService = kbContextService;
        this.memoryService = memoryService;
        this.capabilityToolBridge = capabilityToolBridge;
        this.capabilityExecutor = capabilityExecutor;
    }

    public List<Map<String, Object>> sessions() {
        String uid = CurrentUser.uid();
        // 只返回有真实消息的会话（与豆包一致：未发消息的空会话不占历史列表）
        return jdbc.queryForList("SELECT s.id, s.title, s.context_view_key AS contextViewKey, s.updated_at AS updatedAt FROM studio_ai_chat_session s WHERE s.uid=? AND EXISTS (SELECT 1 FROM studio_ai_chat_message m WHERE m.session_id=s.id) ORDER BY s.updated_at DESC, s.id DESC", uid);
    }

    public long createSession(String title, String contextViewKey) {
        String uid = CurrentUser.uid();
        // 服务端幂等兜底：当前用户已有 0 消息空会话时直接复用，避免旧缓存页面或脚本连点产生多条空壳
        Long reusableId = jdbc.query("SELECT s.id FROM studio_ai_chat_session s WHERE s.uid=? AND NOT EXISTS (SELECT 1 FROM studio_ai_chat_message m WHERE m.session_id=s.id) ORDER BY s.id DESC LIMIT 1",
                rs -> rs.next() ? rs.getLong(1) : null, uid);
        if (reusableId != null) {
            if (title != null && !title.isBlank()) jdbc.update("UPDATE studio_ai_chat_session SET title=? WHERE id=?", title, reusableId);
            if (contextViewKey != null) jdbc.update("UPDATE studio_ai_chat_session SET context_view_key=? WHERE id=?", contextViewKey, reusableId);
            return reusableId;
        }
        jdbc.update("INSERT INTO studio_ai_chat_session(uid, title, context_view_key) VALUES(?,?,?)", uid, title == null || title.isBlank() ? "新会话" : title, contextViewKey);
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        return id == null ? 0 : id;
    }

    public void deleteSession(long id) {
        checkOwn(id);
        stopReplyInternal(id);
        jdbc.update("DELETE FROM studio_ai_chat_message WHERE session_id=?", id);
        jdbc.update("DELETE FROM studio_ai_chat_session WHERE id=?", id);
    }

    public void updateSession(long id, String title, String contextViewKey, boolean updateContext) {
        checkOwn(id);
        if (title != null) jdbc.update("UPDATE studio_ai_chat_session SET title=? WHERE id=?", title, id);
        if (updateContext) jdbc.update("UPDATE studio_ai_chat_session SET context_view_key=? WHERE id=?", contextViewKey, id);
    }

    public List<Map<String, Object>> messages(long sessionId) {
        checkOwn(sessionId);
        return jdbc.queryForList("SELECT id, role, content, meta_json AS meta, created_at AS createdAt FROM studio_ai_chat_message WHERE session_id=? ORDER BY id", sessionId);
    }

    public Map<String, Object> postUserMessage(long sessionId, String content) {
        checkOwn(sessionId);
        if (content == null || content.isBlank()) throw new BizException("消息内容不能为空");
        jdbc.update("INSERT INTO studio_ai_chat_message(session_id, role, content) VALUES(?,?,?)", sessionId, "user", content);
        Long mid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        jdbc.update("UPDATE studio_ai_chat_session SET title = IF(title='新会话', LEFT(?, 24), title), updated_at=NOW(3) WHERE id=?", content, sessionId);
        return Map.of("userMessageId", mid == null ? 0 : mid, "content", content);
    }

    public void stopReply(long sessionId) {
        checkOwn(sessionId);
        stopReplyInternal(sessionId);
    }

    public void stopReplyInternal(long sessionId) {
        AtomicBoolean flag = cancelFlags.get(sessionId);
        if (flag != null) flag.set(true);
        // 写库使停止请求即使落在其他实例也能被当前流持有者在节流轮询中读到；不依赖请求线程上下文
        try {
            jdbc.update("UPDATE studio_ai_chat_session SET stream_cancel_requested=1 WHERE id=?", sessionId);
        } catch (Exception ignored) { }
    }

    /**
     * 流租约状态检查（同时按需续租）：0=正常，1=用户主动停止（保留部分回复），2=租约丢失/过期/会话已删（不落库）。
     */
    int checkStreamState(long sessionId, String token) {
        if (token == null) return 0;
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT stream_owner, "
                        + "CASE WHEN stream_cancel_requested=1 THEN 1 ELSE 0 END AS cxl, "
                        + "CASE WHEN stream_lease_until IS NULL OR stream_lease_until < NOW(3) THEN 1 ELSE 0 END AS expired "
                        + "FROM studio_ai_chat_session WHERE id=?", sessionId);
        if (rows.isEmpty()) return 2;
        Map<String, Object> r = rows.get(0);
        Object owner = r.get("stream_owner");
        if (owner == null || !token.equals(String.valueOf(owner))) return 2;
        if (num(r.get("expired")) == 1) return 2;
        if (num(r.get("cxl")) == 1) return 1;
        return 0;
    }

    private boolean heartbeatStream(long sessionId, String token) {
        return jdbc.update("UPDATE studio_ai_chat_session SET stream_heartbeat_at=NOW(3), "
                        + "stream_lease_until=DATE_ADD(NOW(3), INTERVAL ? SECOND) WHERE id=? AND stream_owner=?",
                Math.max(5, streamLeaseSeconds), sessionId, token) == 1;
    }

    private static int num(Object o) {
        if (o instanceof Boolean b) return b ? 1 : 0;
        if (o instanceof Number n) return n.intValue();
        return Integer.parseInt(String.valueOf(o));
    }

    public void assertOwn(long sessionId) {
        checkOwn(sessionId);
    }

    public void streamReply(long sessionId, SseEmitter emitter) {
        streamReply(sessionId, emitter, true);
    }

    public void streamReply(long sessionId, SseEmitter emitter, boolean useKnowledge) {
        StringBuilder full = new StringBuilder();
        String ownerToken = localStreamTokens.get(sessionId);
        AtomicBoolean flag = new AtomicBoolean(false);
        cancelFlags.put(sessionId, flag);
        AtomicBoolean leaseLost = new AtomicBoolean(false);
        long[] lastPollAt = {0L};
        long[] lastBeatAt = {System.currentTimeMillis()};
        long[] lastState = {0L};
        long pollIntervalMs = Math.max(50L, streamPollMs);
        long beatIntervalMs = Math.max(2000L, Math.max(5, streamLeaseSeconds) * 1000L / 3L);
        java.util.function.BooleanSupplier stopSignal = () -> {
            if (flag.get()) return true;
            if (ownerToken == null) return false;
            long now = System.currentTimeMillis();
            if (now - lastPollAt[0] >= pollIntervalMs) {
                lastPollAt[0] = now;
                int st = checkStreamState(sessionId, ownerToken);
                lastState[0] = st;
                if (st == 2) { leaseLost.set(true); flag.set(true); return true; }
                if (st == 1) { flag.set(true); return true; }
                if (now - lastBeatAt[0] >= beatIntervalMs) {
                    lastBeatAt[0] = now;
                    if (!heartbeatStream(sessionId, ownerToken)) {
                        leaseLost.set(true); flag.set(true); lastState[0] = 2L; return true;
                    }
                }
            }
            return lastState[0] != 0L;
        };
        boolean saved = false;
        List<Map<String, Object>> citations = new ArrayList<>();
        List<Map<String, Object>> outcomes = new ArrayList<>();
        try {
            List<Map<String, Object>> history = messages(sessionId);
            String lastUser = "";
            for (int i = history.size() - 1; i >= 0; i--) {
                if ("user".equals(history.get(i).get("role"))) {
                    lastUser = String.valueOf(history.get(i).get("content") == null ? "" : history.get(i).get("content"));
                    break;
                }
            }
            StringBuilder convo = new StringBuilder();
            int from = Math.max(0, history.size() - 12);
            for (int i = from; i < history.size(); i++) {
                Map<String, Object> m = history.get(i);
                convo.append("user".equals(m.get("role")) ? "用户：" : "助手：").append(m.get("content")).append("\n\n");
            }

            // 流式开始时即锁定当前登录人本人的私有激活配置（绝不回退公共或他人密钥）
            AiEngine.ProviderConfig cfg = aiService.activeProvider();

            // 1) 能力循环：仅在疑似「要操作」时触发，模型只输出 JSON 调用，由后端能力注册表鉴权后执行
            if (capabilityToolBridge.looksLikeAction(lastUser)) {
                try {
                    String decision = gateway.callText(com.kaoyan.studio.modules.ai.v2.AiModelGateway.legacyRequest(
                                    CurrentUser.uidOrNull(), "CHAT", cfg, capabilityToolBridge.decisionSystemPrompt(),
                                    lastUser, List.of()), 800, cfg).content();
                    for (var call : capabilityToolBridge.parse(decision)) {
                        if (flag.get()) break;
                        Map<String, Object> outcome = new LinkedHashMap<>(capabilityExecutor.execute(call.key(), call.args(), sessionId, false).toMap());
                        outcome.put("args", call.args());
                        outcome.put("why", call.why());
                        outcomes.add(outcome);
                    }
                    if (!outcomes.isEmpty()) {
                        try {
                            emitter.send(SseEmitter.event().name("actions")
                                    .data(Map.of("actions", outcomes), MediaType.APPLICATION_JSON));
                        } catch (Exception ignored) {}
                    }
                } catch (Exception ignored) {
                    // 能力循环失败不阻断回答：降级为普通对话
                }
            }

            // 2) 知识上下文 + 长期记忆（任一失败都跳过，知识层不得成为可用性瓶颈）
            // useKnowledge=false 时完全不检索、不注入引用，对应前端「知识库」开关关闭
            String kbPrompt = "";
            if (useKnowledge) {
                try {
                    KbContextService.Context ctx = kbContextService.build("CHAT", lastUser, 1600);
                    kbPrompt = ctx.promptText();
                    citations = ctx.citations();
                } catch (Exception ignored) {}
            }
            String memoryPrompt = "";
            try {
                memoryPrompt = memoryService.buildPromptBlock(6);
            } catch (Exception ignored) {}

            String system = buildSystemPrompt(sessionId) + "\n\n以下是最近的对话记录：\n" + convo + "\n请直接回复用户最新的一条消息（用 Markdown）。";
            PromptService.RenderedPrompt rp = promptService.render("chat", Map.of());
            StringBuilder sys = new StringBuilder(rp.system()).append("\n\n").append(system);
            if (!kbPrompt.isBlank()) sys.append("\n\n").append(kbPrompt);
            if (!memoryPrompt.isBlank()) sys.append("\n\n").append(memoryPrompt);
            if (!outcomes.isEmpty()) sys.append("\n\n").append(capabilityToolBridge.renderOutcomes(outcomes));
            // 仅当本轮走了能力循环或用户话术像操作时才注入能力清单，避免普通问答被能力说明污染
            if (!outcomes.isEmpty() || capabilityToolBridge.looksLikeAction(lastUser)) {
                String catalog = capabilityToolBridge.catalogPrompt();
                if (!catalog.isBlank()) sys.append("\n\n").append(catalog);
            }
            String replyPrompt = sys.toString();

            gateway.streamChat(com.kaoyan.studio.modules.ai.v2.AiModelGateway.legacyRequest(
                            CurrentUser.uidOrNull(), "CHAT", cfg, replyPrompt, rp.user(), List.of()),
                    8192, token -> {
                if (stopSignal.getAsBoolean()) throw new BizException("__CHAT_CANCELLED__");
                full.append(token);
                try {
                    emitter.send(SseEmitter.event().name("delta").data(Map.of("text", token), MediaType.APPLICATION_JSON));
                } catch (Exception sendErr) {
                    // 客户端断开连接：停止继续消耗模型流并保留已生成部分
                    flag.set(true);
                    throw new BizException("__CHAT_CANCELLED__");
                }
            }, stopSignal::getAsBoolean, cfg);

            if (ownerToken != null && checkStreamState(sessionId, ownerToken) == 2) leaseLost.set(true);
            if (!leaseLost.get()) {
                saveAssistantOnce(sessionId, full.toString(), metaJson(citations, outcomes));
            }
            saved = true;
            try {
                emitter.send(SseEmitter.event().name("done").data(donePayload(full.toString(), false, citations, outcomes)));
            } catch (Exception ignored) {}
            try { emitter.complete(); } catch (Exception ignored) {}
        } catch (Exception e) {
            if (ownerToken != null && !flag.get()) {
                int st = checkStreamState(sessionId, ownerToken);
                if (st == 2) leaseLost.set(true);
            }
            boolean stopped = flag.get() || (e.getMessage() != null && e.getMessage().contains("__CHAT_CANCELLED__"));
            if (leaseLost.get()) {
                // 租约被其他节点接管或会话已删除：不保存迟到片段、不干扰当前所有者，安静收尾
                try { emitter.complete(); } catch (Exception ignored) {}
            } else try {
                if (full.length() > 0) {
                    // 无论手动停止还是流中途异常，已生成部分都落库保留（修复原 catch 丢弃部分回复的问题）
                    saveAssistantOnce(sessionId, full.toString(), metaJson(citations, outcomes));
                    saved = true;
                    Map<String, Object> payload = donePayload(full.toString(), stopped, citations, outcomes);
                    payload.put("partial", !stopped);
                    emitter.send(SseEmitter.event().name("done").data(payload));
                } else if (stopped) {
                    emitter.send(SseEmitter.event().name("done").data(donePayload("", true, citations, outcomes)));
                } else {
                    emitter.send(SseEmitter.event().name("error").data(Map.of("message", String.valueOf(e.getMessage()))));
                }
            } catch (Exception ignored) {}
            try { emitter.complete(); } catch (Exception ignored) {}
        } finally {
            if (!saved && !leaseLost.get() && !full.isEmpty()) {
                try { saveAssistantOnce(sessionId, full.toString(), metaJson(citations, outcomes)); } catch (Exception ignored) {}
            }
            cancelFlags.remove(sessionId, flag);
            releaseStream(sessionId);
        }
    }

    private Map<String, Object> donePayload(String content, boolean stopped, List<Map<String, Object>> citations,
                                            List<Map<String, Object>> outcomes) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", content);
        payload.put("stopped", stopped);
        payload.put("citations", citations == null ? List.of() : citations);
        payload.put("actions", outcomes == null ? List.of() : outcomes);
        return payload;
    }

    private String metaJson(List<Map<String, Object>> citations, List<Map<String, Object>> outcomes) {
        try {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("citations", citations == null ? List.of() : citations);
            meta.put("actions", outcomes == null ? List.of() : outcomes);
            return objectMapper.writeValueAsString(meta);
        } catch (Exception e) {
            return null;
        }
    }

    private void saveAssistantOnce(long sessionId, String content) {
        saveAssistantOnce(sessionId, content, null);
    }

    private void saveAssistantOnce(long sessionId, String content, String metaJson) {
        jdbc.update("INSERT INTO studio_ai_chat_message(session_id, role, content, meta_json) VALUES(?,?,?,?)",
                sessionId, "assistant", content, metaJson);
        jdbc.update("UPDATE studio_ai_chat_session SET updated_at=NOW(3) WHERE id=?", sessionId);
    }

    private String buildSystemPrompt(long sessionId) {
        // 注入当前用户实际可见的菜单清单（公共骨架 + 本人个人菜单，不混入他人个人挂载或私有视图入口）
        List<com.kaoyan.studio.modules.subsystem.entity.MenuNode> menus = subsystemService.listCurrentUserVisibleMenus();
        Map<Long, String> subNames = new HashMap<>();
        for (var s : subsystemService.listVisible(CurrentUser.uidOrNull())) subNames.put(s.getId(), s.getName());
        StringBuilder menuSb = new StringBuilder("【当前系统页面与菜单清单（当前账号可见，实时读取，共 ").append(menus.size()).append(" 项）】\n");
        for (var m : menus) {
            menuSb.append("- ").append(m.getTitle())
                    .append("（所在空间: ").append(subNames.getOrDefault(m.getSubsystemId(), "空间#" + m.getSubsystemId()))
                    .append("，viewKey: ").append(m.getViewKey()).append("）\n");
        }
        StringBuilder sb = new StringBuilder("你能读取并引用以下系统真实页面与菜单清单，用户问起系统有哪些页面或菜单位置时直接依据此清单回答，不要声称读不到。\n");
        sb.append(menuSb);

        List<Map<String, Object>> ctxRows = jdbc.queryForList("SELECT context_view_key, title FROM studio_ai_chat_session WHERE id=?", sessionId);
        if (!ctxRows.isEmpty()) {
            String ctxKey = ctxRows.get(0).get("context_view_key") != null ? String.valueOf(ctxRows.get(0).get("context_view_key")).trim() : "";
            if (!ctxKey.isEmpty()) {
                sb.append("\n【当前绑定的页面/题目上下文（context_view_key=").append(ctxKey).append("）】\n");
                try {
                    if (ctxKey.startsWith("q:") || ctxKey.startsWith("question:")) {
                        long qid = Long.parseLong(ctxKey.substring(ctxKey.indexOf(':') + 1));
                        List<Map<String, Object>> qs = jdbc.queryForList("SELECT qid, q_type, max_score, stem_md, answer_md, analysis_md FROM studio_question WHERE id=?", qid);
                        if (!qs.isEmpty()) sb.append(formatQuestionBrief(qs.get(0), 2500)).append("\n");
                    } else {
                        String viewKey = ctxKey.startsWith("view:") ? ctxKey.substring(5) : ctxKey;
                        List<Map<String, Object>> views = jdbc.queryForList("SELECT id, name FROM studio_view_def WHERE view_key=? LIMIT 1", viewKey);
                        if (!views.isEmpty()) {
                            long vid = ((Number) views.get(0).get("id")).longValue();
                            sb.append("视图名称：").append(views.get(0).get("name")).append("（viewKey: ").append(viewKey).append("）\n");
                            List<Map<String, Object>> qlist = viewService.viewQuestions(vid);
                            sb.append("视图题目数量（前15题样本）：").append(qlist.size()).append("\n");
                            int n = 0;
                            for (Map<String, Object> qm : qlist) {
                                if (n++ >= 15) break;
                                Object idObj = qm.get("id");
                                if (idObj instanceof Number num) {
                                    List<Map<String, Object>> fullQ = jdbc.queryForList("SELECT qid, q_type, max_score, stem_md, answer_md, analysis_md FROM studio_question WHERE id=?", num.longValue());
                                    if (!fullQ.isEmpty()) sb.append("---\n").append(formatQuestionBrief(fullQ.get(0), 700)).append("\n");
                                }
                            }
                        } else {
                            sb.append("上下文键：").append(ctxKey).append("\n");
                        }
                    }
                } catch (Exception ex) {
                    sb.append("（上下文读取异常：").append(ex.getMessage()).append("）\n");
                }
            }
        }
        return sb.toString();
    }

    private String formatQuestionBrief(Map<String, Object> q, int limit) {
        String stem = String.valueOf(q.get("stem_md") == null ? "" : q.get("stem_md"));
        String ans = String.valueOf(q.get("answer_md") == null ? "" : q.get("answer_md"));
        String ana = String.valueOf(q.get("analysis_md") == null ? "" : q.get("analysis_md"));
        if (stem.length() > limit) stem = stem.substring(0, limit) + "…";
        if (ans.length() > limit / 2) ans = ans.substring(0, limit / 2) + "…";
        if (ana.length() > limit) ana = ana.substring(0, limit) + "…";
        return "题号 " + q.get("qid") + "（" + q.get("q_type") + "，满分 " + q.get("max_score") + "）\n题干：" + stem + "\n答案：" + ans + "\n解析：" + ana;
    }

    private void checkOwn(long id) {
        Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM studio_ai_chat_session WHERE id=? AND uid=?", Integer.class, id, CurrentUser.uid());
        if (c == null || c == 0) throw new BizException(404, "会话不存在或不属于当前用户");
    }
}

@RestController
@RequestMapping("/api/ai/chat")
@PreAuthorize("hasAuthority('ai:use')")
class ChatController {
    private final ChatService service;

    public ChatController(ChatService service) {
        this.service = service;
    }

    @GetMapping("/sessions")
    public ApiResult<List<Map<String, Object>>> sessions() { return ApiResult.ok(service.sessions()); }

    @PostMapping("/sessions")
    public ApiResult<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        long id = service.createSession((String) body.get("title"), (String) body.get("contextViewKey"));
        return ApiResult.ok(Map.of("id", id));
    }

    @PutMapping("/sessions/{id}")
    public ApiResult<Void> update(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        service.updateSession(id, (String) body.get("title"), (String) body.get("contextViewKey"), body.containsKey("contextViewKey"));
        return ApiResult.ok();
    }

    @DeleteMapping("/sessions/{id}")
    public ApiResult<Void> delete(@PathVariable Long id) {
        service.deleteSession(id);
        return ApiResult.ok();
    }

    @GetMapping("/sessions/{id}/messages")
    public ApiResult<List<Map<String, Object>>> messages(@PathVariable Long id) {
        return ApiResult.ok(service.messages(id));
    }

    @PostMapping("/sessions/{id}/messages")
    public ApiResult<Map<String, Object>> send(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        return ApiResult.ok(service.postUserMessage(id, String.valueOf(body.get("content"))));
    }

    @PostMapping("/sessions/{id}/stop")
    public ApiResult<Map<String, Object>> stop(@PathVariable Long id) {
        service.stopReply(id);
        return ApiResult.ok(Map.of("stopped", true));
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestParam Long sessionId,
                             @RequestParam(defaultValue = "true") boolean useKnowledge) {
        // 幂等保护：同一会话同一时刻只允许一条生成流，重复刷新/并发打开直接 409 拒绝，不重复生成与落库
        if (!service.tryAcquireStream(sessionId)) {
            throw new BizException(409, "该会话正在生成回复，请勿重复建立流式连接；如需重试请先停止生成或等待当前回复完成");
        }
        SseEmitter emitter = new SseEmitter(600_000L);
        org.springframework.security.core.context.SecurityContext securityContext = org.springframework.security.core.context.SecurityContextHolder.getContext();
        emitter.onCompletion(() -> service.stopReplyInternal(sessionId));
        emitter.onTimeout(() -> service.stopReplyInternal(sessionId));
        Thread.startVirtualThread(() -> {
            org.springframework.security.core.context.SecurityContextHolder.setContext(securityContext);
            try {
                service.streamReply(sessionId, emitter, useKnowledge);
            } finally {
                service.releaseStream(sessionId);
                org.springframework.security.core.context.SecurityContextHolder.clearContext();
            }
        });
        return emitter;
    }
}
