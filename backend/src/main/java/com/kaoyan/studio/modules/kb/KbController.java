package com.kaoyan.studio.modules.kb;

import com.kaoyan.studio.common.ApiResult;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;

/**
 * 知识库接口（/api/kb）：文档 CRUD 与上传、分块预览、检索、来源与同步任务。
 * 权限口径：浏览检索 kb:read；本人文档增改删 kb:write；业务索引重建 kb:sync。
 * 行级视野由 KbService 强制（他人私有文档 403 / 不命中），与 HTTP 鉴权同构。
 */
@RestController
@RequestMapping("/api/kb")
@PreAuthorize("hasAuthority('kb:read')")
public class KbController {

    private final KbService kbService;
    private final KbSearchService searchService;
    private final KbIndexService indexService;
    private final KbFolderService folderService;
    private final KbShareService shareService;

    public KbController(KbService kbService, KbSearchService searchService, KbIndexService indexService,
                        KbFolderService folderService, KbShareService shareService) {
        this.kbService = kbService;
        this.searchService = searchService;
        this.indexService = indexService;
        this.folderService = folderService;
        this.shareService = shareService;
    }

    // ==================== 多用户协同：共享授权与公开审核（V93） ====================

    @GetMapping("/share/options")
    public ApiResult<?> shareOptions() {
        return ApiResult.ok(shareService.options());
    }

    @GetMapping("/docs/{id}/shares")
    @PreAuthorize("hasAuthority('kb:write')")
    public ApiResult<?> listShares(@PathVariable long id) {
        return ApiResult.ok(Map.of("items", shareService.listShares(id)));
    }

    @PostMapping("/docs/{id}/shares")
    @PreAuthorize("hasAuthority('kb:write')")
    public ApiResult<?> addShare(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResult.ok(Map.of("items", shareService.addShare(id, body)));
    }

    @DeleteMapping("/docs/{id}/shares/{shareId}")
    @PreAuthorize("hasAuthority('kb:write')")
    public ApiResult<?> removeShare(@PathVariable long id, @PathVariable long shareId) {
        return ApiResult.ok(Map.of("items", shareService.removeShare(id, shareId)));
    }

    @PostMapping("/docs/{id}/publish-request")
    @PreAuthorize("hasAuthority('kb:write')")
    public ApiResult<?> requestPublish(@PathVariable long id, @RequestBody(required = false) Map<String, Object> body) {
        return ApiResult.ok(shareService.requestPublish(id, body));
    }

    @GetMapping("/publish-requests")
    public ApiResult<?> publishRequests(@RequestParam(required = false) String state) {
        return ApiResult.ok(Map.of("items", shareService.listPublishRequests(state)));
    }

    @PostMapping("/publish-requests/{id}/review")
    @PreAuthorize("hasAnyAuthority('content:write','system:admin')")
    public ApiResult<?> reviewPublish(@PathVariable long id, @RequestBody(required = false) Map<String, Object> body) {
        boolean approve = body != null && Boolean.TRUE.equals(body.get("approve"));
        String note = body == null || body.get("note") == null ? null : String.valueOf(body.get("note"));
        return ApiResult.ok(shareService.reviewPublish(id, approve, note));
    }

    // ==================== 目录树 ====================

    @GetMapping("/folders")
    public ApiResult<?> folderTree() {
        return ApiResult.ok(folderService.tree());
    }

    @PostMapping("/folders")
    @PreAuthorize("hasAuthority('kb:write')")
    public ApiResult<?> createFolder(@RequestBody Map<String, Object> body) {
        Long parentId = body.get("parentId") == null ? null : Long.valueOf(String.valueOf(body.get("parentId")));
        return ApiResult.ok(folderService.create(parentId, String.valueOf(body.getOrDefault("name", ""))));
    }

    @PutMapping("/folders/{id}")
    @PreAuthorize("hasAuthority('kb:write')")
    public ApiResult<?> renameFolder(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResult.ok(folderService.rename(id, String.valueOf(body.getOrDefault("name", ""))));
    }

    @DeleteMapping("/folders/{id}")
    @PreAuthorize("hasAuthority('kb:write')")
    public ApiResult<?> deleteFolder(@PathVariable long id) {
        // 返回连带删除的文档数，前端据此提示
        return ApiResult.ok(Map.of("deletedDocs", folderService.delete(id)));
    }

