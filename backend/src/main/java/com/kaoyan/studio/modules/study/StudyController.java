package com.kaoyan.studio.modules.study;

import com.kaoyan.studio.common.ApiResult;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.io.File;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

@RestController
public class StudyController {
    private final StudyService studyService;
    private final DrillRoundService drillRoundService;
    private final JdbcTemplate jdbc;
    private final String reportDir;
    private final String reportEngDir;

    public StudyController(StudyService studyService, DrillRoundService drillRoundService, JdbcTemplate jdbc,
                           @org.springframework.beans.factory.annotation.Value("${kaoyan.report-dir}") String reportDir,
                           @org.springframework.beans.factory.annotation.Value("${kaoyan.report-eng-dir}") String reportEngDir) {
        this.studyService = studyService;
        this.drillRoundService = drillRoundService;
        this.jdbc = jdbc;
        this.reportDir = reportDir;
        this.reportEngDir = reportEngDir;
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/study/grade")
    public ApiResult<Map<String, Object>> grade(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(studyService.gradeFirst(body));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/study/manual-score")
    public ApiResult<Map<String, Object>> manualScore(@RequestBody Map<String, Object> body) {
        Map<String, Object> copy = new java.util.HashMap<>(body);
        copy.put("manualScore", body.get("score") != null ? body.get("score") : body.get("manualScore"));
        copy.put("overwrite", true);
        return ApiResult.ok(studyService.gradeFirst(copy));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/drill/submit")
    public ApiResult<Map<String, Object>> drillSubmit(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(drillRoundService.submitLegacy(body, false));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/drill/skip")
    public ApiResult<Map<String, Object>> drillSkip(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(drillRoundService.submitLegacy(body, true));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/drill/reset-state")
    public ApiResult<Map<String, Object>> resetState(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(drillRoundService.resetLatestProjection(Long.parseLong(String.valueOf(body.get("questionId")))));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @GetMapping("/api/drill/attempts")
    public ApiResult<List<Map<String, Object>>> attempts(@RequestParam Long questionId) {
        return ApiResult.ok(drillRoundService.attemptsOf(questionId));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/study/time")
    public ApiResult<Void> logTime(@RequestBody Map<String, Object> body) {
        long qid = body.get("questionId") != null ? Long.parseLong(String.valueOf(body.get("questionId"))) : 0;
        studyService.logTime(qid, Integer.parseInt(String.valueOf(body.getOrDefault("seconds", 0))));
        return ApiResult.ok();
    }

    @PostMapping("/api/study/import-report-records")
    @org.springframework.security.access.prepost.PreAuthorize("hasAuthority('content:write') or hasAuthority('system:admin')")
    public ApiResult<Map<String, Object>> importReportRecords(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(studyService.importReportRecords(body));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @PostMapping("/api/reports/generate")
    public ApiResult<Map<String, Object>> generateReport(@RequestBody Map<String, Object> body) {
        String url = studyService.generateReport(body);
        return ApiResult.ok(Map.of("url", url));
    }

    @PreAuthorize("hasAuthority('study:self')")
    @GetMapping("/api/reports")
    public ApiResult<List<Map<String, Object>>> reports() {
        return ApiResult.ok(studyService.reports());
    }

    @PreAuthorize("hasAuthority('study:self')")
    @GetMapping("/api/reports/{id}/download")
    public ResponseEntity<Resource> download(@PathVariable Long id) throws Exception {
        Map<String, Object> r = studyService.reportFile(id);
        String rel = String.valueOf(r.get("rel_path"));
        File file = new File(reportDir, rel);
        if (!file.getCanonicalPath().startsWith(new File(reportDir).getCanonicalPath())) return ResponseEntity.status(403).build();
        if (!file.exists() && rel.startsWith("考研英语")) file = new File(reportEngDir, rel.replace("考研英语/", ""));
        if (!file.exists()) return ResponseEntity.notFound().build();
        String encoded = URLEncoder.encode(file.getName(), StandardCharsets.UTF_8).replace("+", "%20");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename*=UTF-8''" + encoded)
                .contentType(MediaType.APPLICATION_PDF)
                .body(new FileSystemResource(file));
    }
}

