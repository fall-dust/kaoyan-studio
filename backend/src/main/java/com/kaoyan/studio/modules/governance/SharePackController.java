package com.kaoyan.studio.modules.governance;

import com.kaoyan.studio.common.ApiResult;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** 统一共享包接口：市场发现、包详情、发布共享包、复制引入与撤回。 */
@RestController
@RequestMapping("/api/share-packs")
@PreAuthorize("isAuthenticated()")
public class SharePackController {
    private final SharePackService service;

    public SharePackController(SharePackService service) {
        this.service = service;
    }

    @GetMapping("/market")
    public ApiResult<Map<String, Object>> market(@RequestParam(required = false) String keyword,
                                                 @RequestParam(required = false) String subjectName,
                                                 @RequestParam(required = false) String label,
                                                 @RequestParam(defaultValue = "false") boolean hideImported,
                                                 @RequestParam(defaultValue = "latest") String sortBy,
                                                 @RequestParam(defaultValue = "1") int page,
                                                 @RequestParam(defaultValue = "24") int size) {
        return ApiResult.ok(service.market(keyword, subjectName, label, hideImported, sortBy, page, size));
    }

    @GetMapping("/market-facets")
    public ApiResult<Map<String, Object>> marketFacets() {
        return ApiResult.ok(service.marketFacets());
    }

    @GetMapping("/mine")
    public ApiResult<List<Map<String, Object>>> mine() {
        return ApiResult.ok(service.mine());
    }

    @GetMapping("/selectable-questions")
    public ApiResult<List<Map<String, Object>>> selectableQuestions(@RequestParam(required = false) Long bankId,
                                                                   @RequestParam(required = false) String keyword,
                                                                   @RequestParam(required = false) String subject) {
        return ApiResult.ok(service.selectableQuestions(bankId, keyword, subject));
    }

    @GetMapping("/{packUid}")
    public ApiResult<Map<String, Object>> detail(@PathVariable String packUid) {
        return ApiResult.ok(service.detail(packUid));
    }

    @PostMapping
    public ApiResult<Map<String, Object>> publish(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(service.publish(body));
    }

    @PostMapping("/{packUid}/import")
    public ApiResult<Map<String, Object>> importPack(@PathVariable String packUid, @RequestBody Map<String, Object> body) {
        return ApiResult.ok(service.importPack(packUid, body));
    }

    @PostMapping("/{packUid}/import-preview")
    public ApiResult<Map<String, Object>> importPreview(@PathVariable String packUid, @RequestBody Map<String, Object> body) {
        return ApiResult.ok(service.previewImport(packUid, body));
    }

    @PostMapping("/{packUid}/withdraw")
    public ApiResult<Map<String, Object>> withdraw(@PathVariable String packUid) {
        return ApiResult.ok(service.withdraw(packUid));
    }
}