    @PostMapping("/folders/{id}/move")
    @PreAuthorize("hasAuthority('kb:write')")
    public ApiResult<?> moveFolder(@PathVariable long id, @RequestBody Map<String, Object> body) {
        Long parentId = body.get("parentId") == null ? null : Long.valueOf(String.valueOf(body.get("parentId")));
        folderService.moveFolder(id, parentId);
        return ApiResult.ok(null);
    }

    @PostMapping("/docs/{id}/move")
    @PreAuthorize("hasAuthority('kb:write')")
    public ApiResult<?> moveDoc(@PathVariable long id, @RequestBody Map<String, Object> body) {
        Long folderId = body.get("folderId") == null ? null : Long.valueOf(String.valueOf(body.get("folderId")));
        folderService.moveDoc(id, folderId);
        return ApiResult.ok(null);
    }

    @GetMapping("/overview")
    public ApiResult<?> overview() {
        return ApiResult.ok(kbService.overview());
    }

    @GetMapping("/docs")
    public ApiResult<?> list(@RequestParam(required = false) String scope,
                             @RequestParam(required = false) String keyword,
                             @RequestParam(required = false) Long subsystemId,
                             @RequestParam(required = false) String folder,
                             @RequestParam(required = false) Long folderId,
                             @RequestParam(defaultValue = "1") int page,
                             @RequestParam(defaultValue = "20") int size) {
        return ApiResult.ok(kbService.listDocs(scope, keyword, subsystemId, folder, folderId, page, size));
    }

    @GetMapping("/docs/{id}")
    public ApiResult<?> detail(@PathVariable long id) {
        return ApiResult.ok(kbService.detail(id));
    }

    @GetMapping("/docs/{id}/chunks")
    public ApiResult<?> chunks(@PathVariable long id) {
        return ApiResult.ok(kbService.chunks(id));
    }

    @PostMapping("/docs")
    @PreAuthorize("hasAuthority('kb:write')")
    public ApiResult<?> create(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(kbService.createText(body));
    }

    @PutMapping("/docs/{id}")
    @PreAuthorize("hasAuthority('kb:write')")
    public ApiResult<?> update(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResult.ok(kbService.update(id, body));
    }

    @DeleteMapping("/docs/{id}")
    @PreAuthorize("hasAuthority('kb:write')")
    public ApiResult<?> delete(@PathVariable long id) {
        kbService.delete(id);
        return ApiResult.ok();
    }

    @PostMapping("/docs/upload")
    @PreAuthorize("hasAuthority('kb:write')")
    public ApiResult<?> upload(@RequestParam("file") MultipartFile file,
                               @RequestParam(required = false) Long subsystemId,
                               @RequestParam(required = false) String scope,
                               @RequestParam(required = false) String folder,
                               @RequestParam(required = false) Long folderId) {
        return ApiResult.ok(kbService.upload(file, subsystemId, scope, folder, folderId));
    }

    @PostMapping("/docs/{id}/reparse")
    @PreAuthorize("hasAuthority('kb:write')")
    public ApiResult<?> reparse(@PathVariable long id) {
        return ApiResult.ok(kbService.reparse(id));
    }

    @GetMapping("/search")
    public ApiResult<?> search(@RequestParam("q") String q,
                               @RequestParam(required = false) String scope,
                               @RequestParam(required = false) Long subsystemId,
                               @RequestParam(defaultValue = "20") int limit) {
        List<KbSearchService.Hit> hits = searchService.search(q, scope, subsystemId, limit);
        return ApiResult.ok(Map.of("total", hits.size(), "items", hits.stream().map(KbSearchService.Hit::toMap).toList()));
    }

    @GetMapping("/sources")
    public ApiResult<?> sources() {
        return ApiResult.ok(indexService.stats());
    }

    @PostMapping("/sync")
    @PreAuthorize("hasAuthority('kb:sync')")
    public ApiResult<?> sync(@RequestBody(required = false) Map<String, Object> body) {
        String kind = body == null || body.get("kind") == null ? "INCR" : String.valueOf(body.get("kind"));
        return ApiResult.ok(indexService.sync(kind));
    }

    @GetMapping("/jobs")
    public ApiResult<?> jobs() {
        return ApiResult.ok(indexService.jobs());
    }
}
