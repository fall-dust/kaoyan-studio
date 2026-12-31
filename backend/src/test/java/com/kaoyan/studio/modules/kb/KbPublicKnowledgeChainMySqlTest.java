package com.kaoyan.studio.modules.kb;

import com.kaoyan.studio.security.StudioPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 公共知识全链路验收（真实 MySQL，默认跳过，KAOYAN_RUN_DB_TESTS=true 时运行）：
 * 收录（SYSTEM）→ 全站可检索命中 → 下架 → 检索不再命中。
 * 同时验证「无 content:write 的账号即便传 scope=SYSTEM 也只能建本人私有文档」这一越权兜底。
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "KAOYAN_RUN_DB_TESTS", matches = "true")
class KbPublicKnowledgeChainMySqlTest {

    @Autowired private KbService kbService;
    @Autowired private KbSearchService searchService;
    @Autowired private JdbcTemplate jdbc;

    private Long createdId;

    private void login(String uid, String... authorities) {
        StudioPrincipal sp = new StudioPrincipal(uid, uid, "验收账号", "", true, List.of(authorities));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(sp, null, sp.getAuthorities()));
    }

    @AfterEach
    void tearDown() {
        if (createdId != null) {
            jdbc.update("DELETE FROM studio_kb_document WHERE id=?", createdId);
            createdId = null;
        }
        SecurityContextHolder.clearContext();
    }

    @Test
    void publicKnowledgePublishSearchWithdrawChain() {
        String marker = "公共知识验收标记" + System.currentTimeMillis();
        login("kb_acc_admin", "content:write", "kb:read", "kb:write", "kb:sync", "study:self");

        Map<String, Object> doc = kbService.createText(Map.of(
                "title", "验收公共文档",
                "contentMd", "# 验收\n\n" + marker + "：这是用于验证公共知识收录、检索与下架链路的临时文档。",
                "scope", "SYSTEM"));
        createdId = ((Number) doc.get("id")).longValue();
        assertEquals("SYSTEM", String.valueOf(doc.get("scope_type")), "内容管理员建出的文档必须是公共（SYSTEM）");

        List<KbSearchService.Hit> hits = searchService.search(marker, "all", null, 10);
        assertTrue(hits.stream().anyMatch(h -> h.docId() == createdId), "公共文档必须能被检索命中");

        // 另一个账号（无 content:write）也能检索到公共文档
        login("kb_acc_reader", "kb:read", "study:self");
        assertTrue(searchService.search(marker, "all", null, 10).stream().anyMatch(h -> h.docId() == createdId),
                "公共文档对全站可读账号必须可检索");

        // 无 content:write 的账号伪造 scope=SYSTEM 只能落成本人私有文档
        Map<String, Object> mine = kbService.createText(Map.of(
                "title", "越权尝试文档", "contentMd", "越权测试正文内容", "scope", "SYSTEM"));
        Long mineId = ((Number) mine.get("id")).longValue();
        try {
            assertEquals("USER", String.valueOf(mine.get("scope_type")), "无 content:write 时 scope=SYSTEM 必须被降级为 USER");
        } finally {
            kbService.delete(mineId);
        }

        // 下架（删除）后全站检索不再命中
        login("kb_acc_admin", "content:write", "kb:read", "kb:write", "kb:sync", "study:self");
        long publicId = createdId;
        kbService.delete(publicId);
        createdId = null;
        assertTrue(searchService.search(marker, "all", null, 10).stream().noneMatch(h -> h.docId() == publicId),
                "下架后的文档不得再出现在检索结果中");
    }
}
