package com.rag.kb;

import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 混合检索：向量路 + 关键词路 → 加权 RRF 融合 → 单路冠军加成 → 新鲜度微调 → TopK。
 *
 * 融合参数（可解释的调参依据，数值由 eval/scan 的数据定出）：
 * - RRF_K=20：k 越小，排名差异越突出。k=60 时单路第 1 名（1/61≈0.0164）会被"两路都排第 5"的文档
 *   （2/65≈0.0308）反超——这是等权 RRF 的经典排挤问题。
 * - KEYWORD_WEIGHT=2.0：100 条短结构化规则下，IK 关键词精确命中比语义近似更可信。
 * - TOP1_BONUS：单路冠军直接加一个固定分，保证"任一路的第 1 名"必进融合 Top5。
 * - FRESH_BOOST=0.003：原值 0.03 与单路第 1 名的 RRF 分同量级，会盖过相关性本身——
 *   它是 B1 "混合 63% < 关键词 70%" 的隐藏根因之一。
 * - VECTOR_MIN_SIM=0.45：数据驱动——40 题里期望文档的余弦 min=0.52 / median=0.715，
 *   非期望文档 median=0.533；0.45 不误杀任何期望文档，同时滤掉 15% 的噪声。
 * - MIN_SHOULD_MATCH=50%：要求文档命中问句词项的一半以上，防"只含一个高频词"的文档靠词频挤进前排。
 *
 * 单路模式（VECTOR / KEYWORD）返回该路自身的排名与原始分，不做融合、不加成——评测基线必须干净。
 */
@Service
public class SearchService {

    public enum Mode { VECTOR, KEYWORD, HYBRID }

    /** 融合参数：生产用 DEFAULT，评测可传 B1 原始参数做消融 */
    public record Fusion(int rrfK, double keywordWeight, double top1Bonus, double freshBoost, double vectorMinSim) {}

    /**
     * 元数据前置过滤（按业务线隔离知识）：docType / category 都可选，同时给出取交集；两个都空 = 不过滤。
     * 过滤在"召回"之前生效，不是搜出 TopN 再筛——相似文档一多，对的那条可能已经被挤出候选了。
     */
    public record Filter(String docType, String category) {

        public static final Filter NONE = new Filter(null, null);

        /** 归一化：去首尾空白，空串视为不过滤；docType 不区分大小写（库里存的是大写枚举值） */
        public static Filter of(String docType, String category) {
            return new Filter(norm(docType == null ? null : docType.toUpperCase(Locale.ROOT)), norm(category));
        }

        private static String norm(String s) {
            if (s == null) return null;
            String t = s.trim();
            return t.isEmpty() ? null : t;
        }

        public boolean isEmpty() { return docType == null && category == null; }

        /**
         * 一份文档元数据是否满足过滤条件：过滤条件指定的每个维度都必须相等，没指定的维度不约束。
         * 在被过滤的维度上没有元数据的文档一律排除——宁可少召回，不可把别的业务线的内容放进来。
         */
        public boolean matches(String docType, String category) {
            if (this.docType != null && !this.docType.equals(docType)) return false;
            if (this.category != null && !this.category.equals(category)) return false;
            return true;
        }

        /** 进缓存键用的后缀：不过滤时为空串——与加过滤之前的缓存键保持一致 */
        public String cacheSuffix() {
            if (isEmpty()) return "";
            return "?docType=" + docType + "&category=" + category;
        }
    }

    public static final Fusion DEFAULT = new Fusion(20, 2.0, 0.05, 0.003, 0.45);
    /** B1 原始参数：等权 RRF k=60、新鲜度 0.03（量级错误）、无阈值、无冠军加成 */
    public static final Fusion B1_ORIGINAL = new Fusion(60, 1.0, 0.0, 0.03, 0.0);

    public static final String DEFAULT_MSM = "50%";

    private static final int CANDIDATES = 20;         // 每路召回的候选数

