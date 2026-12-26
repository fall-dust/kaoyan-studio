package com.kaoyan.studio.modules.study;

import com.kaoyan.studio.common.ApiResult;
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
    private final JdbcTemplate jdbc;
    private final String reportDir;
    private final String reportEngDir;

    public StudyController(StudyService studyService, JdbcTemplate jdbc,
                           @org.springframework.beans.factory.annotation.Value("${kaoyan.report-dir}") String reportDir,
                           @org.springframework.beans.factory.annotation.Value("${kaoyan.report-eng-dir}") String reportEngDir) {
        this.studyService = studyService;
        this.jdbc = jdbc;
        this.reportDir = reportDir;
        this.reportEngDir = reportEngDir;
    }

    @PostMapping("/api/study/grade")
    public ApiResult<Map<String, Object>> grade(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(studyService.gradeFirst(body));
    }

    @PostMapping("/api/study/manual-score")
    public ApiResult<Map<String, Object>> manualScore(@RequestBody Map<String, Object> body) {
        Map<String, Object> copy = new java.util.HashMap<>(body);
        copy.put("manualScore", body.get("score") != null ? body.get("score") : body.get("manualScore"));
        copy.put("overwrite", true);
        return ApiResult.ok(studyService.gradeFirst(copy));
    }

    @PostMapping("/api/drill/submit")
    public ApiResult<Map<String, Object>> drillSubmit(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(studyService.submitDrill(body));
    }

    @PostMapping("/api/drill/skip")
    public ApiResult<Map<String, Object>> drillSkip(@RequestBody Map<String, Object> body) {
        Map<String, Object> copy = new java.util.HashMap<>(body);
        copy.put("skip", true);
        return ApiResult.ok(studyService.submitDrill(copy));
    }

    @PostMapping("/api/drill/reset-state")
    public ApiResult<Void> resetState(@RequestBody Map<String, Object> body) {
        studyService.resetDrillState(Long.parseLong(String.valueOf(body.get("questionId"))), (String) body.get("viewKey"));
        return ApiResult.ok();
    }

    @PostMapping("/api/drill/reset-view")
    public ApiResult<Void> resetView(@RequestBody Map<String, Object> body) {
        studyService.resetViewDrill(Long.parseLong(String.valueOf(body.get("viewId"))), String.valueOf(body.getOrDefault("scope", "all")));
        return ApiResult.ok();
    }

    @PostMapping("/api/drill/progress")
    public ApiResult<Void> saveProgress(@RequestBody Map<String, Object> body) {
        studyService.saveProgress(Long.parseLong(String.valueOf(body.get("viewId"))), body);
        return ApiResult.ok();
    }

    @GetMapping("/api/drill/progress/{viewId}")
    public ApiResult<List<Map<String, Object>>> progress(@PathVariable Long viewId) {
        return ApiResult.ok(studyService.progressOf(viewId));
    }

    @GetMapping("/api/drill/attempts")
    public ApiResult<List<Map<String, Object>>> attempts(@RequestParam Long questionId) {
        return ApiResult.ok(jdbc.queryForList("SELECT id, verdict, score, content_md, images_json, ai_review_json, created_at FROM studio_practice_attempt WHERE uid=? AND question_id=? ORDER BY id DESC LIMIT 30",
                com.kaoyan.studio.common.CurrentUser.uid(), questionId));
    }

    @PostMapping("/api/study/time")
    public ApiResult<Void> logTime(@RequestBody Map<String, Object> body) {
        long qid = body.get("questionId") != null ? Long.parseLong(String.valueOf(body.get("questionId"))) : 0;
        studyService.logTime(qid, Integer.parseInt(String.valueOf(body.getOrDefault("seconds", 0))));
        return ApiResult.ok();
    }

    @PostMapping("/api/reports/generate")
    public ApiResult<Map<String, Object>> generateReport(@RequestBody Map<String, Object> body) {
        String url = studyService.generateReport(body);
        return ApiResult.ok(Map.of("url", url));
    }

    @GetMapping("/api/reports")
    public ApiResult<List<Map<String, Object>>> reports() {
        return ApiResult.ok(studyService.reports());
    }

    @GetMapping("/api/reports/{id}/download")
    public ResponseEntity<Resource> download(@PathVariable Long id) throws Exception {
        Map<String, Object> r = studyService.reportFile(id);
        String rel = String.valueOf(r.get("rel_path"));
        File file = new File(rel.startsWith("考研英语") ? new File(reportDir) : new File(reportDir), rel);
        if (rel.startsWith("考研英语") && !file.exists()) file = new File(reportEngDir, rel.replace("考研英语/", ""));
        if (!file.exists()) return ResponseEntity.notFound().build();
        String encoded = URLEncoder.encode(file.getName(), StandardCharsets.UTF_8).replace("+", "%20");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename*=UTF-8''" + encoded)
                .contentType(MediaType.APPLICATION_PDF)
                .body(new FileSystemResource(file));
    }
}

