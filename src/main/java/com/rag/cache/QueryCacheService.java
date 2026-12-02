package com.rag.cache;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 查询结果缓存。设计决策：
 * ① 读/写全部 try-catch——Redis 挂了就绕过缓存走原路径（缓存是优化，不是依赖）；
 * ② 空结果与正常结果都缓存——不缓存空结果，每次"查不到"都会打穿到 ES+LLM；
 * ③ TTL 由调用方决定（正常 5min+随机 / 空结果 1min）——防雪崩=随机化，防穿透=空值短 TTL。
 */
@Component
public class QueryCacheService {

    private static final Logger log = LoggerFactory.getLogger(QueryCacheService.class);
    private static final String PREFIX = "rag:query:";

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();

    public QueryCacheService(StringRedisTemplate redis, ObjectMapper mapper) {
        this.redis = redis;
        this.mapper = mapper;
    }

    /** 读缓存：未命中/Redis 异常一律返回 null（绕过缓存） */
    public <T> T load(String key, TypeReference<T> type) {
        try {
            String json = redis.opsForValue().get(PREFIX + key);
            if (json == null) {
                misses.incrementAndGet();
                return null;
            }
            hits.incrementAndGet();
            return mapper.readValue(json, type);
        } catch (Exception e) {
            log.warn("[缓存] 读取失败，绕过缓存: key={} err={}", key, e.getMessage());
            return null;
        }
    }

    /** 写缓存：Redis 异常忽略（不影响主流程） */
    public void store(String key, Object value, Duration ttl) {
        try {
            redis.opsForValue().set(PREFIX + key, mapper.writeValueAsString(value), ttl);
        } catch (Exception e) {
            log.warn("[缓存] 写入失败，忽略: key={} err={}", key, e.getMessage());
        }
    }

    /** 主动清空全部查询缓存（MQ 消费到知识变更时调用）——变更后旧缓存必须失效 */
    public void clearAll() {
        try {
            Set<String> keys = redis.keys(PREFIX + "*");
            if (keys != null && !keys.isEmpty()) {
                redis.delete(keys);
                log.info("[缓存] 知识变更，已清除 {} 条查询缓存", keys.size());
            }
        } catch (Exception e) {
            log.warn("[缓存] 清空失败，忽略: {}", e.getMessage());
        }
    }

    public Map<String, Long> stats() {
        return Map.of("hits", hits.get(), "misses", misses.get());
    }
}