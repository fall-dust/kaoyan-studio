package com.kaoyan.studio.modules.subsystem;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.audit.AuditService;
import com.kaoyan.studio.modules.subsystem.entity.MenuNode;
import com.kaoyan.studio.modules.subsystem.entity.Subsystem;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
public class SubsystemController {
    private final SubsystemService service;
    private final AuditService auditService;

    public SubsystemController(SubsystemService service, AuditService auditService) {
        this.service = service;
        this.auditService = auditService;
    }

    @GetMapping({"/api/subsystems", "/api/subjects"})
    public ApiResult<List<Subsystem>> list() {
        return ApiResult.ok(service.listVisible(CurrentUser.uidOrNull()));
    }

    @GetMapping("/api/subsystems/all")
    @PreAuthorize("hasAuthority('system:admin')")
    public ApiResult<List<Subsystem>> all() {
        return ApiResult.ok(service.listAllAdmin());
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/api/subsystems")
    public ApiResult<Subsystem> create(@RequestBody Subsystem body) {
        Subsystem s = service.createSpace(body);
        auditService.record("subsystem.create", "subsystem", String.valueOf(s.getId()), Map.of("name", s.getName()));
        return ApiResult.ok(s);
    }

    @PreAuthorize("isAuthenticated()")
    @PutMapping("/api/subsystems/{id}")
    public ApiResult<Subsystem> update(@PathVariable Long id, @RequestBody Subsystem body) {
        Subsystem s = service.updateSpace(id, body);
        auditService.record("subsystem.update", "subsystem", String.valueOf(id), Map.of("name", String.valueOf(s.getName())));
        return ApiResult.ok(s);
    }

    @PostMapping("/api/subsystems/reorder")
    @PreAuthorize("hasAuthority('system:admin')")
    public ApiResult<Void> reorder(@RequestBody Map<String, List<Long>> body) {
        List<Long> ids = body.get("ids");
        if (ids != null) {
            int i = 0;
            for (Long sid : ids) {
                Subsystem s = new Subsystem();
                s.setId(sid);
                // 与新建时 max_sort+10 的步长保持一致，留出后续插入空间
                s.setSortOrder(i++ * 10);
                service.updateById(s);
            }
        }
        return ApiResult.ok();
    }

    @PreAuthorize("isAuthenticated()")
    @PutMapping("/api/subsystems/{id}/hide")
    public ApiResult<Void> setHidden(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        Object h = body != null ? body.get("hidden") : null;
        boolean hidden = h instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(h));
        service.setSpaceHidden(id, hidden);
        return ApiResult.ok();
    }

    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/api/subsystems/{id}")
    public ApiResult<Void> delete(@PathVariable Long id) {
        service.deleteSpace(id);
        auditService.record("subsystem.delete", "subsystem", String.valueOf(id), null);
        return ApiResult.ok();
    }

    @GetMapping("/api/menus")
    public ApiResult<Object> menus(@RequestParam(required = false) Long subsystemId,
                                   @RequestParam(defaultValue = "false") boolean includeHidden) {
        return ApiResult.ok(service.menuTree(subsystemId, includeHidden));
    }

    @GetMapping("/api/menus/flat")
    public ApiResult<List<MenuNode>> flatMenus(@RequestParam(required = false) Long subsystemId) {
        com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<MenuNode> q =
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<>();
        if (subsystemId != null) q.eq(MenuNode::getSubsystemId, subsystemId);
        q.orderByAsc(MenuNode::getSortOrder, MenuNode::getId);
        return ApiResult.ok(service.menuMapperList(q));
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/api/menus")
    public ApiResult<MenuNode> saveMenu(@RequestBody MenuNode body) {
        MenuNode saved = service.saveMenuNode(body);
        auditService.record("menu.save", "menu", String.valueOf(saved.getId()), Map.of("title", saved.getTitle(), "scopeType", saved.getScopeType() == null ? "SYSTEM" : saved.getScopeType()));
        return ApiResult.ok(saved);
    }

    @PreAuthorize("isAuthenticated()")
    @PutMapping("/api/menus")
    public ApiResult<MenuNode> updateMenu(@RequestBody MenuNode body) {
        return ApiResult.ok(service.saveMenuNode(body));
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/api/menus/reorder")
    public ApiResult<Void> reorderMenu(@RequestBody Map<String, Object> body) {
        if (body.get("items") instanceof List<?> rawList) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> items = (List<Map<String, Object>>) rawList;
            service.moveMenuItems(items);
            return ApiResult.ok();
        }
        Long subId = Long.valueOf(String.valueOf(body.get("subsystemId")));
        @SuppressWarnings("unchecked")
        List<Object> rawIds = (List<Object>) body.get("ids");
        service.reorderMenus(subId, rawIds.stream().map(o -> Long.valueOf(String.valueOf(o))).toList());
        return ApiResult.ok();
    }

    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/api/menus/{id}")
    public ApiResult<Void> deleteMenu(@PathVariable Long id) {
        service.deleteMenuNode(id);
        auditService.record("menu.delete", "menu", String.valueOf(id), null);
        return ApiResult.ok();
    }
}
