package com.kaoyan.studio.modules.audit;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.modules.audit.entity.AuditLog;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/audit")
@PreAuthorize("hasAuthority('audit:read') or hasAuthority('system:admin')")
public class AuditController {
    private final AuditService auditService;

    public AuditController(AuditService auditService) {
        this.auditService = auditService;
    }

    @GetMapping
    public ApiResult<Map<String, Object>> list(@RequestParam(defaultValue = "1") long current,
                                               @RequestParam(defaultValue = "30") long size,
                                               @RequestParam(required = false) String action,
                                               @RequestParam(required = false) String keyword,
                                               @RequestParam(required = false) String userId) {
        long pageNo = Math.max(1, current);
        long pageSize = Math.max(1, Math.min(100, size));
        var p = auditService.pageQuery(pageNo, pageSize, action, keyword, userId);
        return ApiResult.ok(Map.of("records", p.getRecords(), "total", p.getTotal(), "current", p.getCurrent(), "size", p.getSize()));
    }

    @GetMapping("/actions")
    public ApiResult<java.util.List<java.util.Map<String, Object>>> actions() {
        return ApiResult.ok(auditService.topActions());
    }
}
