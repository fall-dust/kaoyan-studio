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
 * 每日一句 REST 接口（唯一权威入口，旧 OpsController 的 /api/daily/day、单数 /line、/category 等遗产已移除）。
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
        return ApiResult.ok(dailyService.listCategories());
    }

    @PostMapping("/categories")
    @PreAuthorize("hasAuthority('content:write')")
    public ApiResult<Map<String, Object>> saveCategory(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(dailyService.saveCategory(body));
    }

    @DeleteMapping("/categories/{id}")
    @PreAuthorize("hasAuthority('content:write')")
    public ApiResult<Map<String, Object>> deleteCategory(@PathVariable Long id) {
        // 非空分类不可删除的具体理由由 UndoService 预览直接返回；仅空分类可删且可撤回
        return ApiResult.ok(undoService.executeDirect("OPS_DELETE", Map.of("kind", "daily-category", "id", id)));
    }

    @GetMapping("/lines")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> lines(@RequestParam(required = false) Long categoryId,
                                               @RequestParam(required = false) String status,
                                               @RequestParam(required = false) String origin,
                                               @RequestParam(required = false) String keyword,
                                               @RequestParam(defaultValue = "1") int page,
                                               @RequestParam(defaultValue = "20") int size) {
        return ApiResult.ok(dailyService.listLines(categoryId, status, origin, keyword, page, size));
    }

    @PostMapping("/lines")
    @PreAuthorize("hasAuthority('content:write')")
    public ApiResult<Map<String, Object>> saveLine(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(dailyService.saveLine(body));
    }

    @PostMapping("/lines/batch")
    @PreAuthorize("hasAuthority('content:write')")
    public ApiResult<Map<String, Object>> batchAddLines(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(dailyService.batchAddLines(body));
    }

    @DeleteMapping("/lines/{id}")
    @PreAuthorize("hasAuthority('content:write')")
    public ApiResult<Map<String, Object>> deleteLine(@PathVariable Long id) {
        return ApiResult.ok(undoService.executeDirect("OPS_DELETE", Map.of("kind", "daily-line", "id", id)));
    }

    @PostMapping("/gen/preview")
    @PreAuthorize("hasAuthority('content:write') and hasAuthority('ai:use')")
    public ApiResult<Map<String, Object>> previewGen(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(dailyService.previewGen(body));
    }

    @PostMapping("/parse/preview")
    @PreAuthorize("hasAuthority('content:write') and hasAuthority('ai:use')")
    public ApiResult<Map<String, Object>> previewParse(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(dailyService.previewParse(body));
    }

    @PostMapping("/check")
    @PreAuthorize("hasAuthority('content:write') and hasAuthority('ai:use')")
    public ApiResult<Map<String, Object>> check(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> r = dailyService.checkLines(body == null ? Map.of() : body, null);
        if (body != null && body.get("ids") instanceof List<?> ids && ids.size() == 1 && inumOf(r.get("checked")) == 0) {
            throw new BizException("模型未返回该句的核对结论，请重试");
        }
        return ApiResult.ok(r);
    }

    @PostMapping("/verify")
    @PreAuthorize("hasAuthority('content:write')")
    public ApiResult<Map<String, Object>> verifyManual(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(dailyService.verifyManual(body));
    }

    private static int inumOf(Object o) {
        if (o instanceof Number n) return n.intValue();
        try { return Integer.parseInt(String.valueOf(o)); } catch (Exception e) { return 0; }
    }
}
