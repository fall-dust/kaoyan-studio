package com.kaoyan.studio.modules.kb;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.modules.kb.v2.KbOutboxService;
import com.kaoyan.studio.modules.kb.v2.KbRevisionService;
import com.kaoyan.studio.modules.kb.v2.LocalVectorIndexGateway;
import com.kaoyan.studio.security.StudioPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.multipart.MultipartFile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 知识库上传上限提升到 500MB：超限在入口拒绝，不写磁盘/数据库；旧 100MB 上限不再生效。 */
class KbUploadSizeLimitTest {

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void maxFileLimitIs500MbAndOverLimitRejectedBeforeStorage() throws Exception {
        var field = KbService.class.getDeclaredField("MAX_FILE_BYTES");
        field.setAccessible(true);
        assertEquals(500L * 1024 * 1024, field.getLong(null));

        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        Path uploadDir = Files.createTempDirectory("kb-upload-500mb-test");
        try {
            KbService service = new KbService(jdbc, new KbParseService(), new KbChunkService(), uploadDir.toString(),
                    new KbFolderService(jdbc),
                    new KbRevisionService(jdbc, new LocalVectorIndexGateway(jdbc)),
                    new KbOutboxService(jdbc));
            StudioPrincipal p = new StudioPrincipal("u1", "u1", "u1", "", true, List.of("kb:write"));
            SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(p, null, p.getAuthorities()));

            MultipartFile over = mock(MultipartFile.class);
            when(over.isEmpty()).thenReturn(false);
            when(over.getSize()).thenReturn(500L * 1024 * 1024 + 1);
            when(over.getOriginalFilename()).thenReturn("big.pdf");

            BizException ex = assertThrows(BizException.class, () -> service.upload(over, null, null, null, null));
            assertTrue(ex.getMessage().contains("500MB"), ex.getMessage());
            verifyNoInteractions(jdbc);
            assertEquals(0L, Files.walk(uploadDir).filter(Files::isRegularFile).count());
        } finally {
            try (var walk = Files.walk(uploadDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); } catch (Exception ignored) { }
                });
            }
        }
    }
}
