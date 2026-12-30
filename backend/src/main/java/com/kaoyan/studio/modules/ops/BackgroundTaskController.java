package com.kaoyan.studio.modules.ops;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.modules.ai.TutorService;
import com.kaoyan.studio.modules.daily.DailyService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 后台耗时任务总入口：顶栏任务中心轮询此接口，返回当前用户正在运行的任务与最近完成的生成记录。
 * 目前聚合：AI 精讲单题运行、批量 AI 精讲、每日一句 AI 生成候选与后台自动核对；后续新增后台任务可在此扩展。
 */
@RestController
public class BackgroundTaskController {
    private final TutorService tutorService;
    private final DailyService dailyService;

    public BackgroundTaskController(TutorService tutorService, DailyService dailyService) {
        this.tutorService = tutorService;
        this.dailyService = dailyService;
    }

    @GetMapping("/api/background-tasks")
    public ApiResult<List<Map<String, Object>>> active() {
        List<Map<String, Object>> out = new ArrayList<>();
        out.addAll(dailyService.activeBackgroundTasks());
        out.addAll(tutorService.activeBackgroundTasks());
        return ApiResult.ok(out);
    }

    /** 最近完成的生成任务（含成功/失败与未读标记），供任务中心保留查看入口与跨页通知。 */
    @GetMapping("/api/background-tasks/recent")
    public ApiResult<List<Map<String, Object>>> recent() {
        return ApiResult.ok(dailyService.recentGenTasks());
    }
}