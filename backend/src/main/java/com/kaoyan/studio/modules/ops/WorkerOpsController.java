package com.kaoyan.studio.modules.ops;

import com.kaoyan.studio.common.ApiResult;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 后台 Worker 运行状态只读接口（与运行日志共用 ops:system / system:admin 权限）。
 *
 * <p>只暴露实例标识、节点、最近心跳时间、最近结果与当轮指标；不返回文件路径、密钥或业务正文。</p>
 */
@RestController
public class WorkerOpsController {

    private final WorkerStatusService status;

    public WorkerOpsController(WorkerStatusService status) {
        this.status = status;
    }

    @GetMapping("/api/ops/workers")
    @PreAuthorize("hasAuthority('ops:system') or hasAuthority('system:admin')")
    public ApiResult<Map<String, Object>> workers() {
        return ApiResult.ok(status.snapshot());
    }
}
