package com.kaoyan.studio.modules.bank;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.modules.audit.AuditService;
import com.kaoyan.studio.modules.bank.entity.Question;
import com.kaoyan.studio.modules.bank.entity.Tag;
import com.kaoyan.studio.modules.bank.entity.TagCategory;
import com.kaoyan.studio.modules.bank.mapper.TagCategoryMapper;
import com.kaoyan.studio.modules.bank.mapper.TagMapper;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

@RestController
public class QuestionController {
    private final com.kaoyan.studio.modules.undo.UndoService undoService;
    private final QuestionService questionService;
    private final TagMapper tagMapper;
    private final TagCategoryMapper tagCategoryMapper;
    private final AuditService auditService;

    public QuestionController(QuestionService questionService, TagMapper tagMapper,
                              TagCategoryMapper tagCategoryMapper, AuditService auditService, com.kaoyan.studio.modules.undo.UndoService undoService) {
        this.questionService = questionService;
        this.tagMapper = tagMapper;
        this.tagCategoryMapper = tagCategoryMapper;
        this.auditService = auditService;
            this.undoService = undoService;
    }

    @PreAuthorize("hasAnyAuthority('content:read','study:self')")
    @GetMapping("/api/questions")
    public ApiResult<List<Map<String, Object>>> search(@RequestParam(required = false) Long bankId,
                                                      @RequestParam(required = false) String keyword,
                                                      @RequestParam(required = false) String qType,
                                                      @RequestParam(required = false) Long tagId,
                                                      @RequestParam(required = false) Boolean starred,
                                                      @RequestParam(required = false) Boolean inPool) {
        return ApiResult.ok(questionService.search(bankId, keyword, qType, tagId, starred, inPool));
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
        // 未传的字段保留旧值
        if (!body.containsKey("stemMd") || q.getStemMd() == null) {
            throw new com.kaoyan.studio.common.BizException("题干 stemMd 不能为空");
        }
        List<Long> tagIds = body.get("tagIds") != null ? BankController.UndoListHelper.longs(body.get("tagIds")) : null;
        List<Long> bankIds = body.get("bankIds") != null ? BankController.UndoListHelper.longs(body.get("bankIds")) : null;
        Question saved = questionService.saveQuestion(q, tagIds, bankIds);
        auditService.record("question.update", "question", String.valueOf(saved.getId()), Map.of("qrev", saved.getQrev()));
        return ApiResult.ok(saved);
    }

    private void fill(Question q, Map<String, Object> b) {
        if (b.get("qid") != null) q.setQid(String.valueOf(b.get("qid")));
        if (b.get("qType") != null) q.setQType(String.valueOf(b.get("qType")));
        q.setSection(strOrNull(b.get("section")));
        q.setPart(strOrNull(b.get("part")));
        q.setSubNo(strOrNull(b.get("subNo")));
        q.setChapterName(strOrNull(b.get("chapterName")));
        q.setBookName(strOrNull(b.get("bookName")));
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
    public ApiResult<Void> setMeta(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        questionService.setMeta(id, body);
        return ApiResult.ok();
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/questions/{id}/pool")
    public ApiResult<Void> pool(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        questionService.setPoolState(id, String.valueOf(body.get("action")));
        return ApiResult.ok();
    }

    @PreAuthorize("hasAnyAuthority('content:read','study:self')")
    @GetMapping("/api/tags")
    public ApiResult<Map<String, Object>> tags() {
        return ApiResult.ok(Map.of(
                "categories", tagCategoryMapper.selectList(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<TagCategory>().orderByAsc(TagCategory::getSortOrder)),
                "tags", tagMapper.selectList(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Tag>().orderByAsc(Tag::getSortOrder, Tag::getId))
        ));
    }

    @PreAuthorize("hasAuthority('content:write')")
    @PostMapping("/api/tag-categories")
    public ApiResult<TagCategory> saveCategory(@RequestBody TagCategory body) {
        if (body.getName() == null || body.getName().isBlank()) throw new com.kaoyan.studio.common.BizException("分类名不能为空");
        if (body.getColor() == null) body.setColor("#1f5c5a");
        tagCategoryMapper.insertOrUpdate(body);
        return ApiResult.ok(body);
    }

    @PreAuthorize("hasAuthority('content:write')")
    @DeleteMapping("/api/tag-categories/{id}")
    public ApiResult<Map<String, Object>> deleteCategory(@PathVariable Long id) {
        return ApiResult.ok(undoService.executeDirect("OPS_DELETE", Map.of("kind", "tag-category", "id", id)));
    }

    @PreAuthorize("hasAuthority('content:write')")
    @PostMapping("/api/tags")
    public ApiResult<Tag> saveTag(@RequestBody Tag body) {
        if (body.getName() == null || body.getName().isBlank()) throw new com.kaoyan.studio.common.BizException("标签名不能为空");
        if (body.getCategoryId() == null) {
            TagCategory first = tagCategoryMapper.selectList(null).stream().findFirst().orElse(null);
            if (first == null) {
                first = new TagCategory();
                first.setName("默认标签");
                first.setColor("#1f5c5a");
                tagCategoryMapper.insert(first);
            }
            body.setCategoryId(first.getId());
        }
        tagMapper.insertOrUpdate(body);
        return ApiResult.ok(body);
    }

    @PreAuthorize("hasAuthority('content:write')")
    @DeleteMapping("/api/tags/{id}")
    public ApiResult<Map<String, Object>> deleteTag(@PathVariable Long id) {
        return ApiResult.ok(undoService.executeDirect("OPS_DELETE", Map.of("kind", "tag", "id", id)));
    }

    // 标签写入的是全局 studio_question_tag，属于公共 L2 组织信息，收紧为内容管理员；个人分类覆盖走 /meta 的 chapterOverride
    @PreAuthorize("hasAuthority('content:write')")
    @PutMapping("/api/questions/{id}/tags")
    public ApiResult<Void> setQuestionTags(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        questionService.replaceTags(id, BankController.UndoListHelper.longs(body.get("tagIds")));
        return ApiResult.ok();
    }
}
