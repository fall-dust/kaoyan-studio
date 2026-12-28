package com.kaoyan.studio.modules.favorite;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.undo.UndoService;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * 收藏接口（/api/fav）：个人级、与题目绑定、不属于任何空间。
 * 所有参数里都不存在 scope / space / groupId；收藏夹直接是题目容器。
 */
@RestController
@RequestMapping("/api/fav")
public class FavoriteController {
    private final FavoriteService fav;
    private final UndoService undoService;

    public FavoriteController(FavoriteService fav, UndoService undoService) {
        this.fav = fav;
        this.undoService = undoService;
    }

    private List<Long> longList(Object raw) {
        if (!(raw instanceof Collection<?> c)) return new ArrayList<>();
        List<Long> out = new ArrayList<>();
        for (Object o : c) {
            if (o == null) continue;
            try { out.add(Long.valueOf(String.valueOf(o))); } catch (NumberFormatException ignored) {}
        }
        return out;
    }

    @GetMapping("/overview")
    public ApiResult<?> overview(@RequestParam(required = false) String subject) { return ApiResult.ok(fav.overview(subject)); }

    @GetMapping("/items")
    public ApiResult<?> items(@RequestParam Map<String, Object> query) { return ApiResult.ok(fav.queryItems(query)); }

    @PostMapping("/folders")
    public ApiResult<?> saveFolder(@RequestBody Map<String, Object> body) { return ApiResult.ok(fav.saveFolder(body)); }

    @PutMapping("/folders/{id}")
    public ApiResult<?> updateFolder(@PathVariable long id, @RequestBody Map<String, Object> body) {
        Map<String, Object> copy = new LinkedHashMap<>(body);
        copy.put("id", id);
        return ApiResult.ok(fav.saveFolder(copy));
    }

    @GetMapping("/question-folders/{questionId}")
    public ApiResult<?> questionFolders(@PathVariable long questionId) {
        return ApiResult.ok(fav.questionFolderState(questionId));
    }

    @PostMapping("/items/set-folders")
    public ApiResult<?> setItemFolders(@RequestBody Map<String, Object> body) {
        Object qid = body.get("questionId");
        if (qid == null) throw new BizException("缺少 questionId");
        return ApiResult.ok(fav.setQuestionFolders(Long.parseLong(String.valueOf(qid)), longList(body.get("folderIds"))));
    }

    @DeleteMapping("/folders/{id}")
    public ApiResult<?> deleteFolder(@PathVariable long id) {
        fav.assertCanDeleteFolder(id);
        return ApiResult.ok(undoService.executeDirect("FAV_FOLDER_DELETE", Map.of("id", id)));
    }

    @PostMapping("/folders/reorder")
    public ApiResult<?> reorderFolders(@RequestBody Map<String, Object> body) {
        Object raw = body.get("items");
        List<Map<String, Object>> items = new ArrayList<>();
        if (raw instanceof Collection<?> c) {
            for (Object o : c) if (o instanceof Map<?, ?> m) {
                Map<String, Object> mm = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : m.entrySet()) mm.put(String.valueOf(e.getKey()), e.getValue());
                items.add(mm);
            }
        }
        fav.reorderFolders(items);
        return ApiResult.ok(Map.of("ok", true));
    }

    @PostMapping("/items/add")
    public ApiResult<?> addItems(@RequestBody Map<String, Object> body) {
        List<Long> folderIds = longList(body.get("folderIds"));
        List<Long> questionIds = longList(body.get("questionIds"));
        return ApiResult.ok(fav.addItemsToFolders(folderIds, questionIds));
    }

    @PostMapping("/items/remove")
    public ApiResult<?> removeItems(@RequestBody Map<String, Object> body) {
        Object fid = body.get("folderId");
        if (fid == null) throw new BizException("缺少 folderId");
        return ApiResult.ok(fav.removeItemsDirect(Long.parseLong(String.valueOf(fid)), longList(body.get("questionIds"))));
    }

    @PostMapping("/items/unstar")
    public ApiResult<?> unstar(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(fav.unstarBatch(longList(body.get("questionIds"))));
    }

    @PostMapping("/items/reorder")
    public ApiResult<?> reorderItems(@RequestBody Map<String, Object> body) {
        Object fid = body.get("folderId");
        if (fid == null) throw new BizException("缺少 folderId");
        fav.reorderItems(Long.parseLong(String.valueOf(fid)), longList(body.get("questionIds")));
        return ApiResult.ok(Map.of("ok", true));
    }

    @PostMapping("/to-view")
    public ApiResult<?> toView(@RequestBody Map<String, Object> body) { return ApiResult.ok(fav.createStudyView(body)); }
}