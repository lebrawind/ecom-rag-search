package com.rag.gen;

import java.util.List;

/** /ask 接口的完整响应 */
public record AskResult(
        String question,
        String answer,              // LLM 生成的回答（或降级时的规则原文拼接）
        List<SourceRef> sources,    // 引用的文档列表（可溯源）
        boolean degraded,           // true = LLM 调用失败，降级为检索原文
        String degradationReason,   // 降级原因（degraded=true 时有值）
        long latencyMs,
        boolean cacheHit            // true = 本次响应来自 Redis 缓存（观测缓存效果用）
) {
    public record SourceRef(String docId, String title) {}
}