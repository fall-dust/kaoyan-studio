package com.kaoyan.studio.modules.kb.v2;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 切片 2 基础件纯单元测试：本地 Embedding、RRF 融合、Qdrant 权限 filter。 */
class KbV2CoreUnitTest {

    @Test
    void localEmbeddingIsDeterministicNormalizedAndSensitiveToText() {
        EmbeddingService e = new EmbeddingService();
        assertEquals(96, e.dim());
        float[] a = e.embed("矩阵的特征值与特征向量");
        float[] b = e.embed("矩阵的特征值与特征向量");
        assertArrayEquals(a, b, "同一文本必须得到同一向量（可重建、可复现）");
        double norm2 = 0;
        for (float x : a) norm2 += x * x;
        assertEquals(1.0, norm2, 1e-5);
        assertEquals(1.0, EmbeddingService.cosine(a, b), 1e-5);
        assertTrue(EmbeddingService.cosine(a, e.embed("英语二新题型选项顺序")) < 0.9);
        assertNotNull(e.model());
    }

    @Test
    void rrfFusesByRankNotByRawScoreAndDeduplicates() {
        Map<Long, Double> fused = RrfFusion.fuse(List.of(11L, 22L), List.of(22L, 33L), 60);
        assertEquals(List.of(22L, 11L, 33L), List.copyOf(fused.keySet()), "两路都命中的 22 应排在首位");
        assertEquals(1.0 / 62 + 1.0 / 61, fused.get(22L), 1e-9);
        assertTrue(fused.get(11L) > fused.get(33L), "关键词路第一优先于向量路第二");
        assertTrue(RrfFusion.fuse(List.of(), List.of(), 60).isEmpty());
    }

    @Test
    void qdrantFilterAlwaysForcesUidScopeAndActiveRevision() {
        VectorIndexGateway.VectorQuery q = new VectorIndexGateway.VectorQuery(
                "alice", new float[]{0.1f, 0.2f}, null, Set.of(7L, 8L), true);
        Map<String, Object> filter = QdrantVectorIndexGateway.permissionFilter(q);
        String text = filter.toString();
        assertTrue(text.contains("alice"), "必须强制当前 uid");
        assertTrue(text.contains("SYSTEM") && text.contains("USER"), "必须同时限定公共与私有 scope");
        assertTrue(text.contains("revisionId") && text.contains("7") && text.contains("8"), "必须限定激活版本");
        @SuppressWarnings("unchecked")
        List<Object> should = (List<Object>) filter.get("should");
        assertEquals(2, should.size(), "should 只允许公共 SYSTEM 或本人 USER 私有两条分支");

        Map<String, Object> empty = QdrantVectorIndexGateway.permissionFilter(
                new VectorIndexGateway.VectorQuery("alice", new float[0], null, Set.of(), true));
        assertTrue(empty.toString().contains("revisionId"), "空激活集合也必须带版本过滤");
        assertTrue(empty.toString().contains("-1"), "空激活集合必须用不可能命中的值，而非查全局");
    }

    @Test
    void vectorRouterDisabledReportsUnavailable() {
        VectorIndexGateway disabled = new VectorIndexGatewayRouter(new LocalVectorIndexGateway(null), false);
        assertFalse(disabled.available());
        assertThrows(VectorIndexGateway.VectorUnavailableException.class,
                () -> disabled.search(new VectorIndexGateway.VectorQuery("alice", new float[96], null, Set.of(1L), true), 5));
    }

    @Configuration
    static class RouterWiringConfig {
        @Bean
        JdbcTemplate jdbcTemplate() {
            return Mockito.mock(JdbcTemplate.class);
        }

        @Bean
        static PropertySourcesPlaceholderConfigurer placeholders() {
            return new PropertySourcesPlaceholderConfigurer();
        }
    }

    /**
     * 回归：VectorIndexGatewayRouter 同时有生产构造函数与测试用构造函数，
     * 若生产构造函数未标注 @Autowired，Spring 会因找不到默认构造函数而启动失败（真实启动事故）。
     */
    @Test
    void vectorRouterBeanCanBeCreatedBySpringAutowiring() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.register(RouterWiringConfig.class, EmbeddingService.class, VectorIndexGatewayRouter.class);
            ctx.refresh();
            VectorIndexGatewayRouter router = ctx.getBean(VectorIndexGatewayRouter.class);
            assertNotNull(router.delegate(), "Spring 必须注入生产构造函数（本地向量网关）");
            assertTrue(router.available(), "默认配置下本地向量网关应可用");
        }
    }
}
