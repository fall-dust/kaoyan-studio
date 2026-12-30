package com.kaoyan.studio.modules.note;

import com.kaoyan.studio.common.ApiResult;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 笔记接口（/api/note）：个人级、必关联题目、不属于任何空间。
 * 没有 scope / space / 文件夹 / 笔记标签参数；一篇笔记可关联多道题。
 */
@RestController
@RequestMapping("/api/note")
@PreAuthorize("hasAuthority('study:self')")
public class NoteController {
    private final NoteService note;

    public NoteController(NoteService note) { this.note = note; }

    @GetMapping("/overview")
    public ApiResult<?> overview() { return ApiResult.ok(note.overview()); }

    @GetMapping("/list")
    public ApiResult<?> list(@RequestParam Map<String, Object> query) { return ApiResult.ok(note.list(query)); }

    @GetMapping("/{id}")
    public ApiResult<?> detail(@PathVariable long id) { return ApiResult.ok(note.detail(id)); }

    @PostMapping
    public ApiResult<?> save(@RequestBody Map<String, Object> body) { return ApiResult.ok(note.save(body)); }

    @DeleteMapping("/{id}")
    public ApiResult<?> delete(@PathVariable long id) { return ApiResult.ok(note.delete(id)); }

    @GetMapping("/by-question/{questionId}")
    public ApiResult<?> byQuestion(@PathVariable long questionId) { return ApiResult.ok(note.byQuestion(questionId)); }
}