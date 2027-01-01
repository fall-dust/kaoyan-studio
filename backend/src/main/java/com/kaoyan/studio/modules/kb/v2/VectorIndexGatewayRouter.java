package com.kaoyan.studio.modules.kb.v2;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 向量网关装配：默认本地单机派生存储；配置 Qdrant 后切换适配器。
 * {@code kaoyan.kb.vector.enabled=false} 用于向量故障演练（检索必须显示 DEGRADED_LEXICAL）。
 */
@Service
public class VectorIndexGatewayRouter implements VectorIndexGateway {

    private final VectorIndexGateway delegate;
    private final boolean enabled;

    /** 生产装配入口：显式标注 @Autowired，避免多个构造函数时 Spring 找不到默认构造函数。 */
    @Autowired
    public VectorIndexGatewayRouter(JdbcTemplate jdbc, EmbeddingService embedding,
                                    @Value("${kaoyan.kb.vector.enabled:true}") boolean enabled,
                                    @Value("${kaoyan.kb.qdrant.url:}") String qdrantUrl,
                                    @Value("${kaoyan.kb.qdrant.collection:kaoyan_kb}") String collection,
                                    @Value("${kaoyan.kb.qdrant.api-key:}") String apiKey) {
        this.enabled = enabled;
        this.delegate = qdrantUrl != null && !qdrantUrl.isBlank()
                ? new QdrantVectorIndexGateway(qdrantUrl, collection, apiKey, embedding)
                : new LocalVectorIndexGateway(jdbc);
    }

    /** 测试用：显式指定 delegate 与开关。 */
    public VectorIndexGatewayRouter(VectorIndexGateway delegate, boolean enabled) {
        this.delegate = delegate;
        this.enabled = enabled;
    }

    public VectorIndexGateway delegate() {
        return delegate;
    }

    @Override
    public String name() {
        return delegate.name();
    }

    @Override
    public boolean available() {
        return enabled && delegate.available();
    }

    @Override
    public List<VectorHit> search(VectorQuery q, int limit) throws VectorUnavailableException {
        if (!enabled) throw new VectorUnavailableException("向量检索已关闭");
        return delegate.search(q, limit);
    }

    @Override
    public void upsert(List<VectorPoint> points) throws VectorUnavailableException {
        if (!enabled) throw new VectorUnavailableException("向量检索已关闭");
        delegate.upsert(points);
    }

    @Override
    public void deleteRevision(long revisionId) {
        delegate.deleteRevision(revisionId);
    }

    @Override
    public void deleteDoc(long docId) {
        delegate.deleteDoc(docId);
    }
}
