package com.kaoyan.studio.modules.daily;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.undo.UndoService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 每日一句 REST 接口（唯一权威入口）。
 * 权限分层：公共句库与公共分类维护限 content:write；个人私有句库与个人偏好仅需 study:self（AI 调用另需 ai:use）。
 */
@RestController
@RequestMapping("/api/daily")
public class DailyController {
    private final DailyService dailyService;
    private final UndoService undoService;

    public DailyController(DailyService dailyService, UndoService undoService) {
        this.dailyService = dailyService;
        this.undoService = undoService;
    }

    @GetMapping("/today")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> today() {
        return ApiResult.ok(dailyService.today(CurrentUser.uid()));
    }

    @PostMapping("/next")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> next() {
        return ApiResult.ok(dailyService.next(CurrentUser.uid(), true));
    }

    @GetMapping("/prefs")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> prefs() {
        return ApiResult.ok(dailyService.getPrefs(CurrentUser.uid()));
    }

    @PutMapping("/prefs")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> savePrefs(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(dailyService.savePrefs(CurrentUser.uid(), body));
    }

    @GetMapping("/prompts")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<List<Map<String, Object>>> prompts() {
        return ApiResult.ok(dailyService.effectivePrompts());
    }

    @GetMapping("/categories")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<List<Map<String, Object>>> categories() {
        return ApiResult.ok(dailyService.listCategories(CurrentUser.uid()));
    }

    @PostMapping("/categories")
    @PreAuthorize("hasAuthority('content:write')")
    public ApiResult<Map<String, Object>> saveCategory(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(dailyService.saveCategory(body));
    }

    @DeleteMapping("/categories/{id}")
    @PreAuthorize("hasAuthority('content:write')")
    public ApiResult<Map<String, Object>> deleteCategory(@PathVariable Long id) {
        // 非空分类（含仍有他人私有句的分类）不可删除的具体理由由 UndoService 预览直接返回；仅空分类可删且可撤回
        return ApiResult.ok(undoService.executeDirect("OPS_DELETE", Map.of("kind", "daily-category", "id", id)));
    }

    @GetMapping("/lines")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> lines(@RequestParam(required = false) Long categoryId,
                                               @RequestParam(required = false) String status,
                                               @RequestParam(required = false) String origin,
                                               @RequestParam(required = false) String keyword,
                                               @RequestParam(required = false, defaultValue = "public") String scope,
                                               @RequestParam(defaultValue = "1") int page,
                                               @RequestParam(defaultValue = "20") int size) {
        return ApiResult.ok(dailyService.listLines(categoryId, status, origin, keyword, scope, page, size));
    }

    @PostMapping("/lines")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> saveLine(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(dailyService.saveLine(body, strTargetScope(body)));
    }

    @PostMapping("/lines/batch")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> batchAddLines(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(dailyService.batchAddLines(body));
    }

    @DeleteMapping("/lines/{id}")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> deleteLine(@PathVariable Long id) {
        // 具体归属校验在 UndoService 权限与执行双层强制：公共行需 content:write，私有行须本人
        return ApiResult.ok(undoService.executeDirect("OPS_DELETE", Map.of("kind", "daily-line", "id", id)));
    }

    @PostMapping("/lines/{id}/recommend")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> recommendLine(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body) {
        String action = body != null && body.get("action") != null ? String.valueOf(body.get("action")) : "request";
        return ApiResult.ok(dailyService.recommendLine(id, action));
    }

    @PostMapping("/lines/{id}/adopt")
    @PreAuthorize("hasAuthority('content:write')")
    public ApiResult<Map<String, Object>> adoptLine(@PathVariable Long id) {
        return ApiResult.ok(dailyService.adoptLine(id));
    }

    @PostMapping("/gen/preview")
    @PreAuthorize("hasAuthority('study:self') and hasAuthority('ai:use')")
    public ApiResult<Map<String, Object>> previewGen(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(dailyService.previewGen(body, strTargetScope(body)));
    }

    @PostMapping("/parse/preview")
    @PreAuthorize("hasAuthority('study:self') and hasAuthority('ai:use')")
    public ApiResult<Map<String, Object>> previewParse(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(dailyService.previewParse(body, strTargetScope(body)));
    }

    @PostMapping("/check")
    @PreAuthorize("hasAuthority('study:self') and hasAuthority('ai:use')")
    public ApiResult<Map<String, Object>> check(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> r = dailyService.checkLines(body == null ? Map.of() : body, null);
        if (body != null && body.get("ids") instanceof List<?> ids && ids.size() == 1 && inumOf(r.get("checked")) == 0) {
            throw new BizException("模型未返回该句的核对结论（或无核对这句的权限），请重试");
        }
        return ApiResult.ok(r);
    }

    /** 普通用户可对公共句提交核对意见（确认无误 / 存疑有误 + 依据），不直接改写公共已核状态。 */
    @PostMapping("/lines/{id}/feedback")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> submitFeedback(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        return ApiResult.ok(dailyService.submitPublicFeedback(id, body));
    }

    /** 普通用户请求 AI 参考核对公共句（只返回建议结论与依据，不改公共句已核状态）。 */
    @PostMapping("/lines/{id}/check-advice")
    @PreAuthorize("hasAuthority('study:self') and hasAuthority('ai:use')")
    public ApiResult<Map<String, Object>> checkAdvice(@PathVariable Long id) {
        return ApiResult.ok(dailyService.aiCheckPublicAdvice(id));
    }

    @PostMapping("/verify")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> verifyManual(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(dailyService.verifyManual(body, strTargetScope(body)));
    }

    private static String strTargetScope(Map<String, Object> body) {
        Object v = body.get("targetScope");
        if (v == null) v = body.get("scope");
        String s = v == null ? "" : String.valueOf(v).trim();
        if (s.isEmpty()) return DailyService.hasAuthority("content:write") ? "public" : "mine";
        return s;
    }

    private static int inumOf(Object o) {
        if (o instanceof Number n) return n.intValue();
        try { return Integer.parseInt(String.valueOf(o)); } catch (Exception e) { return 0; }
    }
}
