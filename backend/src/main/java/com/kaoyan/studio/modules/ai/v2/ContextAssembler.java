package com.kaoyan.studio.modules.ai.v2;

import com.kaoyan.studio.common.BizException;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * 由调用方提供的业务素材组装统一上下文信封。
 *
 * <p>通用机制层不复制题目、笔记、判分与权限逻辑：具体资源内容由各业务 Service 传入，
 * 这里只负责优先级分层、知识「不可信资料」标记、脱敏、隐私级别校验与字段哈希。</p>
 */
@Service
public class ContextAssembler {

    public record Request(
            String uid, String purpose, String sessionId,
            List<String> resourceRefs, Map<String, Object> permissionScope,
            Map<String, String> businessSnapshots,
            String promptKey, Long promptVersionId,
            String retrievalId, String revisionId, List<String> citations, String knowledgeStatus,
            List<Long> memoryIds,
            List<String> requiredCapabilities, int tokenBudget, String privacyClass,
            String systemRules, String taskRules, String resources, String userRequest,
            String memories, String knowledge, String traceId) {}

    public ContextEnvelope assemble(Request r) {
        if (r == null) throw new BizException(400, "缺少上下文装配请求");
        String privacy = r.privacyClass() == null ? "PRIVATE" : r.privacyClass();
        if ("SECRET".equalsIgnoreCase(privacy)) {
            throw new BizException(403, "SECRET 级数据不得进入模型上下文");
        }
        // 任何一层文本都先脱敏，杜绝 API Key / 令牌被塞进 prompt
        List<String> layers = new ArrayList<>(ContextEnvelope.LAYER_COUNT);
        layers.add(safe(r.systemRules()));
        layers.add(safe(r.taskRules()));
        layers.add(safe(r.resources()));
        layers.add(safe(r.userRequest()));
        layers.add(safe(r.memories()));
        String knowledge = safe(r.knowledge());
        layers.add(knowledge.isBlank() ? ""
                : ContextEnvelope.UNTRUSTED_KNOWLEDGE + "\n" + knowledge);

        return new ContextEnvelope(
                r.uid(), r.purpose(), r.sessionId(),
                r.resourceRefs() == null ? List.of() : List.copyOf(r.resourceRefs()),
                r.permissionScope() == null ? Map.of() : Map.copyOf(r.permissionScope()),
                r.businessSnapshots() == null ? Map.of() : new LinkedHashMap<>(r.businessSnapshots()),
                r.promptKey(), r.promptVersionId(),
                r.retrievalId(), r.revisionId(),
                r.citations() == null ? List.of() : List.copyOf(r.citations()),
                r.knowledgeStatus(),
                r.memoryIds() == null ? List.of() : List.copyOf(r.memoryIds()),
                r.requiredCapabilities() == null ? List.of("TEXT") : List.copyOf(r.requiredCapabilities()),
                r.tokenBudget() <= 0 ? 8000 : r.tokenBudget(),
                privacy,
                r.traceId() == null || r.traceId().isBlank() ? UUID.randomUUID().toString() : r.traceId(),
                System.currentTimeMillis(),
                List.copyOf(layers));
    }

    /** 只去密钥、不截断：信封层要原样作为模型输入，500 字审计上限不得作用在 prompt 上。 */
    private static String safe(String s) {
        return s == null ? "" : AuditRedactor.redactSecrets(s);
    }
}
