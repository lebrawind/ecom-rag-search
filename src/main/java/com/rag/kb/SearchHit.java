package com.rag.kb;

/**
 * 一条混合检索结果：带双路排名（null = 该路未召回），可解释“为什么排这里”。
 * vectorSim = 该文档与 query 的余弦相似度（向量路未召回时 null）——证据门控用。
 */
public record SearchHit(String docId, String title, String category, String updateTime,
                        double score, Integer vectorRank, Integer keywordRank, Double vectorSim) {
}
