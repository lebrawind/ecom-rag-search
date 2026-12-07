package com.rag.gen;

import java.util.List;

/** /ask 接口的完整响应 */
public record AskResult(
        String question,
        String answer,              // LLM 生成的回答（或降级时的规则原文拼接）
        List<SourceRef> sources,    // 引用的文档列表（可溯源）
        boolean degraded,           // true = LLM 调用失败/证据不足，降级为检索原文或提示
        String degradationReason,   // 降级原因（degraded=true 时有值）
        long latencyMs,
        boolean cacheHit,           // true = 本次响应来自 Redis 缓存（观测缓存效果用）
        Evidence evidence,          // 证据门控 + 引用校验结果（可解释"为什么信/为什么不答"）
        long retrievalMs,           // 检索耗时（双路召回 + 融合）；没走到检索（缓存命中/整体异常）为 0
        long llmMs,                 // LLM 生成耗时；没调模型（证据不足/缓存命中）为 0
        long inputTokens,           // LLM 输入 token；没调模型为 0
        long outputTokens           // LLM 输出 token；没调模型为 0
) {
    /** 不带分段计量的构造器：证据不足、整体异常、降级等没调模型或没计量的路径用 */
    public AskResult(String question, String answer, List<SourceRef> sources, boolean degraded,
                     String degradationReason, long latencyMs, boolean cacheHit, Evidence evidence) {
        this(question, answer, sources, degraded, degradationReason, latencyMs, cacheHit, evidence, 0, 0, 0, 0);
    }

    public record SourceRef(String docId, String title) {}

    /**
     * 证据门控与引用校验：
     * - top1VectorSim / keywordTop1Hit：检索侧证据强度（关键词精确命中是最强信号）
     * - sufficient：证据是否充分。false 时不调 LLM，直接返回"未找到"（省成本 + 防幻觉）
     * - citations：回答中出现的 [n] 编号
     * - invalidCitations：越界引用（n > sources 数量）——LLM 编造的引用，必须剔除
     * - citationValid：citations 非空且无越界
     */
    public record Evidence(double top1VectorSim, boolean keywordTop1Hit, boolean sufficient,
                           List<Integer> citations, List<Integer> invalidCitations, boolean citationValid) {}
}
