package com.kaoyan.studio.modules.paper;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.modules.bank.BankController;
import com.kaoyan.studio.modules.paper.entity.Paper;
import com.kaoyan.studio.modules.paper.entity.ViewDef;
import com.kaoyan.studio.security.OwnershipGuard;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.access.prepost.PreAuthorize;

import java.util.List;
import java.util.Map;

@RestController
public class PaperController {
    private final com.kaoyan.studio.modules.undo.UndoService undoService;
    private final PaperService paperService;
    private final ViewService viewService;
    private final OwnershipGuard guard;

    public PaperController(PaperService paperService, ViewService viewService,
                           com.kaoyan.studio.modules.undo.UndoService undoService, OwnershipGuard guard) {
        this.paperService = paperService;
        this.viewService = viewService;
        this.undoService = undoService;
        this.guard = guard;
    }

    @PreAuthorize("hasAnyAuthority('content:read','study:self')")
    @GetMapping("/api/papers")
    public ApiResult<List<Map<String, Object>>> papers() {
        return ApiResult.ok(paperService.listPapers());
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PostMapping("/api/papers")
    public ApiResult<Paper> create(@RequestBody Paper body) {
        body.setId(null);
        return ApiResult.ok(paperService.savePaper(body));
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PutMapping("/api/papers/{id}")
    public ApiResult<Paper> update(@PathVariable Long id, @RequestBody Paper body) {
        guard.assertPaperWritable(id);
        body.setId(id);
        return ApiResult.ok(paperService.savePaper(body));
    }

    @DeleteMapping("/api/papers/{id}")
    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    public ApiResult<Map<String, Object>> deletePaper(@PathVariable Long id) {
        return ApiResult.ok(undoService.executeDirect("PAPER_DELETE", Map.of("paperId", id)));
    }

    @PreAuthorize("hasAnyAuthority('content:read','study:self')")
    @GetMapping("/api/views")
    public ApiResult<List<Map<String, Object>>> views(@RequestParam(required = false) Long subsystemId) {
        return ApiResult.ok(viewService.listViewsRich(subsystemId));
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PostMapping("/api/views")
    public ApiResult<ViewDef> createView(@RequestBody ViewDef body) {
        body.setId(null);
        return ApiResult.ok(viewService.saveView(body));
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PutMapping("/api/views/{id}")
    public ApiResult<ViewDef> updateView(@PathVariable Long id, @RequestBody ViewDef body) {
        guard.assertViewWritable(id);
        body.setId(id);
        return ApiResult.ok(viewService.saveView(body));
    }

    @PreAuthorize("hasAnyAuthority('content:read','study:self')")
    @GetMapping("/api/views/{id}/mounts")
    public ApiResult<Map<String, Object>> mounts(@PathVariable Long id) {
        return ApiResult.ok(viewService.mountsOf(id));
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PostMapping("/api/views/{id}/mounts")
    public ApiResult<Void> mount(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        if (body.containsKey("bankIds")) viewService.mountBanks(id, BankController.UndoListHelper.longs(body.get("bankIds")));
        if (body.containsKey("questionIds")) viewService.mountQuestions(id, BankController.UndoListHelper.longs(body.get("questionIds")));
        return ApiResult.ok();
    }

    @PreAuthorize("hasAnyAuthority('content:read','study:self')")
    @GetMapping("/api/views/{id}/questions")
    public ApiResult<List<Map<String, Object>>> viewQuestions(@PathVariable Long id) {
        return ApiResult.ok(viewService.viewQuestions(id));
    }

    @PreAuthorize("hasAnyAuthority('content:read','study:self')")
    @GetMapping("/api/views/by-key/{viewKey}/questions")
    public ApiResult<List<Map<String, Object>>> byKeyQuestions(@PathVariable String viewKey) {
        Long vid = viewService.getByIdOrKey(null, viewKey).getId();
        guard.assertViewReadable(vid);
        return ApiResult.ok(viewService.viewQuestions(vid));
    }
}
