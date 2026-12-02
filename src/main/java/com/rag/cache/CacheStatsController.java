package com.rag.cache;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 缓存观测与手动清理接口 */
@RestController
public class CacheStatsController {

    private final QueryCacheService cache;

    public CacheStatsController(QueryCacheService cache) { this.cache = cache; }

    @GetMapping("/cache/stats")
    public Map<String, Long> stats() {
        return cache.stats();
    }

    @PostMapping("/cache/clear")
    public String clear() {
        cache.clearAll();
        return "已清空全部查询缓存";
    }
}