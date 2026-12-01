package com.rag.kb;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 关键词路召回：ES match 查询（IK 分词），title 加权，ACTIVE 过滤 */
@Component
public class EsSearchService {

    private final ElasticsearchClient client;

    public EsSearchService(ElasticsearchClient client) { this.client = client; }

    public record EsHit(String docId, double score) {}

    public List<EsHit> keywordSearch(String query, int topK) throws Exception {
        SearchResponse<Map> resp = client.search(s -> s
                .index(EsIndexBootstrap.INDEX)
                .size(topK)
                .query(q -> q.bool(b -> b
                        .must(m -> m.match(mm -> mm
                                .field("content")
                                .query(query)
                                .analyzer("ik_smart")))          // 查询用粗粒度，减少误召回
                        .should(sh -> sh.match(sm -> sm
                                .field("title")
                                .query(query)
                                .analyzer("ik_smart")
                                .boost(2.0f)))                     // 标题命中加权
                        .filter(f -> f.term(t -> t
                                .field("status")
                                .value("ACTIVE")))))               // 只搜在架文档
                , Map.class);

        List<EsHit> out = new ArrayList<>();
        for (var h : resp.hits().hits()) {
            out.add(new EsHit(h.id(), h.score() == null ? 0.0 : h.score()));
        }
        return out;
    }
}