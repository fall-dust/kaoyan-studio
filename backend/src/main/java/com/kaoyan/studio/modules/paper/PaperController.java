package com.kaoyan.studio.modules.paper;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.modules.bank.BankController;
import com.kaoyan.studio.modules.paper.entity.Paper;
import com.kaoyan.studio.modules.paper.entity.ViewDef;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
public class PaperController {
    private final PaperService paperService;
    private final ViewService viewService;

    public PaperController(PaperService paperService, ViewService viewService) {
        this.paperService = paperService;
        this.viewService = viewService;
    }

    @GetMapping("/api/papers")
    public ApiResult<List<Map<String, Object>>> papers() {
        return ApiResult.ok(paperService.listPapers());
    }

    @PostMapping("/api/papers")
    public ApiResult<Paper> create(@RequestBody Paper body) {
        body.setId(null);
        return ApiResult.ok(paperService.savePaper(body));
    }

    @PutMapping("/api/papers/{id}")
    public ApiResult<Paper> update(@PathVariable Long id, @RequestBody Paper body) {
        body.setId(id);
        return ApiResult.ok(paperService.savePaper(body));
    }

    @GetMapping("/api/views")
    public ApiResult<List<Map<String, Object>>> views(@RequestParam(required = false) Long subsystemId) {
        return ApiResult.ok(viewService.listViewsRich(subsystemId));
    }

    @PostMapping("/api/views")
    public ApiResult<ViewDef> createView(@RequestBody ViewDef body) {
        body.setId(null);
        return ApiResult.ok(viewService.saveView(body));
    }

    @PutMapping("/api/views/{id}")
    public ApiResult<ViewDef> updateView(@PathVariable Long id, @RequestBody ViewDef body) {
        body.setId(id);
        return ApiResult.ok(viewService.saveView(body));
    }

    @GetMapping("/api/views/{id}/mounts")
    public ApiResult<Map<String, Object>> mounts(@PathVariable Long id) {
        return ApiResult.ok(viewService.mountsOf(id));
    }

    @PostMapping("/api/views/{id}/mounts")
    public ApiResult<Void> mount(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        if (body.containsKey("bankIds")) viewService.mountBanks(id, BankController.UndoListHelper.longs(body.get("bankIds")));
        if (body.containsKey("questionIds")) viewService.mountQuestions(id, BankController.UndoListHelper.longs(body.get("questionIds")));
        return ApiResult.ok();
    }

    @GetMapping("/api/views/{id}/questions")
    public ApiResult<List<Map<String, Object>>> viewQuestions(@PathVariable Long id) {
        return ApiResult.ok(viewService.viewQuestions(id));
    }

    @GetMapping("/api/views/by-key/{viewKey}/questions")
    public ApiResult<List<Map<String, Object>>> byKeyQuestions(@PathVariable String viewKey) {
        Long vid = viewService.getByIdOrKey(null, viewKey).getId();
        return ApiResult.ok(viewService.viewQuestions(vid));
    }
}