    private final EmbeddingService embeddingService;
    private final EsSearchService esSearchService;
    private final KbDocumentMapper mapper;

    public SearchService(EmbeddingService embeddingService, EsSearchService esSearchService, KbDocumentMapper mapper) {
        this.embeddingService = embeddingService;
        this.esSearchService = esSearchService;
        this.mapper = mapper;
    }

    public List<SearchHit> search(String query, int topK) throws Exception {
        return search(query, topK, Mode.HYBRID, DEFAULT_MSM, DEFAULT, Filter.NONE);
    }

    public List<SearchHit> search(String query, int topK, Mode mode) throws Exception {
        return search(query, topK, mode, DEFAULT_MSM, DEFAULT, Filter.NONE);
    }

    /** 带元数据前置过滤的检索（默认混合模式）：只在该业务线/类型的文档里召回 */
    public List<SearchHit> search(String query, int topK, Filter filter) throws Exception {
        return search(query, topK, Mode.HYBRID, DEFAULT_MSM, DEFAULT, filter);
    }

    /** 带元数据前置过滤的检索：只在该业务线/类型的文档里召回 */
    public List<SearchHit> search(String query, int topK, Mode mode, Filter filter) throws Exception {
        return search(query, topK, mode, DEFAULT_MSM, DEFAULT, filter);
    }

    public List<SearchHit> search(String query, int topK, Mode mode, String minShouldMatch) throws Exception {
        return search(query, topK, mode, minShouldMatch, DEFAULT, Filter.NONE);
    }

    /** 完整可配置版本：评测消融用（不带过滤，消融基线与之前逐档可比） */
    public List<SearchHit> search(String query, int topK, Mode mode, String minShouldMatch, Fusion f) throws Exception {
        return search(query, topK, mode, minShouldMatch, f, Filter.NONE);
    }

    /** 完整可配置 + 元数据前置过滤（新鲜度按运行当天的真实时间算——线上路径） */
    public List<SearchHit> search(String query, int topK, Mode mode, String minShouldMatch, Fusion f,
                                  Filter filter) throws Exception {
        return search(query, topK, mode, minShouldMatch, f, filter, null);
    }

