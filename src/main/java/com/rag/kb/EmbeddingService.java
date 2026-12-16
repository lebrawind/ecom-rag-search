package com.rag.kb;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.onnx.bgesmallzhv15.BgeSmallZhV15EmbeddingModel;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 向量路召回：进程内 BGE 模型 + 内存向量表。
 * 100 条短文档全量驻内存（97×512 floats ≈ 200KB），重启时全量重算约 3 秒——
 * 量级下"不持久化"比"持久化+加载"更简单。量级上万后再考虑持久化/增量。
 */
@Component
public class EmbeddingService {

    private final EmbeddingModel model = new BgeSmallZhV15EmbeddingModel();
    private final Map<String, float[]> vectors = new ConcurrentHashMap<>();
    /** docId → {docType, category}：向量表自带元数据，召回前就能按业务线过滤，不必回查 MySQL */
    private final Map<String, String[]> meta = new ConcurrentHashMap<>();

    /** 只嵌入 ACTIVE 文档（OFFLINE 不该被向量召回） */
    public void indexDocuments(List<KbDocument> docs) {
        for (KbDocument d : docs) {
            vectors.put(d.getId(), embed(d.getTitle() + "\n" + d.getContent()));
            meta.put(d.getId(), new String[]{d.getDocType(), d.getCategory()});
        }
    }

    /** 向量路召回：query 与全部文档算余弦，按相似度降序取前 k */
    public List<Map.Entry<String, Double>> recall(String query, int k) {
        return recall(query, k, SearchService.Filter.NONE);
    }

    /**
     * 带元数据前置过滤的召回：不满足 filter 的文档在算余弦之前就跳过——
     * 取前 k 个是在"过滤后的集合"里取，候选位不会被别的业务线的文档占掉。
     */
    public List<Map.Entry<String, Double>> recall(String query, int k, SearchService.Filter filter) {
        SearchService.Filter fl = filter == null ? SearchService.Filter.NONE : filter;
        float[] q = embed(query);
        List<Map.Entry<String, Double>> all = new ArrayList<>();
        for (var e : vectors.entrySet()) {
            if (!fl.isEmpty()) {
                String[] m = meta.get(e.getKey());
                if (m == null || !fl.matches(m[0], m[1])) continue;
            }
            all.add(Map.entry(e.getKey(), cosine(q, e.getValue())));
        }
        all.sort(Comparator.<Map.Entry<String, Double>>comparingDouble(Map.Entry::getValue).reversed());
        return all.subList(0, Math.min(k, all.size()));
    }

    public int docCount() { return vectors.size(); }

    /** 增量：单个文档嵌入/更新（MQ 消费者调用） */
    public void indexSingle(KbDocument doc) {
        vectors.put(doc.getId(), embed(doc.getTitle() + "\n" + doc.getContent()));
        meta.put(doc.getId(), new String[]{doc.getDocType(), doc.getCategory()});
    }

    /** 增量：删除单个文档的向量（下架/删除时） */
    public void removeSingle(String docId) {
        vectors.remove(docId);
        meta.remove(docId);
    }

    /**
     * 退化模拟：给全部文档向量注入高斯噪声（σ=1 即噪声幅度与典型分量相当）——
     * 演示"向量模型退化"场景下关键词路的保险价值：向量掉分、关键词不动、融合兜底。
     * 评测/演示专用；调用方评测结束后须调 indexDocuments 全量重嵌恢复。
     */
    public int degradeVectors(double sigma) {
        double scale = sigma / Math.sqrt(384);   // BgeSmallZh 384 维，单位向量的典型分量幅值 ≈ 1/√384
        int n = 0;
        for (var e : vectors.entrySet()) {
            float[] v = e.getValue();
            for (int i = 0; i < v.length; i++) {
                v[i] += (float) (ThreadLocalRandom.current().nextGaussian() * scale);
            }
            n++;
        }
        return n;
    }

    private float[] embed(String text) {
        Embedding emb = model.embed(text).content();
        return emb.vector();
    }

    static double cosine(float[] a, float[] b) {
        double dot = 0, normA = 0, normB = 0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            normA += (double) a[i] * a[i];
            normB += (double) b[i] * b[i];
        }
        if (normA == 0 || normB == 0) return 0.0;   // 零向量防护：NaN 会静默污染排序
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }
}
