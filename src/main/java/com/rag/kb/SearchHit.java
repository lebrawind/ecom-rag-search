package com.rag.kb;

/** 一条混合检索结果：带双路排名（-1 = 该路未召回），可解释“为什么排这里” */
public record SearchHit(String docId, String title, String category, String updateTime,
                        double score, Integer vectorRank, Integer keywordRank) {
}