package com.kaoyan.studio.modules.bank;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.modules.bank.entity.Bank;
import com.kaoyan.studio.modules.bank.entity.BankGroup;
import com.kaoyan.studio.security.OwnershipGuard;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.access.prepost.PreAuthorize;

import java.util.List;
import java.util.Map;

@RestController
public class BankController {
    private final BankService bankService;
    private final QuestionService questionService;
    private final OwnershipGuard guard;

    public BankController(BankService bankService, QuestionService questionService, OwnershipGuard guard) {
        this.bankService = bankService;
        this.questionService = questionService;
        this.guard = guard;
    }

    @PreAuthorize("hasAnyAuthority('content:read','study:self')")
    @GetMapping("/api/banks")
    public ApiResult<Map<String, Object>> list() {
        String uid = com.kaoyan.studio.common.CurrentUser.uidOrNull();
        return ApiResult.ok(Map.of(
                "banks", bankService.listBanks(),
                "groups", bankService.listGroups(),
                "unassignedCount", bankService.countUnassignedPrivate(uid)
        ));
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PostMapping("/api/banks")
    public ApiResult<Bank> create(@RequestBody Map<String, Object> body) {
        Bank b = new Bank();
        b.setName(String.valueOf(body.get("name")));
        b.setKind(body.get("kind") != null ? String.valueOf(body.get("kind")) : "CUSTOM");
        if (body.get("scopeType") != null) b.setScopeType(String.valueOf(body.get("scopeType")));
        if (body.get("groupId") != null) b.setGroupId(Long.valueOf(String.valueOf(body.get("groupId"))));
        b.setColor(body.get("color") != null ? String.valueOf(body.get("color")) : "#1f5c5a");
        b.setDescr(body.get("descr") != null ? String.valueOf(body.get("descr")) : null);
        List<Long> qids = body.get("questionIds") != null ? UndoListHelper.longs(body.get("questionIds")) : List.of();
        return ApiResult.ok(bankService.saveBank(b, qids));
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PutMapping("/api/banks/{id}")
    public ApiResult<Bank> update(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        guard.assertBankWritable(id);
        Bank b = bankService.getBank(id);
        if (body.get("name") != null) b.setName(String.valueOf(body.get("name")));
        if (body.get("groupId") != null || body.containsKey("groupId")) {
            b.setGroupId(body.get("groupId") == null ? null : Long.valueOf(String.valueOf(body.get("groupId"))));
        }
        if (body.get("color") != null) b.setColor(String.valueOf(body.get("color")));
        if (body.get("descr") != null || body.containsKey("descr")) b.setDescr(body.get("descr") == null ? null : String.valueOf(body.get("descr")));
        if (body.get("sortOrder") != null) b.setSortOrder(Integer.valueOf(String.valueOf(body.get("sortOrder"))));
        return ApiResult.ok(bankService.saveBank(b, null));
    }

    @PreAuthorize("hasAnyAuthority('content:read','study:self')")
    @GetMapping("/api/banks/{id}/questions")
    public ApiResult<List<Map<String, Object>>> bankQuestions(@PathVariable Long id,
                                                             @RequestParam(required = false) String keyword,
                                                             @RequestParam(required = false) String qType,
                                                             @RequestParam(required = false) String intersectBankIds,
                                                             @RequestParam(required = false) String subject) {
        List<Long> otherIds = new java.util.ArrayList<>();
        if (intersectBankIds != null && !intersectBankIds.isBlank()) {
            for (String part : intersectBankIds.split(",")) {
                String t = part.trim();
                if (!t.isEmpty() && t.chars().allMatch(Character::isDigit)) otherIds.add(Long.parseLong(t));
            }
        }
        return ApiResult.ok(questionService.listByBank(id, keyword, qType, otherIds, subject));
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PostMapping("/api/banks/{id}/members")
    public ApiResult<Void> addMembers(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        bankService.addMembers(id, UndoListHelper.longs(body.get("questionIds")));
        return ApiResult.ok();
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PostMapping("/api/banks/reorder-structure")
    public ApiResult<Void> reorderStructure(@RequestBody Map<String, Object> body) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> groups = body.get("groups") instanceof List<?> gl ? (List<Map<String, Object>>) gl : List.of();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> banks = body.get("banks") instanceof List<?> bl ? (List<Map<String, Object>>) bl : List.of();
        bankService.reorderStructure(groups, banks);
        return ApiResult.ok();
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PostMapping("/api/banks/{id}/reorder")
    public ApiResult<Void> reorderMembers(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        bankService.reorderMembers(id, UndoListHelper.longs(body.get("questionIds")), null);
        return ApiResult.ok();
    }

    @PreAuthorize("hasAnyAuthority('content:read','study:self')")
    @GetMapping("/api/bank-groups")
    public ApiResult<List<BankGroup>> groups() {
        return ApiResult.ok(bankService.listGroups());
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PostMapping("/api/bank-groups")
    public ApiResult<BankGroup> saveGroup(@RequestBody BankGroup group) {
        return ApiResult.ok(bankService.saveGroup(group));
    }

    @PreAuthorize("hasAnyAuthority('library:own','content:write')")
    @PutMapping("/api/bank-groups/{id}")
    public ApiResult<BankGroup> updateGroup(@PathVariable Long id, @RequestBody BankGroup group) {
        guard.assertGroupWritable(id);
        group.setId(id);
        return ApiResult.ok(bankService.saveGroup(group));
    }

    public static class UndoListHelper {
        public static List<Long> longs(Object obj) {
            return obj == null ? List.of() : com.kaoyan.studio.modules.undo.UndoService.toLongList(obj);
        }
    }
}

