package com.kaoyan.studio.modules.paper;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.modules.bank.BankController.UndoListHelper;
import com.kaoyan.studio.modules.paper.entity.ViewDef;
import com.kaoyan.studio.modules.paper.entity.ViewGroup;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

@RestController
public class ViewController {
    private final ViewService viewService;

    public ViewController(ViewService viewService) {
        this.viewService = viewService;
    }

    @PreAuthorize("hasAnyAuthority('content:read','study:self','library:own')")
    @GetMapping("/api/views")
    public ApiResult<List<Map<String, Object>>> list(@RequestParam(required = false) Long subsystemId) {
        return ApiResult.ok(viewService.listViewsRich(subsystemId));
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PostMapping("/api/views")
    public ApiResult<ViewDef> create(@RequestBody ViewDef body) {
        return ApiResult.ok(viewService.saveView(body));
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PutMapping("/api/views/{id}")
    public ApiResult<ViewDef> update(@PathVariable Long id, @RequestBody ViewDef body) {
        body.setId(id);
        return ApiResult.ok(viewService.saveView(body));
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PostMapping("/api/views/{id}/copy")
    public ApiResult<ViewDef> copy(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body) {
        String name = body != null && body.get("name") != null ? String.valueOf(body.get("name")) : null;
        return ApiResult.ok(viewService.copyView(id, name));
    }

    @PreAuthorize("hasAnyAuthority('content:read','study:self','library:own')")
    @GetMapping("/api/view-groups")
    public ApiResult<List<ViewGroup>> viewGroups() {
        return ApiResult.ok(viewService.listViewGroups());
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PostMapping("/api/view-groups")
    public ApiResult<ViewGroup> createViewGroup(@RequestBody ViewGroup body) {
        return ApiResult.ok(viewService.saveViewGroup(body));
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PutMapping("/api/view-groups/{id}")
    public ApiResult<ViewGroup> updateViewGroup(@PathVariable Long id, @RequestBody ViewGroup body) {
        body.setId(id);
        return ApiResult.ok(viewService.saveViewGroup(body));
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PostMapping("/api/views/reorder-structure")
    public ApiResult<Void> reorderViewStructure(@RequestBody Map<String, Object> body) {
        List<Map<String, Object>> groups = body.get("groups") instanceof List<?> gl ? (List<Map<String, Object>>) gl : List.of();
        List<Map<String, Object>> views = body.get("views") instanceof List<?> vl ? (List<Map<String, Object>>) vl : List.of();
        viewService.reorderViewStructure(groups, views);
        return ApiResult.ok();
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PostMapping("/api/views/reorder")
    public ApiResult<Void> reorderViews(@RequestBody Map<String, Object> body) {
        viewService.reorderViews(UndoListHelper.longs(body.get("ids")));
        return ApiResult.ok();
    }

    @PreAuthorize("hasAnyAuthority('content:read','study:self')")
    @GetMapping("/api/views/{id}/items")
    public ApiResult<List<Map<String, Object>>> items(@PathVariable Long id) {
        return ApiResult.ok(viewService.listItems(id));
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PostMapping("/api/views/{id}/items/add")
    public ApiResult<Map<String, Object>> addItems(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        Long srcBank = body.get("sourceBankId") != null ? Long.valueOf(String.valueOf(body.get("sourceBankId"))) : null;
        return ApiResult.ok(viewService.addItems(id, UndoListHelper.longs(body.get("questionIds")), srcBank));
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PostMapping("/api/views/{id}/items/import-banks")
    public ApiResult<Map<String, Object>> importBanks(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        return ApiResult.ok(viewService.importBanks(id, UndoListHelper.longs(body.get("bankIds"))));
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PostMapping("/api/views/{id}/items/remove")
    public ApiResult<Map<String, Object>> removeItems(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        int n = viewService.removeItems(id, UndoListHelper.longs(body.get("questionIds")));
        return ApiResult.ok(Map.of("removed", n));
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PutMapping("/api/views/{id}/items/{questionId}")
    public ApiResult<Void> updateItemMeta(@PathVariable Long id, @PathVariable Long questionId, @RequestBody Map<String, Object> body) {
        String itemNo = body.get("itemNo") != null ? String.valueOf(body.get("itemNo")) : null;
        BigDecimal maxScore = body.get("maxScoreOverride") != null && !String.valueOf(body.get("maxScoreOverride")).isBlank()
                ? new BigDecimal(String.valueOf(body.get("maxScoreOverride"))) : null;
        viewService.updateItemMeta(id, questionId, itemNo, maxScore);
        return ApiResult.ok();
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PostMapping("/api/views/{id}/items/reorder")
    public ApiResult<Void> reorderItems(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        viewService.reorderViewItems(id, UndoListHelper.longs(body.get("questionIds")));
        return ApiResult.ok();
    }

    @PreAuthorize("hasAnyAuthority('content:read','study:self')")
    @GetMapping("/api/views/{id}/source-banks")
    public ApiResult<List<Map<String, Object>>> sourceBanks(@PathVariable Long id) {
        return ApiResult.ok(viewService.sourceBanks(id));
    }

    @PreAuthorize("hasAnyAuthority('content:read','study:self')")
    @GetMapping("/api/views/{id}/sync-candidates")
    public ApiResult<Map<String, Object>> syncCandidates(@PathVariable Long id, @RequestParam(required = false) List<Long> bankIds) {
        return ApiResult.ok(viewService.syncCandidates(id, bankIds));
    }

    // ---------- 兼容旧挂载端点（语义已统一为「导入题目快照进视图题单」） ----------

    @PreAuthorize("hasAnyAuthority('content:read','study:self')")
    @GetMapping("/api/views/{id}/mounts")
    public ApiResult<Map<String, Object>> mounts(@PathVariable Long id) {
        return ApiResult.ok(viewService.mountsOf(id));
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PostMapping({"/api/views/{id}/mounts", "/api/views/{id}/mount"})
    public ApiResult<Map<String, Object>> mountCompat(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        int added = 0;
        if (body.get("bankIds") != null) added += ((Number) viewService.importBanks(id, UndoListHelper.longs(body.get("bankIds"))).get("added")).intValue();
        if (body.get("questionIds") != null) added += ((Number) viewService.addItems(id, UndoListHelper.longs(body.get("questionIds")), null).get("added")).intValue();
        return ApiResult.ok(Map.of("added", added));
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PostMapping("/api/views/{id}/unmount")
    public ApiResult<Void> unmountCompat(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        viewService.removeItems(id, UndoListHelper.longs(body.get("questionIds")));
        return ApiResult.ok();
    }

    @PreAuthorize("hasAnyAuthority('content:read','study:self')")
    @GetMapping("/api/views/{id}/questions")
    public ApiResult<List<Map<String, Object>>> viewQuestions(@PathVariable Long id) {
        return ApiResult.ok(viewService.viewQuestions(id));
    }

    @PreAuthorize("hasAnyAuthority('content:read','study:self')")
    @GetMapping("/api/views/by-key/{viewKey}/questions")
    public ApiResult<List<Map<String, Object>>> viewQuestionsByKey(@PathVariable String viewKey) {
        Long vid = viewService.getByIdOrKey(null, viewKey).getId();
        return ApiResult.ok(viewService.viewQuestions(vid));
    }
}
