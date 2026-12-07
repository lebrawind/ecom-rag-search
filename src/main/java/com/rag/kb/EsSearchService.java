package com.rag.kb;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 关键词路召回：ES match 查询（IK 分词），title 加权，ACTIVE 过滤。
 *
 * minimum_should_match="60%"：问句被切成多个词项后，要求文档至少命中其中 60%，
 * 否则"只含一个高频词"（如几十条商品都写"顺丰"）的文档会靠词频挤进前排。
 */
@Component
public class EsSearchService {

    private final ElasticsearchClient client;

    public EsSearchService(ElasticsearchClient client) { this.client = client; }

    public record EsHit(String docId, double score) {}

    public List<EsHit> keywordSearch(String query, int topK) throws Exception {
        return keywordSearch(query, topK, "60%", SearchService.Filter.NONE);
    }

    /** 可指定 minimum_should_match 的版本：评测时对比不同严格程度 */
    public List<EsHit> keywordSearch(String query, int topK, String minShouldMatch) throws Exception {
        return keywordSearch(query, topK, minShouldMatch, SearchService.Filter.NONE);
    }

    /**
     * 带元数据前置过滤的版本。docType / category 走 bool 的 filter 子句：
     * 只决定"能不能进候选"，不参与打分——所以 size 个候选是在过滤后的集合里取的。
     */
    public List<EsHit> keywordSearch(String query, int topK, String minShouldMatch,
                                     SearchService.Filter filter) throws Exception {
        SearchService.Filter fl = filter == null ? SearchService.Filter.NONE : filter;
        SearchResponse<Map> resp = client.search(s -> s
                .index(EsIndexBootstrap.INDEX)
                .size(topK)
                .query(q -> q.bool(b -> {
                    b.must(m -> m.match(mm -> mm
                                    .field("content")
                                    .query(query)
                                    .analyzer("ik_smart")
                                    .minimumShouldMatch(minShouldMatch)))       // 命中词项不足则不召回
                     .should(sh -> sh.match(sm -> sm
                                    .field("title")
                                    .query(query)
                                    .analyzer("ik_smart")
                                    .boost(2.0f)))                     // 标题命中加权
                     .filter(f -> f.term(t -> t
                                    .field("status")
                                    .value("ACTIVE")));                  // 只搜在架文档
                    if (!fl.isEmpty()) {
                        if (fl.docType() != null) {
                            b.filter(f -> f.term(t -> t.field("docType").value(fl.docType())));
                        }
                        if (fl.category() != null) {
                            b.filter(f -> f.term(t -> t.field("category").value(fl.category())));
                        }
                    }
                    return b;
                }))
                , Map.class);

        List<EsHit> out = new ArrayList<>();
        for (var h : resp.hits().hits()) {
            out.add(new EsHit(h.id(), h.score() == null ? 0.0 : h.score()));
        }
        return out;
    }
}
