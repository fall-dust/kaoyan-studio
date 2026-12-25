package com.kaoyan.studio.modules.ai;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.*;

@Service
class ChatService {
    private final JdbcTemplate jdbc;
    private final AiEngine engine;
    private final PromptService promptService;

    public ChatService(JdbcTemplate jdbc, AiEngine engine, PromptService promptService) {
        this.jdbc = jdbc;
        this.engine = engine;
        this.promptService = promptService;
    }

    public List<Map<String, Object>> sessions() {
        String uid = CurrentUser.uid();
        return jdbc.queryForList("SELECT id, title, context_view_key AS contextViewKey, updated_at AS updatedAt FROM studio_ai_chat_session WHERE uid=? ORDER BY updated_at DESC", uid);
    }

    public long createSession(String title, String contextViewKey) {
        jdbc.update("INSERT INTO studio_ai_chat_session(uid, title, context_view_key) VALUES(?,?,?)", CurrentUser.uid(), title == null ? "新会话" : title, contextViewKey);
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        return id == null ? 0 : id;
    }

    public void deleteSession(long id) {
        checkOwn(id);
        jdbc.update("DELETE FROM studio_ai_chat_message WHERE session_id=?", id);
        jdbc.update("DELETE FROM studio_ai_chat_session WHERE id=?", id);
    }

    public void renameSession(long id, String title) {
        checkOwn(id);
        jdbc.update("UPDATE studio_ai_chat_session SET title=? WHERE id=?", title, id);
    }

    public List<Map<String, Object>> messages(long sessionId) {
        checkOwn(sessionId);
        return jdbc.queryForList("SELECT id, role, content, created_at AS createdAt FROM studio_ai_chat_message WHERE session_id=? ORDER BY id", sessionId);
    }

    /** 用户消息先落库并立即返回，前端立即显示不等模型回复 */
    public Map<String, Object> postUserMessage(long sessionId, String content) {
        checkOwn(sessionId);
        if (content == null || content.isBlank()) throw new BizException("消息内容不能为空");
        jdbc.update("INSERT INTO studio_ai_chat_message(session_id, role, content) VALUES(?,?,?)", sessionId, "user", content);
        Long mid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        jdbc.update("UPDATE studio_ai_chat_session SET title = IF(title='新会话', LEFT(?, 24), title) WHERE id=?", content, sessionId);
        return Map.of("userMessageId", mid == null ? 0 : mid, "content", content);
    }

    public void streamReply(long sessionId, SseEmitter emitter) {
        StringBuilder full = new StringBuilder();
        try {
            List<Map<String, Object>> history = messages(sessionId);
            StringBuilder convo = new StringBuilder();
            int from = Math.max(0, history.size() - 12);
            for (int i = from; i < history.size(); i++) {
                Map<String, Object> m = history.get(i);
                convo.append("user".equals(m.get("role")) ? "用户：" : "助手：").append(m.get("content")).append("\n\n");
            }
            String system = buildSystemPrompt(sessionId) + "\n\n以下是最近的对话记录：\n" + convo + "\n请直接回复用户最新的一条消息（用 Markdown）。";
            String replyPrompt = promptService.getActiveContent("chat") + "\n\n" + system;

            // 同步顺序消费流式 token（已在独立虚拟线程执行），天然保证 delta -> 落库 -> done 严格有序
            engine.streamChat(replyPrompt, "请基于以上对话与系统上下文回答用户最新提问。", 8192, token -> {
                full.append(token);
                try {
                    emitter.send(SseEmitter.event().name("delta").data(Map.of("text", token), MediaType.APPLICATION_JSON));
                } catch (Exception sendErr) {
                    throw new RuntimeException(sendErr);
                }
            });
            jdbc.update("INSERT INTO studio_ai_chat_message(session_id, role, content) VALUES(?,?,?)", sessionId, "assistant", full.toString());
            try {
                emitter.send(SseEmitter.event().name("done").data(Map.of("content", full.toString())));
            } catch (Exception ignored) {}
            emitter.complete();
        } catch (Exception e) {
            try {
                emitter.send(SseEmitter.event().name("error").data(Map.of("message", String.valueOf(e.getMessage()))));
            } catch (Exception ignored) {}
            emitter.complete();
        }
    }

    private String buildSystemPrompt(long sessionId) {
        // 注入系统全部菜单与页面清单，确保 AI 工作台能准确读取系统页面与菜单
        List<Map<String, Object>> menus = jdbc.queryForList("SELECT title, view_key, node_type FROM studio_menu_node WHERE hidden = 0 ORDER BY subsystem_id, sort_order");
        StringBuilder menuSb = new StringBuilder("【当前系统页面与菜单清单（来自数据库实时读取，共 ").append(menus.size()).append(" 项）】\n");
        for (Map<String, Object> m : menus) {
            menuSb.append("- ").append(m.get("title")).append("（viewKey: ").append(m.get("view_key")).append("）\n");
        }
        List<Map<String, Object>> sessions = jdbc.queryForList("SELECT context_view_key FROM studio_ai_chat_session WHERE id=?", sessionId);
        return "你能读取并引用以下系统真实页面与菜单清单，用户问起系统有哪些页面或菜单位置时直接依据此清单回答，不要声称读不到。\n" + menuSb;
    }

    private void checkOwn(long id) {
        Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM studio_ai_chat_session WHERE id=? AND uid=?", Integer.class, id, CurrentUser.uid());
        if (c == null || c == 0) throw new BizException(404, "会话不存在或不属于当前用户");
    }
}

@RestController
@RequestMapping("/api/ai/chat")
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
    public ApiResult<Void> rename(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        service.renameSession(id, String.valueOf(body.get("title")));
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

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestParam Long sessionId) {
        SseEmitter emitter = new SseEmitter(600_000L);
        org.springframework.security.core.context.SecurityContext securityContext = org.springframework.security.core.context.SecurityContextHolder.getContext();
        Thread.startVirtualThread(() -> {
            org.springframework.security.core.context.SecurityContextHolder.setContext(securityContext);
            try {
                service.streamReply(sessionId, emitter);
            } finally {
                org.springframework.security.core.context.SecurityContextHolder.clearContext();
            }
        });
        return emitter;
    }
}
