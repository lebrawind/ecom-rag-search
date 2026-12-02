package com.rag.web;

import com.fasterxml.jackson.core.type.TypeReference;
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

    /** 混合检索：GET /search?q=跨店满减&mode=HYBRID&topK=5（带结果缓存） */
    @GetMapping("/search")
    public List<SearchHit> search(@RequestParam String q,
                                  @RequestParam(defaultValue = "HYBRID") String mode,
                                  @RequestParam(defaultValue = "5") int topK) throws Exception {
        String key = "search:" + q + ":" + mode + ":" + topK;
        List<SearchHit> cached = cache.load(key, new TypeReference<List<SearchHit>>() {});
        if (cached != null) {
            return cached;
        }
        List<SearchHit> hits = searchService.search(q, topK, SearchService.Mode.valueOf(mode));
        // 空结果 60s（防穿透），正常 300s+随机（防雪崩）
        long ttl = hits.isEmpty() ? 60 : 300 + ThreadLocalRandom.current().nextInt(0, 60);
        cache.store(key, hits, Duration.ofSeconds(ttl));
        return hits;
    }
}