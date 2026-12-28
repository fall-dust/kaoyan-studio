package com.kaoyan.studio.modules.governance;

import com.kaoyan.studio.common.ApiResult;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 字段治理规则查询接口；只提供运行时契约，不提供任何跨用户导出或共享动作。 */
@RestController
@RequestMapping("/api/governance")
@PreAuthorize("isAuthenticated()")
public class AttributeGovernanceController {
    private final AttributeGovernanceService service;

    public AttributeGovernanceController(AttributeGovernanceService service) {
        this.service = service;
    }

    @GetMapping("/attributes")
    public ApiResult<Map<String, Object>> attributes() {
        return ApiResult.ok(service.contract());
    }
}
