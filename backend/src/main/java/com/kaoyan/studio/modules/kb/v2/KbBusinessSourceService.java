package com.kaoyan.studio.modules.kb.v2;

import com.kaoyan.studio.modules.kb.KbSourceExtractor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import com.kaoyan.studio.security.StudioPrincipal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 业务来源进 outbox（方案 9.1 / 9.4 第 1 条）：题目 / 笔记 / 学习画像 与索引事件在同一 MySQL 事务提交。
 *
 * <p>做法：在业务写入的请求线程里（此时 CurrentUser 可用，可见性口径与 V1 完全一致——
 * {@link KbSourceExtractor} 复用 OwnershipGuard）把该来源渲染成一份 Markdown，
 * 写入该用户对应的「自动索引文档」（source_type=BUSINESS）的 content_md/content_hash，
 * 并发出一条 UPSERT outbox 事件（buildKey 含 embeddingModel）。随后由 {@link KbIndexWorker}
 * 走与普通文档完全相同的版本化构建 / 向量化 / 原子激活流程；激活时旧 V1 直接分块会被清理。</p>
 *
 * <p>内容哈希未变且已有激活版本时不产生事件（幂等）；任何异常只记日志，不影响业务写入。</p>
 */
@Service
public class KbBusinessSourceService {
    private static final Logger log = LoggerFactory.getLogger(KbBusinessSourceService.class);

    public static final String TYPE_QUESTION = "QUESTION";
    public static final String TYPE_NOTE = "NOTE";
    public static final String TYPE_STATS = "STATS";
    private static final Map<String, String> DOC_TITLES = Map.of(
            TYPE_QUESTION, "题目索引（自动生成）",
            TYPE_NOTE, "笔记索引（自动生成）",
            TYPE_STATS, "学习画像（自动生成）");

    private final JdbcTemplate jdbc;
    private final KbSourceExtractor extractor;
    private final KbOutboxService outbox;
    private final EmbeddingService embedding;

    public KbBusinessSourceService(JdbcTemplate jdbc, KbSourceExtractor extractor,
                                   KbOutboxService outbox, EmbeddingService embedding) {
        this.jdbc = jdbc;
        this.extractor = extractor;
        this.outbox = outbox;
        this.embedding = embedding;
    }

    /**
     * 当前登录用户的某类业务来源有写入时调用：渲染 → 更新自动索引文档 → 同事务落 outbox。
     *
     * @return 产生的 outbox 事件 id；内容未变或失败时返回 0
     */
    public long enqueueCurrentUser(String uid, String sourceType) {
        if (uid == null || uid.isBlank() || sourceType == null) return 0;
        try {
            return renderAndEmit(uid, sourceType.trim().toUpperCase());
        } catch (Exception e) {
            log.warn("业务来源进 outbox 失败（不影响业务写入） uid={} type={} err={}", uid, sourceType, e.toString());
            return 0;
        }
    }

    /** 把某类业务来源渲染成一份 Markdown（一个来源条目一个二级标题，供分块器按标题切段）。 */
    String renderMarkdown(String uid, String sourceType) {
        List<KbSourceExtractor.SourceItem> items = switch (sourceType) {
            case TYPE_QUESTION -> extractor.collectQuestions();
            case TYPE_NOTE -> extractor.collectNotes(uid);
            case TYPE_STATS -> List.of(extractor.collectStats(uid));
            default -> throw new IllegalArgumentException("未知业务来源类型：" + sourceType);
        };
        StringBuilder sb = new StringBuilder();
        for (KbSourceExtractor.SourceItem it : items) {
            if (it.text() == null || it.text().isBlank()) continue;
            sb.append("## ").append(it.heading() == null ? it.refName() : it.heading()).append("\n\n")
                    .append(it.text().trim()).append("\n\n");
        }
        return sb.toString().trim();
    }

