package com.kaoyan.studio.modules.undo;

import com.kaoyan.studio.common.ApiResult;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/undo")
public class UndoController {
    private final UndoService undoService;

    public UndoController(UndoService undoService) {
        this.undoService = undoService;
    }

    @PostMapping("/preview")
    public ApiResult<Map<String, Object>> preview(@RequestBody Map<String, Object> body) {
        String actionType = String.valueOf(body.get("actionType"));
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = body.get("payload") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.of();
        return ApiResult.ok(undoService.preview(actionType, payload));
    }

    @PostMapping("/execute-direct")
    public ApiResult<Map<String, Object>> executeDirect(@RequestBody Map<String, Object> body) {
        String actionType = String.valueOf(body.get("actionType"));
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = body.get("payload") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.of();
        return ApiResult.ok(undoService.executeDirect(actionType, payload));
    }

    @PostMapping("/execute")
    public ApiResult<Map<String, Object>> execute(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(undoService.execute(String.valueOf(body.get("batchCode"))));
    }

    @PostMapping("/{batchCode}")
    public ApiResult<Map<String, Object>> undo(@PathVariable String batchCode) {
        return ApiResult.ok(undoService.undo(batchCode));
    }

    @GetMapping("/active")
    public ApiResult<List<Map<String, Object>>> active() {
        return ApiResult.ok(undoService.activeBatches());
    }

    @PostMapping("/dismiss/{batchCode}")
    public ApiResult<Void> dismiss(@PathVariable String batchCode) {
        undoService.dismiss(batchCode);
        return ApiResult.ok();
    }
}