    /**
     * 完整可配置 + 元数据前置过滤 + 新鲜度基准时间。
     * refTime = null 表示"现在"；评测传固定值，结果才可复现（见 RecallEvalService.EVAL_REF_TIME）。
     */
    public List<SearchHit> search(String query, int topK, Mode mode, String minShouldMatch, Fusion f,
                                  Filter filter, LocalDateTime refTime) throws Exception {
        Filter fl = filter == null ? Filter.NONE : filter;

        // ① 双路召回（单路模式只走其中一路）；过滤条件在两路召回之前就已生效
        List<Map.Entry<String, Double>> vecRaw =
                (mode != Mode.KEYWORD) ? embeddingService.recall(query, CANDIDATES, fl) : List.of();
        List<EsSearchService.EsHit> kwRaw =
                (mode != Mode.VECTOR) ? esSearchService.keywordSearch(query, CANDIDATES, minShouldMatch, fl) : List.of();

        // ② 单路模式：按该路原始顺序返回，不融合、不加成——基线干净
        if (mode == Mode.VECTOR) {
            List<String> ids = new ArrayList<>();
            Map<String, Double> sims = new HashMap<>();
            for (var e : vecRaw) {
                if (e.getValue() < f.vectorMinSim()) continue;
                ids.add(e.getKey());
                sims.put(e.getKey(), e.getValue());
            }
            return build(ids, sims, null, null, sims, topK, fl, Map.of());
        }
        if (mode == Mode.KEYWORD) {
            List<String> ids = new ArrayList<>();
            Map<String, Double> scores = new HashMap<>();
            for (var h : kwRaw) {
                ids.add(h.docId());
                scores.put(h.docId(), h.score());
            }
            return build(ids, scores, null, null, Map.of(), topK, fl, Map.of());
        }

        // ③ 混合：向量路先过阈值，再做加权 RRF
        Map<String, Integer> vecRank = new HashMap<>();
        Map<String, Double> vecSims = new HashMap<>();
        for (var e : vecRaw) {
            if (e.getValue() < f.vectorMinSim()) continue;   // 低相似度不参与融合
            vecRank.putIfAbsent(e.getKey(), vecRank.size() + 1);
            vecSims.putIfAbsent(e.getKey(), e.getValue());
        }
        Map<String, Integer> kwRank = new HashMap<>();
        for (var h : kwRaw) kwRank.putIfAbsent(h.docId(), kwRank.size() + 1);

        Map<String, Double> fused = new HashMap<>();
        Set<String> allIds = new HashSet<>();
        allIds.addAll(vecRank.keySet());
        allIds.addAll(kwRank.keySet());
        for (String id : allIds) {
            double s = 0;
            Integer vr = vecRank.get(id);
            Integer kr = kwRank.get(id);
            if (vr != null) s += 1.0 / (f.rrfK() + vr);
            if (kr != null) s += f.keywordWeight() / (f.rrfK() + kr);
            fused.put(id, s);
        }

        // ④ 单路冠军加成：任一路的第 1 名必进融合 Top5（防排挤）
        if (f.top1Bonus() > 0) {
            for (var e : vecRank.entrySet()) if (e.getValue() == 1) fused.merge(e.getKey(), f.top1Bonus(), Double::sum);
            for (var e : kwRank.entrySet()) if (e.getValue() == 1) fused.merge(e.getKey(), f.top1Bonus(), Double::sum);
        }

        // ⑤ 新鲜度微调：7 天内更新加分（量级远小于 RRF，只在同分时起作用）
        //    "7 天内"相对谁算？线上是现在；评测传固定的 refTime，否则结果会随运行日期漂移。
        //    所有融合候选一次批量查回——分段计时曾暴露这里对每个候选各查一次库（N+1），占了检索段的大头
        Map<String, KbDocument> fetched = new HashMap<>();
        if (f.freshBoost() > 0 && !fused.isEmpty()) {
            LocalDateTime now = refTime != null ? refTime : LocalDateTime.now();
            for (KbDocument d : mapper.findByIds(fused.keySet())) {
                fetched.put(d.getId(), d);
                if (Duration.between(d.getUpdateTime(), now).toDays() < 7) {
                    fused.merge(d.getId(), f.freshBoost(), Double::sum);
                }
            }
        }

        List<String> ids = new ArrayList<>(fused.keySet());
        ids.sort((a, b) -> Double.compare(fused.get(b), fused.get(a)));
        return build(ids, fused, vecRank, kwRank, vecSims, topK, fl, fetched);
    }

    /** 组装 SearchHit 列表：按给定顺序取前 topK 条，补全文档元数据 */
    private List<SearchHit> build(List<String> orderedIds, Map<String, Double> scores,
                                  Map<String, Integer> vecRank, Map<String, Integer> kwRank,
                                  Map<String, Double> vecSims, int topK, Filter filter,
                                  Map<String, KbDocument> fetched) {
        List<SearchHit> out = new ArrayList<>();
        for (String id : orderedIds) {
            if (out.size() >= topK) break;
            KbDocument d = fetched.get(id);
            if (d == null) d = mapper.findById(id);   // 单路模式没做批量预取，逐条查
            if (d == null) continue;
            // 元数据已改、索引还没同步过来的文档不能外泄：以 MySQL 为准再核一次
            if (!filter.isEmpty() && !filter.matches(d.getDocType(), d.getCategory())) continue;
            out.add(new SearchHit(id, d.getTitle(), d.getCategory(), d.getUpdateTime().toString(),
                    scores.getOrDefault(id, 0.0),
                    vecRank == null ? null : vecRank.get(id),
                    kwRank == null ? null : kwRank.get(id),
                    vecSims.get(id)));
        }
        return out;
    }
}
