package com.kaoyan.studio.modules.bank;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.modules.audit.AuditService;
import com.kaoyan.studio.modules.bank.entity.Question;
import com.kaoyan.studio.modules.bank.entity.Tag;
import com.kaoyan.studio.modules.bank.entity.TagCategory;

import org.springframework.web.bind.annotation.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

@RestController
public class QuestionController {
    private final com.kaoyan.studio.modules.undo.UndoService undoService;
    private final QuestionService questionService;
    private final TagService tagService;
    private final AuditService auditService;

    public QuestionController(QuestionService questionService, TagService tagService,
                              com.kaoyan.studio.modules.undo.UndoService undoService,
                              AuditService auditService) {
        this.questionService = questionService;
        this.tagService = tagService;
        this.undoService = undoService;
        this.auditService = auditService;
    }

    @PreAuthorize("hasAnyAuthority('content:read','study:self')")
    @GetMapping("/api/questions")
    public ApiResult<List<Map<String, Object>>> search(@RequestParam(required = false) Long bankId,
                                                      @RequestParam(required = false) String keyword,
                                                      @RequestParam(required = false) String qType,
                                                      @RequestParam(required = false) Long tagId,
                                                      @RequestParam(required = false) Boolean starred,
                                                      @RequestParam(required = false) Boolean inPool,
                                                      @RequestParam(required = false) String scope) {
        return ApiResult.ok(questionService.search(bankId, keyword, qType, tagId, starred, inPool, scope));
    }

    @PreAuthorize("hasAnyAuthority('content:read','study:self')")
    @GetMapping("/api/questions/{id}/detail")
    public ApiResult<Map<String, Object>> detail(@PathVariable Long id) {
        return ApiResult.ok(questionService.detail(id));
    }

    @PreAuthorize("hasAnyAuthority('content:write','library:own')")
    @PostMapping("/api/questions")
    public ApiResult<Question> create(@RequestBody Map<String, Object> body) {
        Question q = new Question();
        fill(q, body);
        List<Long> tagIds = body.get("tagIds") != null ? BankController.UndoListHelper.longs(body.get("tagIds")) : null;
        List<Long> bankIds = body.get("bankIds") != null ? BankController.UndoListHelper.longs(body.get("bankIds")) : null;
        Question saved = questionService.saveQuestion(q, tagIds, bankIds);
        auditService.record("question.create", "question", String.valueOf(saved.getId()), Map.of("qid", saved.getQid()));
        return ApiResult.ok(saved);
    }

    @PreAuthorize("hasAnyAuthority('content:write','library:own')")
    @PutMapping("/api/questions/{id}")
    public ApiResult<Question> update(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        Question q = new Question();
        q.setId(id);
        fill(q, body);
        // 未传的字段保留旧值（题干缺失时由 QuestionService 回退旧值并校验非空）
        List<Long> tagIds = body.get("tagIds") != null ? BankController.UndoListHelper.longs(body.get("tagIds")) : null;
        List<Long> bankIds = body.get("bankIds") != null ? BankController.UndoListHelper.longs(body.get("bankIds")) : null;
        Question saved = questionService.saveQuestion(q, tagIds, bankIds);
        auditService.record("question.update", "question", String.valueOf(saved.getId()), Map.of("qrev", saved.getQrev()));
        return ApiResult.ok(saved);
    }

    @PreAuthorize("hasAnyAuthority('content:write','library:own')")
    @PostMapping("/api/questions/batch-subject")
    public ApiResult<Map<String, Object>> batchSubject(@RequestBody Map<String, Object> body) {
        List<Long> ids = body.get("questionIds") == null ? List.of() : BankController.UndoListHelper.longs(body.get("questionIds"));
        Map<String, Object> result = questionService.changeSubjectBatch(ids, body.get("subjectCode") == null ? null : String.valueOf(body.get("subjectCode")));
        auditService.record("question.batch-subject", "question", String.valueOf(ids.size()),
                Map.of("subject", String.valueOf(result.get("subjectCode")), "updated", String.valueOf(result.get("updated"))));
        return ApiResult.ok(result);
    }

    private void fill(Question q, Map<String, Object> b) {
        if (b.get("qid") != null) q.setQid(String.valueOf(b.get("qid")));
        if (b.get("qType") != null) q.setQType(String.valueOf(b.get("qType")));
        q.setSection(strOrNull(b.get("section")));
        q.setPart(strOrNull(b.get("part")));
        q.setSubNo(strOrNull(b.get("subNo")));
        q.setChapterName(strOrNull(b.get("chapterName")));
        q.setBookName(strOrNull(b.get("bookName")));
        if (b.containsKey("subjectCode")) {
            q.setSubjectCode(strOrNull(b.get("subjectCode")));
            q.setSubjectCodeProvided(true);
        }
        if (b.get("maxScore") != null) q.setMaxScore(new java.math.BigDecimal(String.valueOf(b.get("maxScore"))));
        q.setStemMd(strOrNull(b.get("stemMd")));
        if (b.get("opts") instanceof List<?> list) q.setOpts(new ArrayList<>(list));
        q.setAnswerMd(strOrNull(b.get("answerMd")));
        q.setAnalysisMd(strOrNull(b.get("analysisMd")));
        if (b.get("figures") instanceof List<?> list) {
            List<Map<String, Object>> figs = new ArrayList<>();
            for (Object o : list) if (o instanceof Map<?, ?> m) figs.add(new LinkedHashMap<>((Map<String, Object>) m));
            q.setFigures(figs);
        }
        if (b.containsKey("modules")) q.setModules(b.get("modules"));
        if (b.get("meta") instanceof Map<?, ?> m) q.setMeta(new LinkedHashMap<>((Map<String, Object>) m));
        q.setSourceNote(strOrNull(b.get("sourceNote")));
    }

    private String strOrNull(Object o) { return o == null ? null : String.valueOf(o); }

    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/questions/{id}/meta")
    public ApiResult<Map<String, Object>> setMeta(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        return ApiResult.ok(questionService.setMeta(id, body));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/questions/{id}/pool")
    public ApiResult<Void> pool(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        questionService.setPoolState(id, String.valueOf(body.get("action")));
        return ApiResult.ok();
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/tags")
    public ApiResult<Map<String, Object>> tags() {
        return ApiResult.ok(tagService.catalog());
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/api/tag-categories")
    public ApiResult<Map<String, Object>> saveCategory(@RequestBody TagCategory body) {
        return ApiResult.ok(tagService.saveCategory(body));
    }

    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/api/tag-categories/{id}")
    public ApiResult<Map<String, Object>> deleteCategory(@PathVariable Long id) {
        undoService.executeDirect("OPS_DELETE", Map.of("kind", "tag-category", "id", id));
        return ApiResult.ok(Map.of("deleted", true));
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/api/tags")
    public ApiResult<Map<String, Object>> saveTag(@RequestBody Tag body) {
        return ApiResult.ok(tagService.saveTag(body));
    }

    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/api/tags/{id}")
    public ApiResult<Map<String, Object>> deleteTag(@PathVariable Long id) {
        undoService.executeDirect("OPS_DELETE", Map.of("kind", "tag", "id", id));
        return ApiResult.ok(Map.of("deleted", true));
    }

    // 我的标签按 uid 隔离：写本人对可读题目的标签映射，不修改他人的标签或原题公共属性
    @PreAuthorize("isAuthenticated()")
    @PutMapping("/api/questions/{id}/tags")
    public ApiResult<Void> setQuestionTags(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        questionService.replaceTags(id, BankController.UndoListHelper.longs(body.get("tagIds")));
        return ApiResult.ok();
    }

}

