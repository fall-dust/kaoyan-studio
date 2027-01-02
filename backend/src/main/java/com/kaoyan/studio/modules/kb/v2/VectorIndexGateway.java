package com.kaoyan.studio.modules.kb.v2;

import java.util.List;
import java.util.Set;

/**
 * 向量索引网关（方案 9.1 / 9.3）：Qdrant 或本地派生存储都是**可重建的派生存储**，MySQL 才是事实源。
 *
 * <p>权限不变量由接口合同强制：查询必须携带当前 uid，网关内部把
 * {@code (uid = 当前用户 AND scopeType = USER) OR scopeType = SYSTEM} 与「激活版本」条件下推到存储层，
 * 禁止先取全局 Top-K 再在 Java 里过滤。</p>
 */
public interface VectorIndexGateway {

    record VectorHit(long chunkId, long docId, Long revisionId, String uid, String scopeType, double score) {
    }

    record VectorQuery(String uid, float[] vector, Long subsystemId,
                       Set<Long> activeRevisionIds, boolean includeLegacy,
                       Set<Long> sharedDocIds) {
        /** 兼容旧调用（无共享文档）：共享集合视为空。 */
        public VectorQuery(String uid, float[] vector, Long subsystemId,
                           Set<Long> activeRevisionIds, boolean includeLegacy) {
            this(uid, vector, subsystemId, activeRevisionIds, includeLegacy, Set.of());
        }
    }

    record VectorPoint(long chunkId, long revisionId, long docId, String uid, String scopeType,
                       String sourceType, String subjectCode, String embeddingModel, float[] vector) {
    }

    /** 网关标识：local-mysql / qdrant。 */
    String name();

    /** 健康检查：失败返回 false，由检索门面降级为 DEGRADED_LEXICAL，不抛异常。 */
    boolean available();

    /** 已下推权限与激活版本条件的候选查询。 */
    List<VectorHit> search(VectorQuery query, int limit) throws VectorUnavailableException;

    /** 只写未激活版本；激活由 MySQL 事务里的 active_revision_id 决定。 */
    void upsert(List<VectorPoint> points) throws VectorUnavailableException;

    void deleteRevision(long revisionId);

    void deleteDoc(long docId);

    class VectorUnavailableException extends RuntimeException {
        public VectorUnavailableException(String message) {
            super(message);
        }
    }
}
