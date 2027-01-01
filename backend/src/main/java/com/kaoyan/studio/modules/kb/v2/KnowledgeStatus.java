package com.kaoyan.studio.modules.kb.v2;

/**
 * 知识状态（方案 9.6）：每次检索必须给调用方一个明确状态，禁止「悄悄降级却说成完整混合检索」。
 */
public enum KnowledgeStatus {
    /** 混合检索正常 */
    READY,
    /** 没有足够依据 */
    NO_EVIDENCE,
    /** 向量不可用，只使用关键词检索 */
    DEGRADED_LEXICAL,
    /** 本次不能使用知识（关键词与向量都不可用） */
    UNAVAILABLE,
    /** 无知识读取权限 */
    NO_PERMISSION,
    /** 用户关闭知识 */
    DISABLED
}
