package com.kaoyan.studio.modules.ops;

import com.kaoyan.studio.common.ApiResult;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 后台任务中心（四类任务统一聚合：每日一句生成、每日一句自动核对、单题精讲、批量精讲）。
 * 所有动作委托 BackgroundTaskService → 各业务 Service 现有方法，严格按 CurrentUser.uid() 隔离。
 */
@RestController
@RequestMapping("/api/background-tasks")
public class BackgroundTaskController {
    private final BackgroundTaskService taskService;

    public BackgroundTaskController(BackgroundTaskService taskService) {
        this.taskService = taskService;
    }

    /** 进行中的任务（统一 key/kind/taskId/percent/title/subtitle/detail 结构）。 */
    @GetMapping
    public ApiResult<List<Map<String, Object>>> active() {
        return ApiResult.ok(taskService.active());
    }

    /** 最近完成的任务（四类合并、CANCELLED 已在 SQL 排除、hidden 隐藏与 seen 未读统一处理，过滤后排序取前 N 条）。 */
    @GetMapping("/recent")
    public ApiResult<List<Map<String, Object>>> recent(@RequestParam(defaultValue = "20") int limit,
                                                      @RequestParam(required = false) String status,
                                                      @RequestParam(required = false) String kind) {
        return ApiResult.ok(taskService.recent(limit, status, kind));
    }

    /** 取消任务（完全回退到发起前，不留已取消记录）。 */
    @PostMapping("/cancel")
    public ApiResult<Map<String, Object>> cancel(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(taskService.cancel(strVal(body, "kind"), strVal(body, "taskId")));
    }

    /** 重试失败任务（精讲续跑失败步、批次重试失败题、生成/核对重跑一次）。 */
    @PostMapping("/retry")
    @PreAuthorize("hasAuthority('ai:use')")
    public ApiResult<Map<String, Object>> retry(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(taskService.retry(strVal(body, "kind"), strVal(body, "taskId")));
    }

    /** 标记单条任务已读（同时兼容同步每日一句任务抽屉的 seen 字段）。 */
    @PostMapping("/mark-seen")
    public ApiResult<Void> markSeen(@RequestBody Map<String, Object> body) {
        taskService.markSeen(strVal(body, "kind"), strVal(body, "taskId"));
        return ApiResult.ok();
    }

    /** 全部标记已读（消除任务中心未读角标）。 */
    @PostMapping("/mark-all-seen")
    public ApiResult<Void> markAllSeen() {
        taskService.markAllSeen();
        return ApiResult.ok();
    }

    /** 移除单条最近完成记录（逻辑隐藏，不影响已生成讲义与已入库句子）。 */
    @PostMapping("/hide")
    public ApiResult<Void> hide(@RequestBody Map<String, Object> body) {
        taskService.hideRecent(strVal(body, "kind"), strVal(body, "taskId"));
        return ApiResult.ok();
    }

    /** 清空最近完成列表（逻辑隐藏全部终态记录，不影响源业务数据与讲义版本）。 */
    @PostMapping("/clear-recent")
    public ApiResult<Void> clearRecent() {
        taskService.clearRecent();
        return ApiResult.ok();
    }

    private static String strVal(Map<String, Object> body, String key) {
        Object v = body == null ? null : body.get(key);
        return v == null ? "" : String.valueOf(v);
    }
}
