package com.rag.kb;

import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 混合检索：向量路 + 关键词路 → RRF 融合 → 新鲜度加成 → TopK */
@Service
public class SearchService {

    private static final int CANDIDATES = 20;   // 每路召回的候选数
    private static final int RRF_K = 60;        // RRF 平滑常数（业界默认 60）

    public enum Mode { VECTOR, KEYWORD, HYBRID }

    private final EmbeddingService embeddingService;
    private final EsSearchService esSearchService;
    private final KbDocumentMapper mapper;

    public SearchService(EmbeddingService embeddingService, EsSearchService esSearchService, KbDocumentMapper mapper) {
        this.embeddingService = embeddingService;
        this.esSearchService = esSearchService;
        this.mapper = mapper;
    }

    public List<SearchHit> search(String query, int topK) throws Exception {
        return search(query, topK, Mode.HYBRID);
    }

    public List<SearchHit> search(String query, int topK, Mode mode) throws Exception {
        // ① 双路召回
        Map<String, Integer> vecRank = new HashMap<>();
        Map<String, Integer> kwRank = new HashMap<>();

        if (mode != Mode.KEYWORD) {
            for (var e : embeddingService.recall(query, CANDIDATES)) {
                vecRank.putIfAbsent(e.getKey(), vecRank.size() + 1);
            }
        }
        if (mode != Mode.VECTOR) {
            for (var h : esSearchService.keywordSearch(query, CANDIDATES)) {
                kwRank.putIfAbsent(h.docId(), kwRank.size() + 1);
            }
        }

        // ② RRF 融合：score += 1/(K + rank)。k=60 让排名差异被平滑，不会一路独大
        Map<String, Double> fused = new HashMap<>();
        Set<String> allIds = new HashSet<>();
        allIds.addAll(vecRank.keySet());
        allIds.addAll(kwRank.keySet());
        for (String id : allIds) {
            double s = 0;
            Integer vr = vecRank.get(id);
            Integer kr = kwRank.get(id);
            if (vr != null) s += 1.0 / (RRF_K + vr);
            if (kr != null) s += 1.0 / (RRF_K + kr);
            fused.put(id, s);
        }

        // ③ 轻量重排：新鲜度加成（7 天内更新 +0.03）——同分时新规则靠前，可解释
        LocalDateTime now = LocalDateTime.now();
        List<SearchHit> hits = new ArrayList<>();
        for (String id : fused.keySet()) {
            KbDocument d = mapper.findById(id);
            if (d == null) continue;
            double boost = Duration.between(d.getUpdateTime(), now).toDays() < 7 ? 0.03 : 0.0;
            hits.add(new SearchHit(id, d.getTitle(), d.getCategory(),
                    d.getUpdateTime().toString(), fused.get(id) + boost,
                    vecRank.get(id), kwRank.get(id)));
        }

        // ④ 排序：融合分降序，同分按更新时间新→旧
        hits.sort((x, y) -> {
            int byScore = Double.compare(y.score(), x.score());
            return byScore != 0 ? byScore : y.updateTime().compareTo(x.updateTime());
        });
        return hits.subList(0, Math.min(topK, hits.size()));
    }
}