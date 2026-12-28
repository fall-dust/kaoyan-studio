package com.kaoyan.studio.modules.bank;

import com.kaoyan.studio.common.ApiResult;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 字典接口（V41）：
 * - /api/dict/catalog 对所有登录用户返回「我的科目」与固定四种题型。
 * - 我的科目 CRUD 对本人开放；删除在后端事务内复核本人引用。
 * - 不再存在平台科目专属 CRUD、题型动态写入或科目提案接口。
 */
@RestController
@RequestMapping("/api/dict")
public class DictController {
    private final SubjectDictService dictService;

    public DictController(SubjectDictService dictService) {
        this.dictService = dictService;
    }

    @GetMapping("/catalog")
    public ApiResult<Map<String, Object>> catalog() {
        return ApiResult.ok(dictService.catalog());
    }

    @GetMapping("/my-subjects/manage")
    public ApiResult<List<Map<String, Object>>> mySubjectsManage() {
        return ApiResult.ok(dictService.manageList());
    }

    @PostMapping("/my-subjects")
    public ApiResult<Map<String, Object>> createMySubject(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(dictService.createSubject(body));
    }

    @PutMapping("/my-subjects/{code}")
    public ApiResult<Map<String, Object>> updateMySubject(@PathVariable String code, @RequestBody Map<String, Object> body) {
        return ApiResult.ok(dictService.updateSubject(code, body));
    }

    @DeleteMapping("/my-subjects/{code}")
    public ApiResult<Map<String, Object>> deleteMySubject(@PathVariable String code) {
        return ApiResult.ok(dictService.deleteSubject(code));
    }
}
