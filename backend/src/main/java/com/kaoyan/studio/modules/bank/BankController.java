package com.kaoyan.studio.modules.bank;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.modules.bank.entity.Bank;
import com.kaoyan.studio.modules.bank.entity.BankGroup;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
public class BankController {
    private final BankService bankService;
    private final QuestionService questionService;

    public BankController(BankService bankService, QuestionService questionService) {
        this.bankService = bankService;
        this.questionService = questionService;
    }

    @GetMapping("/api/banks")
    public ApiResult<Map<String, Object>> list() {
        return ApiResult.ok(Map.of(
                "banks", bankService.listBanks(),
                "groups", bankService.listGroups()
        ));
    }

    @PostMapping("/api/banks")
    public ApiResult<Bank> create(@RequestBody Map<String, Object> body) {
        Bank b = new Bank();
        b.setName(String.valueOf(body.get("name")));
        b.setKind(body.get("kind") != null ? String.valueOf(body.get("kind")) : "CUSTOM");
        if (body.get("groupId") != null) b.setGroupId(Long.valueOf(String.valueOf(body.get("groupId"))));
        if (body.get("paperId") != null) b.setPaperId(Long.valueOf(String.valueOf(body.get("paperId"))));
        b.setColor(body.get("color") != null ? String.valueOf(body.get("color")) : "#1f5c5a");
        b.setDescr(body.get("descr") != null ? String.valueOf(body.get("descr")) : null);
        List<Long> qids = body.get("questionIds") != null ? UndoListHelper.longs(body.get("questionIds")) : List.of();
        return ApiResult.ok(bankService.saveBank(b, qids));
    }

    @PutMapping("/api/banks/{id}")
    public ApiResult<Bank> update(@PathVariable Long id, @RequestBody Map<String, Object> body) {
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

    @GetMapping("/api/banks/{id}/questions")
    public ApiResult<List<Map<String, Object>>> bankQuestions(@PathVariable Long id,
                                                             @RequestParam(required = false) String keyword,
                                                             @RequestParam(required = false) String qType) {
        return ApiResult.ok(questionService.listByBank(id, keyword, qType));
    }

    @PostMapping("/api/banks/{id}/members")
    public ApiResult<Void> addMembers(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        bankService.addMembers(id, UndoListHelper.longs(body.get("questionIds")));
        return ApiResult.ok();
    }

    @GetMapping("/api/bank-groups")
    public ApiResult<List<BankGroup>> groups() {
        return ApiResult.ok(bankService.listGroups());
    }

    @PostMapping("/api/bank-groups")
    public ApiResult<BankGroup> saveGroup(@RequestBody BankGroup group) {
        return ApiResult.ok(bankService.saveGroup(group));
    }

    @PutMapping("/api/bank-groups/{id}")
    public ApiResult<BankGroup> updateGroup(@PathVariable Long id, @RequestBody BankGroup group) {
        group.setId(id);
        return ApiResult.ok(bankService.saveGroup(group));
    }

    public static class UndoListHelper {
        public static List<Long> longs(Object obj) {
            return obj == null ? List.of() : com.kaoyan.studio.modules.undo.UndoService.toLongList(obj);
        }
    }
}
