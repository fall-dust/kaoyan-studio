package com.kaoyan.studio.modules.study;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.modules.bank.BankController.UndoListHelper;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

@RestController
public class StudySessionController {
    private final StudySessionService sessionService;

    public StudySessionController(StudySessionService sessionService) {
        this.sessionService = sessionService;
    }

    @GetMapping("/api/views/{viewId}/study-sessions")
    public ApiResult<Map<String, Object>> listByView(@PathVariable Long viewId) {
        return ApiResult.ok(sessionService.listByView(viewId));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/study-sessions")
    public ApiResult<Map<String, Object>> start(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(sessionService.start(body));
    }

    @GetMapping("/api/study-sessions/{id}")
    public ApiResult<Map<String, Object>> detail(@PathVariable long id) {
        return ApiResult.ok(sessionService.detail(id));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PutMapping("/api/study-sessions/{id}/answers")
    public ApiResult<Map<String, Object>> saveAnswers(@PathVariable long id, @RequestBody Map<String, Object> body) {
        List<Map<String, Object>> list = body.get("answers") instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
        return ApiResult.ok(sessionService.saveAnswers(id, list));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/study-sessions/{id}/grade")
    public ApiResult<Map<String, Object>> grade(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResult.ok(sessionService.grade(id, body));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PutMapping("/api/study-sessions/{id}/items/{questionId}/note")
    public ApiResult<Map<String, Object>> updateNote(@PathVariable long id, @PathVariable long questionId, @RequestBody Map<String, Object> body) {
        String noteMd = body.get("noteMd") != null ? String.valueOf(body.get("noteMd")) : "";
        return ApiResult.ok(sessionService.updateItemNote(id, questionId, noteMd));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/study-sessions/{id}/seal")
    public ApiResult<Map<String, Object>> seal(@PathVariable long id) {
        return ApiResult.ok(sessionService.seal(id));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/study-sessions/{id}/reopen")
    public ApiResult<Map<String, Object>> reopen(@PathVariable long id) {
        return ApiResult.ok(sessionService.reopen(id));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/study-sessions/{id}/export-pdf")
    public ApiResult<Map<String, Object>> exportPdf(@PathVariable long id) {
        return ApiResult.ok(Map.of("url", sessionService.exportPdf(id)));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @DeleteMapping("/api/study-sessions/{id}")
    public ApiResult<Void> delete(@PathVariable long id, @RequestParam(defaultValue = "false") boolean force) {
        sessionService.deleteSession(id, force);
        return ApiResult.ok();
    }
}
