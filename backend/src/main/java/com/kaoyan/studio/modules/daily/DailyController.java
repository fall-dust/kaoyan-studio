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
 * 权限分层：公共句写入、直接改公共已核状态、直发公共库限 content:write；个人私有句库、个人分类、推荐投稿与公共核对反馈均需 study:self（AI 调用另需 ai:use）。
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
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> saveCategory(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(dailyService.saveCategory(body));
    }

    @PostMapping("/categories/batch-enabled")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<List<Map<String, Object>>> batchCategoryEnabled(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(dailyService.batchSetCategoryEnabled(body));
    }

    @PostMapping("/categories/sync-public")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> syncPublicCategories() {
        return ApiResult.ok(dailyService.syncPublicCategories(CurrentUser.uid()));
    }

    @GetMapping("/public-cat-tags")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<List<Map<String, Object>>> publicCategoryTags() {
        return ApiResult.ok(dailyService.publicCategoryTags(CurrentUser.uid()));
    }

    @DeleteMapping("/categories/{id}")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> deleteCategory(@PathVariable Long id) {
        return ApiResult.ok(undoService.executeDirect("OPS_DELETE", Map.of("kind", "daily-category", "id", id)));
    }

    @GetMapping("/lines")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> lines(@RequestParam(required = false) Long categoryId,
                                               @RequestParam(required = false) String categoryCode,
                                               @RequestParam(required = false) String status,
                                               @RequestParam(required = false) String origin,
                                               @RequestParam(required = false) String keyword,
                                               @RequestParam(required = false, defaultValue = "public") String scope,
                                               @RequestParam(defaultValue = "1") int page,
                                               @RequestParam(defaultValue = "20") int size) {
        return ApiResult.ok(dailyService.listLines(categoryId, categoryCode, status, origin, keyword, scope, page, size));
    }

    @PostMapping("/lines")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> saveLine(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(dailyService.saveLine(body, strTargetScope(body)));
    }

    @GetMapping("/lines/{id}")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> lineDetail(@PathVariable Long id) {
        return ApiResult.ok(dailyService.getVisibleLine(id));
    }

    @PostMapping("/dedup/precheck")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> dedupPrecheck(@RequestBody Map<String, Object> body) {
        String text = body.get("text") == null ? "" : String.valueOf(body.get("text"));
        return ApiResult.ok(dailyService.precheckText(text));
    }

    @PostMapping("/lines/batch")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> batchAddLines(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(dailyService.batchAddLines(body));
    }

    @DeleteMapping("/lines/{id}")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> deleteLine(@PathVariable Long id) {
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
    public ApiResult<Map<String, Object>> adoptLine(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body) {
        String catCode = body != null && body.get("categoryCode") != null ? String.valueOf(body.get("categoryCode")) : null;
        boolean forceNew = body != null && "true".equals(String.valueOf(body.get("forceNew")));
        return ApiResult.ok(dailyService.publishToPublic(id, catCode, false, forceNew));
    }

    /** 内容管理员将私有句直接发布进全站公共句库（不必先投稿再收编），自动同步分类并可选入公共库后立即 AI 核对。 */
    @PostMapping("/lines/{id}/publish")
    @PreAuthorize("hasAuthority('content:write')")
    public ApiResult<Map<String, Object>> publishLine(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body) {
        String catCode = body != null && body.get("categoryCode") != null ? String.valueOf(body.get("categoryCode")) : null;
        boolean autoCheck = body == null || body.get("autoCheck") == null || !"false".equals(String.valueOf(body.get("autoCheck")));
        boolean forceNew = body != null && "true".equals(String.valueOf(body.get("forceNew")));
        return ApiResult.ok(dailyService.publishToPublic(id, catCode, autoCheck, forceNew));
    }

    /** 批量把私有句加入全站公共句库（管理员）：逐句归并/新建/近似待确认，可选批量 AI 核对。 */
    @PostMapping("/lines/batch-publish")
    @PreAuthorize("hasAuthority('content:write') or hasAuthority('system:admin')")
    public ApiResult<Map<String, Object>> batchPublishLines(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(dailyService.batchPublishToPublic(body));
    }

    /** 普通用户把公共句收进自己的专属句库：复制私有副本并把源分类同步进本人分类字典（不带原分类行 id）。 */
    @PostMapping("/lines/{id}/fork")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> forkLine(@PathVariable Long id) {
        return ApiResult.ok(dailyService.forkToMine(id));
    }

    @PostMapping("/gen/preview")
    @PreAuthorize("hasAuthority('study:self') and hasAuthority('ai:use')")
    public ApiResult<Map<String, Object>> previewGen(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(dailyService.previewGen(body, strTargetScope(body)));
    }

    /** 启动后台 AI 候选句生成：关闭标签页/刷新不影响后台生成，结果按用户保留可恢复。 */
    @PostMapping("/gen/jobs")
    @PreAuthorize("hasAuthority('study:self') and hasAuthority('ai:use')")
    public ApiResult<Map<String, Object>> startGenJob(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(dailyService.startGenJob(body, strTargetScope(body)));
    }

    /** 最近一次 AI 候选句生成任务（含运行进度或生成结果），用于关闭标签页后恢复。 */
    @GetMapping("/gen/jobs/latest")
    @PreAuthorize("hasAuthority('study:self') and hasAuthority('ai:use')")
    public ApiResult<Map<String, Object>> latestGenJob() {
        return ApiResult.ok(dailyService.latestGenJob());
    }

    /** 最近多条生成任务历史（含成功与失败记录，持久化于数据库）。 */
    @GetMapping("/gen/jobs")
    @PreAuthorize("hasAuthority('study:self') and hasAuthority('ai:use')")
    public ApiResult<List<Map<String, Object>>> listGenJobs(@RequestParam(defaultValue = "10") int limit) {
        return ApiResult.ok(dailyService.listGenJobs(limit));
    }

    /** 按 jobKey 精确获取某次生成任务（含候选结果、通知说明、错误原因），供通知点击与重开恢复。 */
    @GetMapping("/gen/jobs/{jobKey}")
    @PreAuthorize("hasAuthority('study:self') and hasAuthority('ai:use')")
    public ApiResult<Map<String, Object>> getGenJob(@PathVariable String jobKey) {
        return ApiResult.ok(dailyService.getGenJob(jobKey));
    }

    /** 标记某次已完成任务已读（查看结果后消除未读提示）。 */
    @PostMapping("/gen/jobs/{jobKey}/seen")
    @PreAuthorize("hasAuthority('study:self') and hasAuthority('ai:use')")
    public ApiResult<Void> markGenJobSeen(@PathVariable String jobKey) {
        dailyService.markGenJobSeen(jobKey);
        return ApiResult.ok();
    }

    /** 采纳候选后回写任务结果状态（可指定 jobKey，持久化到数据库）。 */
    @PostMapping("/gen/jobs/{jobKey}/adopted")
    @PreAuthorize("hasAuthority('study:self') and hasAuthority('ai:use')")
    public ApiResult<Void> patchGenJobById(@PathVariable String jobKey, @RequestBody(required = false) Map<String, Object> body) {
        dailyService.patchGenJob(jobKey, body == null ? Map.of() : body);
        return ApiResult.ok();
    }

    /** 兼容旧版前端调用：仅更新最近一次任务采纳状态。 */
    @PostMapping("/gen/jobs/latest/adopted")
    @PreAuthorize("hasAuthority('study:self') and hasAuthority('ai:use')")
    public ApiResult<Void> patchGenJob(@RequestBody(required = false) Map<String, Object> body) {
        dailyService.patchGenJob(null, body == null ? Map.of() : body);
        return ApiResult.ok();
    }

    /** 仅用户显式删除时才删除指定任务记录（运行中任务不可删除）。 */
    @DeleteMapping("/gen/jobs/{jobKey}")
    @PreAuthorize("hasAuthority('study:self') and hasAuthority('ai:use')")
    public ApiResult<Void> deleteGenJob(@PathVariable String jobKey) {
        dailyService.deleteGenJob(jobKey);
        return ApiResult.ok();
    }

    /** 保留路由兼容旧缓存页面：不再允许隐式删除任务（失败记录必须保留可见）。 */
    @DeleteMapping("/gen/jobs/latest")
    @PreAuthorize("hasAuthority('study:self') and hasAuthority('ai:use')")
    public ApiResult<Void> clearGenJob() {
        return ApiResult.ok();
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

    @PostMapping("/lines/{id}/feedback")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> submitFeedback(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        return ApiResult.ok(dailyService.submitPublicFeedback(id, body));
    }

    @DeleteMapping("/lines/{id}/feedback")
    @PreAuthorize("hasAuthority('study:self')")
    public ApiResult<Map<String, Object>> withdrawMyFeedback(@PathVariable Long id) {
        return ApiResult.ok(dailyService.withdrawMyFeedback(id));
    }

    @PostMapping("/lines/{id}/feedback/resolve")
    @PreAuthorize("hasAuthority('content:write') or hasAuthority('system:admin')")
    public ApiResult<Map<String, Object>> resolveFeedback(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body) {
        return ApiResult.ok(dailyService.resolvePublicFeedback(id, body == null ? Map.of() : body));
    }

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
