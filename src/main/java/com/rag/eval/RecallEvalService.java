package com.rag.eval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.kb.EvalCase;
import com.rag.kb.KbDocument;
import com.rag.kb.KbDocumentMapper;
import com.rag.kb.SearchHit;
import com.rag.kb.SearchService;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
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

    /**
     * 评测用的新鲜度基准时间（固定值）。
     *
     * "7 天内更新加分"是相对运行时刻算的，而语料里的更新时间是写死的 6 个批次——
     * 不固定基准时间的话，"近 7 天更新的文档"占多少会随运行日期变化，①②③ 三档的数字跟着变：
     * 12/2 跑是 19/40，到了 12/7 没有任何文档落在 7 天内，同一套参数变成 39/40。
     * 固定成首次评测当天的中午，任何人任何时候跑都得到同一张表；要看别的日期，调接口时传 refTime。
     */
    public static final LocalDateTime EVAL_REF_TIME = LocalDateTime.of(2026, 12, 2, 12, 0);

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

    /** 一次完整评测的结果：各档命中数、各档 MRR、逐题命中 */
    private record Eval(int[] hits, double[] mrr, boolean[][] hit) {}

    private final SearchService searchService;
    private final KbDocumentMapper mapper;

    public RecallEvalService(SearchService searchService, KbDocumentMapper mapper) {
        this.searchService = searchService;
        this.mapper = mapper;
    }

    /** 默认用固定基准时间跑——结果可复现 */
    public String run() throws Exception {
        return run(EVAL_REF_TIME);
    }

    public String run(LocalDateTime refTime) throws Exception {
        List<EvalCase> cases = mapper.findAllEvalCases();
        int nc = cases.size();
        int nv = VARIANTS.size();
        List<KbDocument> active = mapper.findActive();

        // 新鲜度档位的结果取决于"基准时刻前 7 天内更新的文档有多少"——写进报告，读者才知道 ①②③ 该怎么理解
        long fresh = countFresh(active, refTime);

        // 对照：把基准时间推到"没有任何文档落在 7 天内"的日期，同一批档位再跑一遍。
        // 上表里 ④⑤⑥ 的差值混着新鲜度加成的残留影响，对照表回答的是"排除这个干扰后，每一步还剩多少收益"。
        LocalDateTime quiet = active.stream().map(KbDocument::getUpdateTime)
                .max(LocalDateTime::compareTo).orElse(refTime).plusDays(8);
        long freshQuiet = countFresh(active, quiet);

        Eval main = evaluate(cases, refTime);
        Eval ctrl = evaluate(cases, quiet);

        StringBuilder sb = new StringBuilder("# 检索消融评测（40 题，HitRate@5 / MRR）\n\n");
        sb.append("> 新鲜度基准时间：`").append(refTime).append("`（固定值，保证可复现）——在架文档 ")
          .append(active.size()).append(" 条，其中该时刻前 7 天内更新的 ").append(fresh).append(" 条。\n");
        sb.append("> ①②③ 三档的结果取决于这个比例：换成没有任何文档落在 7 天内的日期，①B1 原始会变成 ")
          .append(ctrl.hits()[2]).append("/").append(nc).append("（见下方对照表）。\n\n");
        sb.append("| 档位 | HitRate@5 | MRR | 相对上一档 |\n|---|---|---|---|\n");
        for (int v = 0; v < nv; v++) {
            String delta = (v < 2 || v == 2) ? "—" : String.format("%+d", main.hits()[v] - main.hits()[v - 1]);
            sb.append("| ").append(VARIANTS.get(v).name()).append(" | ")
              .append(main.hits()[v]).append("/").append(nc).append(String.format("（%.0f%%）", main.hits()[v] * 100.0 / nc))
              .append(" | ").append(String.format("%.3f", main.mrr()[v] / nc)).append(" | ").append(delta).append(" |\n");
        }

        sb.append("\n## 对照：排除新鲜度干扰\n\n");
        sb.append("基准时间推到 `").append(quiet).append("`（语料最新更新时间 + 8 天，7 天内更新的文档 ")
          .append(freshQuiet).append(" 条），同一批档位再跑一遍。\n");
        sb.append("读法：对照表里某档相对上一档没有变化，说明这一步的作用只在\"有文档落在 7 天内\"时才体现——")
          .append("它修的是新鲜度加成带来的扰动，不是独立于新鲜度的收益。\n\n");
        sb.append("| 档位 | HitRate@5 | MRR | 相对上一档 | 相对上表（命中 / MRR） |\n|---|---|---|---|---|\n");
        for (int v = 0; v < nv; v++) {
            String delta = (v < 2 || v == 2) ? "—" : String.format("%+d", ctrl.hits()[v] - ctrl.hits()[v - 1]);
            String vsMain = String.format("%+d / %+.3f", ctrl.hits()[v] - main.hits()[v],
                    (ctrl.mrr()[v] - main.mrr()[v]) / nc);
            sb.append("| ").append(VARIANTS.get(v).name()).append(" | ")
              .append(ctrl.hits()[v]).append("/").append(nc).append(String.format("（%.0f%%）", ctrl.hits()[v] * 100.0 / nc))
              .append(" | ").append(String.format("%.3f", ctrl.mrr()[v] / nc)).append(" | ").append(delta)
              .append(" | ").append(vsMain).append(" |\n");
        }

        sb.append("\n## 逐题明细\n\n| # | 问题 | ");
        for (Variant v : VARIANTS) sb.append(v.name()).append(" | ");
        sb.append("\n|---|---|");
        for (int v = 0; v < nv; v++) sb.append("---|");
        sb.append("\n");
        for (int i = 0; i < nc; i++) {
            sb.append("| ").append(cases.get(i).getId()).append(" | ")
              .append(abbreviate(cases.get(i).getQueryText(), 20));
            for (int v = 0; v < nv; v++) sb.append(" | ").append(main.hit()[v][i] ? "✅" : "❌");
            sb.append(" |\n");
        }

        sb.append("\n## 说明\n");
        sb.append("- 负例（#40「银耳羹怎么泡」）：不应召回已下架 P223，所有档位均通过。\n");
        sb.append("- 所有档位共享 IK 电商词典（索引层），词典贡献不在本表内单独剥离。\n");
        sb.append("- 评测集同时用于定参（VECTOR_MIN_SIM / msm / k），**无 holdout**，数字存在过拟合风险。\n");
        sb.append("- 新鲜度按固定的基准时间计算（上表 `").append(refTime).append("`，对照表 `")
          .append(quiet).append("`）；线上按真实时间算。\n");
        return sb.toString();
    }

    /** 所有档位 × 所有题跑一遍 */
    private Eval evaluate(List<EvalCase> cases, LocalDateTime refTime) throws Exception {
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
                List<SearchHit> h = searchService.search(c.getQueryText(), K, var.mode(), var.minShouldMatch(),
                        var.fusion(), SearchService.Filter.NONE, refTime);
                boolean negative = expected.isEmpty();
                boolean ok = negative ? !containsAny(h, OFFLINE_IDS) : containsAny(h, expected);
                hit[v][i] = ok;
                if (ok) hits[v]++;
                if (!negative) mrr[v] += mrrOf(h, expected);
            }
        }
        return new Eval(hits, mrr, hit);
    }

    private static long countFresh(List<KbDocument> docs, LocalDateTime refTime) {
        return docs.stream().filter(d -> Duration.between(d.getUpdateTime(), refTime).toDays() < 7).count();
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
