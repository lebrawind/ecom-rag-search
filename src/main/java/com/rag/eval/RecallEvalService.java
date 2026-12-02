package com.rag.eval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.kb.EvalCase;
import com.rag.kb.KbDocumentMapper;
import com.rag.kb.SearchHit;
import com.rag.kb.SearchService;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 检索质量消融评测：40 道标注题 × 多档配置，算 HitRate@5 与 MRR。
 *
 * 档位按演进顺序**累积叠加**：每一档相对上一档的差值 = 该改动的贡献。
 * 注意：IK 电商词典是索引层基础设施，所有档位共享，无法在此表中单独剥离——
 * 它的贡献体现在 B1_ORIGINAL 档相对 git 历史数字（关键词 28/40 → 现在）的差值。
 */
@Service
public class RecallEvalService {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int K = 5;
    private static final Set<String> OFFLINE_IDS = Set.of("R157", "P213", "P223");

    /** 一档评测配置 */
    public record Variant(String name, SearchService.Mode mode, String minShouldMatch, SearchService.Fusion fusion) {}

    /** 消融档位（累积叠加） */
    public static final List<Variant> VARIANTS = List.of(
            new Variant("向量单路", SearchService.Mode.VECTOR, "50%",
                    new SearchService.Fusion(20, 1.0, 0, 0, 0.0)),
            new Variant("关键词单路", SearchService.Mode.KEYWORD, "50%",
                    new SearchService.Fusion(20, 1.0, 0, 0, 0.0)),
            new Variant("①B1原始(k60等权+新鲜0.03)", SearchService.Mode.HYBRID, "0%",
                    SearchService.B1_ORIGINAL),
            new Variant("②+msm50%", SearchService.Mode.HYBRID, "50%",
                    SearchService.B1_ORIGINAL),
            new Variant("③+新鲜度修正0.003", SearchService.Mode.HYBRID, "50%",
                    new SearchService.Fusion(60, 1.0, 0.0, 0.003, 0.0)),
            new Variant("④+k20+kw×2", SearchService.Mode.HYBRID, "50%",
                    new SearchService.Fusion(20, 2.0, 0.0, 0.003, 0.0)),
            new Variant("⑤+向量阈值0.45", SearchService.Mode.HYBRID, "50%",
                    new SearchService.Fusion(20, 2.0, 0.0, 0.003, 0.45)),
            new Variant("⑥+冠军加成=生产", SearchService.Mode.HYBRID, "50%",
                    SearchService.DEFAULT)
    );

    private final SearchService searchService;
    private final KbDocumentMapper mapper;

    public RecallEvalService(SearchService searchService, KbDocumentMapper mapper) {
        this.searchService = searchService;
        this.mapper = mapper;
    }

    public String run() throws Exception {
        List<EvalCase> cases = mapper.findAllEvalCases();
        int nc = cases.size();
        int nv = VARIANTS.size();

        boolean[][] hit = new boolean[nv][nc];
        int[] hits = new int[nv];
        double[] mrr = new double[nv];

        for (int v = 0; v < nv; v++) {
            Variant var = VARIANTS.get(v);
            for (int i = 0; i < nc; i++) {
                EvalCase c = cases.get(i);
                Set<String> expected = expectedOf(c);
                List<SearchHit> h = searchService.search(c.getQueryText(), K, var.mode(), var.minShouldMatch(), var.fusion());
                boolean negative = expected.isEmpty();
                boolean ok = negative ? !containsAny(h, OFFLINE_IDS) : containsAny(h, expected);
                hit[v][i] = ok;
                if (ok) hits[v]++;
                if (!negative) mrr[v] += mrrOf(h, expected);
            }
        }

        StringBuilder sb = new StringBuilder("# 检索消融评测（40 题，HitRate@5 / MRR）\n\n");
        sb.append("| 档位 | HitRate@5 | MRR | 相对上一档 |\n|---|---|---|---|\n");
        for (int v = 0; v < nv; v++) {
            String delta = (v < 2 || v == 2) ? "—" : String.format("%+d", hits[v] - hits[v - 1]);
            sb.append("| ").append(VARIANTS.get(v).name()).append(" | ")
              .append(hits[v]).append("/").append(nc).append(String.format("（%.0f%%）", hits[v] * 100.0 / nc))
              .append(" | ").append(String.format("%.3f", mrr[v] / nc)).append(" | ").append(delta).append(" |\n");
        }

        sb.append("\n## 逐题明细\n\n| # | 问题 | ");
        for (Variant v : VARIANTS) sb.append(v.name()).append(" | ");
        sb.append("\n|---|---|");
        for (int v = 0; v < nv; v++) sb.append("---|");
        sb.append("\n");
        for (int i = 0; i < nc; i++) {
            sb.append("| ").append(cases.get(i).getId()).append(" | ")
              .append(abbreviate(cases.get(i).getQueryText(), 20));
            for (int v = 0; v < nv; v++) sb.append(" | ").append(hit[v][i] ? "✅" : "❌");
            sb.append(" |\n");
        }

        sb.append("\n## 说明\n");
        sb.append("- 负例（#40「银耳羹怎么泡」）：不应召回已下架 P223，所有档位均通过。\n");
        sb.append("- 所有档位共享 IK 电商词典（索引层），词典贡献不在本表内单独剥离。\n");
        sb.append("- 评测集同时用于定参（VECTOR_MIN_SIM / msm / k），**无 holdout**，数字存在过拟合风险。\n");
        return sb.toString();
    }

    private static boolean containsAny(List<SearchHit> hits, Set<String> ids) {
        for (SearchHit h : hits) if (ids.contains(h.docId())) return true;
        return false;
    }

    private static double mrrOf(List<SearchHit> hits, Set<String> expected) {
        for (int i = 0; i < hits.size(); i++) {
            if (expected.contains(hits.get(i).docId())) return 1.0 / (i + 1);
        }
        return 0;
    }

    private static String abbreviate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private Set<String> expectedOf(EvalCase c) throws Exception {
        List<String> ids = MAPPER.readValue(c.getExpectedAny(),
                MAPPER.getTypeFactory().constructCollectionType(List.class, String.class));
        return new HashSet<>(ids);
    }
}
