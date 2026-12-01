package com.rag.kb;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * ES 索引引导：确保 kb_doc 索引存在（IK 分词 mapping），并把 ACTIVE 文档全量同步进去。
 * B3 的 MQ 管道会复用 reindex 做增量更新。
 */
@Order(2)
@Component
public class EsIndexBootstrap implements ApplicationRunner {

    public static final String INDEX = "kb_doc";

    private final ElasticsearchClient client;
    private final KbDocumentMapper mapper;
    private final EmbeddingService embeddingService;

    public EsIndexBootstrap(ElasticsearchClient client, KbDocumentMapper mapper, EmbeddingService embeddingService) {
        this.client = client;
        this.mapper = mapper;
        this.embeddingService = embeddingService;
    }

    /** 依赖语料先入库：等 CorpusLoader 完成后再跑（CorpusLoader @Order(1)，本类 @Order(2)） */
    @Override
    public void run(ApplicationArguments args) throws Exception {
        ensureIndex();
        List<KbDocument> docs = mapper.findActive();
        reindex(docs);
        embeddingService.indexDocuments(docs);   // 向量路：ACTIVE 文档嵌入内存向量表（漏了这行 = 向量路永远为空）
    }

    public void ensureIndex() throws Exception {
        boolean exists = client.indices().exists(e -> e.index(INDEX)).value();
        if (exists) return;
        client.indices().create(c -> c.index(INDEX).mappings(m -> m
                .properties("title", p -> p.text(t -> t
                        .analyzer("ik_max_word")          // 索引时细粒度切分
                        .searchAnalyzer("ik_smart")))     // 查询时粗粒度，减少误召回
                .properties("content", p -> p.text(t -> t
                        .analyzer("ik_max_word")
                        .searchAnalyzer("ik_smart")))
                .properties("docType", p -> p.keyword(k -> k))
                .properties("category", p -> p.keyword(k -> k))
                .properties("status", p -> p.keyword(k -> k))
                .properties("updateTime", p -> p.date(d -> d))
        ));
    }

    /** 全量重建索引（幂等：同 id 覆盖）。增量更新也走这里（B3 复用） */
    public void reindex(List<KbDocument> docs) throws Exception {
        BulkRequest.Builder br = new BulkRequest.Builder();
        for (KbDocument d : docs) {
            br.operations(op -> op.index(i -> i.index(INDEX).id(d.getId())
                    .document(Map.of(
                            "title", d.getTitle(),
                            "content", d.getContent(),
                            "docType", d.getDocType(),
                            "category", d.getCategory(),
                            "status", d.getStatus(),
                            "updateTime", d.getUpdateTime().toString()))));
        }
        client.bulk(br.build());
        client.indices().refresh(r -> r.index(INDEX));
    }

    /** 增量：单个文档更新/新增（MQ 消费者调用） */
    public void indexSingle(KbDocument doc) throws Exception {
        client.index(i -> i.index(INDEX).id(doc.getId())
                .document(Map.of(
                        "title", doc.getTitle(),
                        "content", doc.getContent(),
                        "docType", doc.getDocType(),
                        "category", doc.getCategory(),
                        "status", doc.getStatus(),
                        "updateTime", doc.getUpdateTime().toString())));
        client.indices().refresh(r -> r.index(INDEX));
    }

    /** 增量：从索引中删除单个文档 */
    public void removeSingle(String docId) throws Exception {
        client.delete(d -> d.index(INDEX).id(docId));
        client.indices().refresh(r -> r.index(INDEX));
    }
}