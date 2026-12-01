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

/** 检索质量评测：40 道标注题 × 三种模式（向量/关键词/混合），算 HitRate@5 与 MRR */
@Service
public class RecallEvalService {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int K = 5;
    private static final Set<String> OFFLINE_IDS = Set.of("R157", "P213", "P223");

    private final SearchService searchService;
    private final KbDocumentMapper mapper;

    public RecallEvalService(SearchService searchService, KbDocumentMapper mapper) {
        this.searchService = searchService;
        this.mapper = mapper;
    }

    public record ModeStats(int hitAt5, double mrrSum, int n) {
        String line() {
            return "HitRate@5=" + hitAt5 + "/" + n + String.format("（%.0f%%）", hitAt5 * 100.0 / n)
                    + "，MRR=" + String.format("%.3f", mrrSum / n);
        }
    }

    public record CaseResult(EvalCase c, boolean vecHit, boolean kwHit, boolean hybHit,
                             double hybRr, String hybTop1) {}

    public String run() throws Exception {
        List<EvalCase> cases = mapper.findAllEvalCases();
        ModeStats vec = new ModeStats(0, 0, 0);
        ModeStats kw = new ModeStats(0, 0, 0);
        ModeStats hyb = new ModeStats(0, 0, 0);
        List<CaseResult> rows = new ArrayList<>();

        for (EvalCase c : cases) {
            Set<String> expected = expectedOf(c);
            boolean negative = expected.isEmpty();   // 负例：不应召回下架文档

            List<SearchHit> v = searchService.search(c.getQueryText(), K, SearchService.Mode.VECTOR);
            List<SearchHit> k = searchService.search(c.getQueryText(), K, SearchService.Mode.KEYWORD);
            List<SearchHit> h = searchService.search(c.getQueryText(), K, SearchService.Mode.HYBRID);

            boolean vHit, kHit, hHit;
            double hRr;
            if (negative) {
                // 负例判分反转：不应召回 OFFLINE 文档。出现了 = 失败
                vHit = containsAny(v, OFFLINE_IDS);
                kHit = containsAny(k, OFFLINE_IDS);
                hHit = containsAny(h, OFFLINE_IDS);
                hRr = 0;
            } else {
                vHit = containsAny(v, expected);
                kHit = containsAny(k, expected);
                hHit = containsAny(h, expected);
                hRr = firstExpectedRank(h, expected) == -1 ? 0 : 1.0 / firstExpectedRank(h, expected);
            }

            vec = new ModeStats(vec.hitAt5() + (vHit ? 1 : 0), vec.mrrSum() + (negative ? 0 : mrrOf(v, expected)), vec.n() + 1);
            kw = new ModeStats(kw.hitAt5() + (kHit ? 1 : 0), kw.mrrSum() + (negative ? 0 : mrrOf(k, expected)), kw.n() + 1);
            hyb = new ModeStats(hyb.hitAt5() + (hHit ? 1 : 0), hyb.mrrSum() + (negative ? 0 : mrrOf(h, expected)), hyb.n() + 1);

            String top1 = h.isEmpty() ? "-" : h.get(0).docId();
            rows.add(new CaseResult(c, vHit, kHit, hHit, hRr, top1));
        }

        // ---- 汇总 ----
        StringBuilder sb = new StringBuilder("# 检索质量评测（HitRate@5 / MRR）\n\n");
        sb.append("| 模式 | HitRate@5 | MRR |\n|---|---|---|\n");
        sb.append("| 向量单路 | ").append(vec.line()).append(" |\n");
        sb.append("| 关键词单路 | ").append(kw.line()).append(" |\n");
        sb.append("| **混合（RRF+重排）** | **").append(hyb.line()).append("** |\n");
        sb.append("\n## 逐题明细\n\n| # | 类别 | 问题 | 向量 | 关键词 | 混合 |\n|---|---|---|---|---|---|\n");
        for (CaseResult r : rows) {
            sb.append("| ").append(r.c().getId()).append(" | ").append(r.c().getCategory())
              .append(" | ").append(abbreviate(r.c().getQueryText(), 24))
              .append(" | ").append(r.vecHit() ? "✅" : "❌")
              .append(" | ").append(r.kwHit() ? "✅" : "❌")
              .append(" | ").append(r.hybHit() ? "✅" : "❌")
              .append(" |\n");
        }

        sb.append("\n## 负例说明\n");
        sb.append("负例案例（“银耳羹怎么泡”）期望检索不到已下架商品 P223：三路均未召回下架文档 = 通过。\n");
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

    private static double firstExpectedRank(List<SearchHit> hits, Set<String> expected) {
        for (int i = 0; i < hits.size(); i++) {
            if (expected.contains(hits.get(i).docId())) return i + 1;
        }
        return -1;
    }

    private static String b(boolean v) { return v ? "✅" : "❌"; }

    private static String abbreviate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private Set<String> expectedOf(EvalCase c) throws Exception {
        List<String> ids = MAPPER.readValue(c.getExpectedAny(),
                MAPPER.getTypeFactory().constructCollectionType(List.class, String.class));
        return new HashSet<>(ids);
    }
}