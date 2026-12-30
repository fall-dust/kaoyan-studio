package com.kaoyan.studio.modules.ai;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 我的 AI 提示词（个人级）：任何登录用户均可访问，所有数据严格限定当前 uid。
 * 层级为「全局默认 + 个人偏好追加 / 个人私有副本覆盖」，系统绑定协议片段由后端强制兜底，无法被个人绕过。
 */
@RestController
@RequestMapping("/api/prompts/personal")
@PreAuthorize("isAuthenticated()")
public class PersonalPromptController {
    private final PromptService promptService;
    private final PromptSandboxRunner sandboxRunner;

    public PersonalPromptController(PromptService promptService, PromptSandboxRunner sandboxRunner) {
        this.promptService = promptService;
        this.sandboxRunner = sandboxRunner;
    }

    private static String uid() {
        String uid = CurrentUser.uidOrNull();
        if (uid == null || uid.isBlank()) throw new BizException(401, "请先登录后再管理个人提示词");
        return uid;
    }

    @GetMapping("/overview")
    public ApiResult<Map<String, Object>> overview() {
        return ApiResult.ok(promptService.personalOverview(uid()));
    }

    @GetMapping("/slot/{slotKey}")
    public ApiResult<Map<String, Object>> detail(@PathVariable String slotKey) {
        return ApiResult.ok(promptService.personalDetail(slotKey, uid()));
    }

    @PutMapping("/slot/{slotKey}/preference")
    public ApiResult<Map<String, Object>> savePreference(@PathVariable String slotKey, @RequestBody Map<String, Object> body) {
        return ApiResult.ok(promptService.savePersonalPref(slotKey, uid(),
                body.get("extraInstruction") == null ? "" : String.valueOf(body.get("extraInstruction"))));
    }

    @PutMapping("/slot/{slotKey}/override-enabled")
    public ApiResult<Map<String, Object>> setOverrideEnabled(@PathVariable String slotKey, @RequestBody Map<String, Object> body) {
        boolean enabled = body.get("enabled") != null && Boolean.parseBoolean(String.valueOf(body.get("enabled")));
        return ApiResult.ok(promptService.setPersonalOverride(slotKey, uid(), enabled));
    }

    @PostMapping("/slot/{slotKey}/versions")
    public ApiResult<Map<String, Object>> saveVersion(@PathVariable String slotKey, @RequestBody Map<String, Object> body) {
        boolean activate = body.get("activate") == null || Boolean.parseBoolean(String.valueOf(body.get("activate")));
        Map<String, Object> saved = promptService.savePersonalVersion(slotKey, uid(),
                body.get("content") == null ? null : String.valueOf(body.get("content")),
                body.get("userTemplate") == null ? null : String.valueOf(body.get("userTemplate")),
                body.get("variables"),
                body.get("note") == null ? "" : String.valueOf(body.get("note")),
                activate);
        Map<String, Object> out = new LinkedHashMap<>(saved);
        out.put("detail", promptService.personalDetail(slotKey, uid()));
        return ApiResult.ok(out);
    }

    @GetMapping("/versions/{versionId}")
    public ApiResult<Map<String, Object>> versionContent(@PathVariable long versionId) {
        return ApiResult.ok(promptService.getPersonalVersion(versionId, uid()));
    }

    @PostMapping("/versions/{versionId}/activate")
    public ApiResult<Map<String, Object>> activateVersion(@PathVariable long versionId) {
        String slotKey = promptService.activatePersonalVersion(versionId, uid());
        return ApiResult.ok(promptService.personalDetail(slotKey, uid()));
    }

    @DeleteMapping("/versions/{versionId}")
    public ApiResult<Map<String, Object>> deleteVersion(@PathVariable long versionId) {
        String slotKey = promptService.deletePersonalVersion(versionId, uid());
        return ApiResult.ok(promptService.personalDetail(slotKey, uid()));
    }

    @DeleteMapping("/slot/{slotKey}")
    public ApiResult<Map<String, Object>> resetAll(@PathVariable String slotKey) {
        int deletedVersions = promptService.resetAllPersonal(slotKey, uid());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deletedVersions", deletedVersions);
        out.put("detail", promptService.personalDetail(slotKey, uid()));
        return ApiResult.ok(out);
    }

    /**
     * 个人沙盒试运行：
     * - useDraft=false：直接走真实生产 renderForLearner(slotKey, vars, 当前uid, true)（含已保存个人副本/偏好与协议兜底）。
     * - useDraft=true：按草稿双模板渲染，但 extraInstruction 与协议片段均按服务端真实规则拼装，协议 key 强制取数据库绑定值。
     */
    @PreAuthorize("hasAuthority('ai:use')")
    @PostMapping("/test-run")
    public ApiResult<Map<String, Object>> testRun(@RequestBody Map<String, Object> body) {
        String slotKey = body.get("slotKey") == null ? "" : String.valueOf(body.get("slotKey")).trim();
        if (slotKey.isEmpty()) throw new BizException("请指定要试运行的提示词槽位");
        String uid = uid();
        boolean useDraft = Boolean.TRUE.equals(body.get("useDraft")) || body.get("content") != null;
        Map<String, Object> vars = PromptSandboxRunner.toVarMap(body.get("vars"));
        PromptService.RenderedPrompt rp;
        if (useDraft) {
            String content = body.get("content") == null ? "" : String.valueOf(body.get("content"));
            String userTemplate = body.get("userTemplate") == null ? "" : String.valueOf(body.get("userTemplate"));
            java.util.List<Map<String, Object>> varDefs = PromptSandboxRunner.toVarList(body.get("variables"));
            String extra = body.get("extraInstruction") == null ? null : String.valueOf(body.get("extraInstruction"));
            rp = promptService.previewPersonal(slotKey, uid, content, userTemplate, varDefs, extra, vars);
        } else {
            rp = promptService.renderForLearner(slotKey, vars, uid, true);
        }
        Map<String, Object> result = sandboxRunner.run(rp, body);
        result.put("slotKey", slotKey);
        result.put("useDraft", useDraft);
        return ApiResult.ok(result);
    }
}