    private long renderAndEmit(String uid, String sourceType) {
        String md = renderMarkdown(uid, sourceType);
        if (md.isBlank()) return 0;
        String hash = EmbeddingService.sha256(md);
        Long docId = findIndexDoc(uid, sourceType);
        if (docId == null) {
            String meta = "{\"indexType\":\"" + sourceType + "\",\"auto\":true}";
            jdbc.update("INSERT INTO studio_kb_document(uid, scope_type, title, source_type, mime, status, meta_json, content_md, content_hash) "
                            + "VALUES(?,?,?,?,?,?,?,?,?)",
                    uid, "USER", DOC_TITLES.getOrDefault(sourceType, "自动索引"), "BUSINESS", "text/markdown",
                    "PARSING", meta, md, hash);
            docId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            if (docId == null) return 0;
        } else {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT content_hash, active_revision_id, delete_state FROM studio_kb_document WHERE id=?", docId);
            if (rows.isEmpty()) return 0;
            Map<String, Object> r = rows.get(0);
            if ("DELETED".equals(String.valueOf(r.get("delete_state")))) return 0;
            boolean same = hash.equals(r.get("content_hash") == null ? null : String.valueOf(r.get("content_hash")));
            if (same && r.get("active_revision_id") != null) return 0;
            jdbc.update("UPDATE studio_kb_document SET content_md=?, content_hash=?, title=? WHERE id=?",
                    md, hash, DOC_TITLES.getOrDefault(sourceType, "自动索引"), docId);
        }
        String key = KbRevisionService.buildKey(docId, hash, embedding.model());
        return outbox.emit(uid, docId, "UPSERT", hash, key);
    }

    private Long findIndexDoc(String uid, String sourceType) {
        List<Long> ids = jdbc.queryForList(
                "SELECT id FROM studio_kb_document WHERE uid=? AND scope_type='USER' AND source_type='BUSINESS' "
                        + "AND JSON_UNQUOTE(JSON_EXTRACT(meta_json,'$.indexType'))=? ORDER BY id LIMIT 1",
                Long.class, uid, sourceType);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /** 为某用户全部「自动索引文档」排空一次 outbox（同步触发渲染；真正构建仍由 Worker 租约执行）。 */
    public List<Long> enqueueAllForCurrentUser(String uid) {
        List<Long> events = new ArrayList<>();
        for (String t : List.of(TYPE_QUESTION, TYPE_NOTE, TYPE_STATS)) {
            long id = enqueueCurrentUser(uid, t);
            if (id > 0) events.add(id);
        }
        return events;
    }

    /**
     * 切片 20：为指定用户重建全部业务来源（在无登录上下文的后台/启动线程中临时注入该用户的合成身份，
     * 使 OwnershipGuard 的「只索引本人可读题目」口径保持不变）。返回产生的事件 id 列表。
     */
    public List<Long> enqueueAllForUser(String uid) {
        if (uid == null || uid.isBlank()) return List.of();
        SecurityContext previous = SecurityContextHolder.getContext();
        List<Long> events = new ArrayList<>();
        try {
            StudioPrincipal principal = new StudioPrincipal(uid, "system-rebuild", "business-rebuild", "",
                    true, List.of("study:self", "library:own", "kb:read", "kb:write"));
            SecurityContext temp = SecurityContextHolder.createEmptyContext();
            temp.setAuthentication(new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
            SecurityContextHolder.setContext(temp);
            for (String t : List.of(TYPE_QUESTION, TYPE_NOTE, TYPE_STATS)) {
                long id = enqueueCurrentUser(uid, t);
                if (id > 0) events.add(id);
            }
        } catch (Exception e) {
            log.warn("后台重建业务来源失败 uid={} err={}", uid, e.toString());
        } finally {
            SecurityContextHolder.setContext(previous);
        }
        return events;
    }

    /**
     * 全量重建所有用户的业务来源（管理员调用 / 启动对账）：包括历史上未物化 content_md、
     * 或尚未进入 V2 激活版本（active_revision_id 为空）的自动索引文档。
     */
    public List<Long> enqueueAllUsersBusinessSources() {
        List<String> uids;
        try {
            uids = jdbc.queryForList(
                    "SELECT DISTINCT uid FROM studio_kb_document WHERE source_type='BUSINESS' AND delete_state='NORMAL' AND uid IS NOT NULL",
                    String.class);
        } catch (Exception e) {
            return List.of();
        }
        List<Long> events = new ArrayList<>();
        for (String uid : uids) events.addAll(enqueueAllForUser(uid));
        return events;
    }

    /** 启动对账用：只挑「业务自动索引文档正文为空或没有 V2 激活版本」的用户重建，避免每次启动全量重渲染。 */
    public List<Long> reconcileMissingBusinessDocs() {
        List<String> uids;
        try {
            uids = jdbc.queryForList(
                    "SELECT DISTINCT uid FROM studio_kb_document WHERE source_type='BUSINESS' AND delete_state='NORMAL' "
                            + "AND uid IS NOT NULL AND (content_md IS NULL OR content_md='' OR active_revision_id IS NULL)",
                    String.class);
        } catch (Exception e) {
            return List.of();
        }
        List<Long> events = new ArrayList<>();
        for (String uid : uids) events.addAll(enqueueAllForUser(uid));
        return events;
    }
}
