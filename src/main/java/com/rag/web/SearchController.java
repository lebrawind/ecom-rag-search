package com.rag.web;

import com.fasterxml.jackson.core.type.TypeReference;
import com.rag.cache.CacheKeys;
import com.rag.cache.QueryCacheService;
import com.rag.kb.SearchHit;
import com.rag.kb.SearchService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

@RestController
public class SearchController {

    private final SearchService searchService;
    private final QueryCacheService cache;

    public SearchController(SearchService searchService, QueryCacheService cache) {
        this.searchService = searchService;
        this.cache = cache;
    }

    /**
     * 混合检索：GET /search?q=跨店满减&mode=HYBRID&topK=5（带结果缓存）
     * 可选 category / docType：只在该业务线的文档里召回（前置过滤）；不过滤时缓存键与之前完全一致
     */
    @GetMapping("/search")
    public List<SearchHit> search(@RequestParam String q,
                                  @RequestParam(defaultValue = "HYBRID") String mode,
                                  @RequestParam(defaultValue = "5") int topK,
                                  @RequestParam(required = false) String category,
                                  @RequestParam(required = false) String docType) throws Exception {
        SearchService.Filter filter = SearchService.Filter.of(docType, category);
        // 缓存键必须包含过滤条件：带不带过滤、过滤什么，答案都不一样。
        // 归一化哈希：措辞噪声不 miss、长问题定长键；检索不依赖提示词/模型，无需版本指纹（知识变更走 clearAll）
        String key = "search:" + CacheKeys.sha256(CacheKeys.normalize(q), 16)
                + ":" + mode + ":" + topK + filter.cacheSuffix();
        List<SearchHit> cached = cache.load(key, new TypeReference<List<SearchHit>>() {});
        if (cached != null) {
            return cached;
        }
        List<SearchHit> hits = searchService.search(q, topK, SearchService.Mode.valueOf(mode), filter);
        // 空结果 60s（防穿透），正常 300s+随机（防雪崩）
        long ttl = hits.isEmpty() ? 60 : 300 + ThreadLocalRandom.current().nextInt(0, 60);
        cache.store(key, hits, Duration.ofSeconds(ttl));
        return hits;
    }
}
