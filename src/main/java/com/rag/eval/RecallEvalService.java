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

    /** 一档评测配置（degradeSigma>0 时：该档运行前给文档向量注入噪声、运行后全量重嵌恢复——退化模拟） */
    public record Variant(String name, SearchService.Mode mode, String minShouldMatch,
                          SearchService.Fusion fusion, double degradeSigma) {}

    /** 消融档位（累积叠加；末档为向量退化出险演示） */
    public static final List<Variant> VARIANTS = List.of(
            new Variant("向量单路", SearchService.Mode.VECTOR, "50%",
                    new SearchService.Fusion(20, 1.0, 0, 0, 0.0), 0.0),
            new Variant("关键词单路", SearchService.Mode.KEYWORD, "50%",
                    new SearchService.Fusion(20, 1.0, 0, 0, 0.0), 0.0),
            new Variant("①B1原始(k60等权+新鲜0.03)", SearchService.Mode.HYBRID, "0%",
                    SearchService.B1_ORIGINAL, 0.0),
            new Variant("②+msm50%", SearchService.Mode.HYBRID, "50%",
                    SearchService.B1_ORIGINAL, 0.0),
            new Variant("③+新鲜度修正0.003", SearchService.Mode.HYBRID, "50%",
                    new SearchService.Fusion(60, 1.0, 0.0, 0.003, 0.0), 0.0),
            new Variant("④+k20+kw×2", SearchService.Mode.HYBRID, "50%",
                    new SearchService.Fusion(20, 2.0, 0.0, 0.003, 0.0), 0.0),
            new Variant("⑤+向量阈值0.45", SearchService.Mode.HYBRID, "50%",
                    new SearchService.Fusion(20, 2.0, 0.0, 0.003, 0.45), 0.0),
            new Variant("⑥+冠军加成=生产", SearchService.Mode.HYBRID, "50%",
                    SearchService.DEFAULT, 0.0),
            new Variant("⑦向量退化σ=1（保险出险演示）", SearchService.Mode.VECTOR, "50%",
                    new SearchService.Fusion(20, 1.0, 0, 0, 0.0), 1.0)
    );

    /** 一次完整评测的结果：各档命中数、各档 MRR、逐题命中、逐题 MRR（分层报告用） */
    private record Eval(int[] hits, double[] mrr, boolean[][] hit, double[][] mrrCase) {}

    private final SearchService searchService;
    private final KbDocumentMapper mapper;
    private final com.rag.kb.EmbeddingService embeddingService;

    public RecallEvalService(SearchService searchService, KbDocumentMapper mapper,
                             com.rag.kb.EmbeddingService embeddingService) {
        this.searchService = searchService;
        this.mapper = mapper;
        this.embeddingService = embeddingService;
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

        StringBuilder sb = new StringBuilder("# 检索消融评测（").append(nc).append(" 题，HitRate@5 / MRR）\n\n");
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

        // 分层报告：按查询类型（qtype）分组——量化"每路各自的优势面"，支撑留/降/砍的决策
        sb.append("\n## 分层报告（按查询类型）\n\n");
        sb.append("> 分类标准：**TERM**=查询核心概念与文档术语重叠（关键词路有词面抓手）；**SEMANTIC**=口语概括改述，主要依赖向量匹配；**MIXED**=专名抓手与改述并存；**NEGATIVE**=负例（期望不召回已下架文档）。人工逐条标注，随评测集版本化（corpus/eval_cases.json）。\n");
        sb.append("> **注意：这是评测集自身的分布（TERM 29 / MIXED 9 / SEMANTIC 1），不代表线上真实业务分布**——线上各类型占比需要真实查询日志（演进项）。\n\n");
        List<String> qtypes = cases.stream().map(c -> c.getQtype() == null ? "未标注" : c.getQtype())
                .distinct().toList();
        sb.append("| 档位");
        for (String t : qtypes) {
            long n = cases.stream().filter(c -> t.equals(c.getQtype() == null ? "未标注" : c.getQtype())).count();
            sb.append(" | ").append(t).append("（n=").append(n).append("）");
        }
        sb.append(" |\n|---");
        for (int g = 0; g < qtypes.size(); g++) sb.append("---|");
        sb.append("\n");
        for (int v = 0; v < nv; v++) {
            sb.append("| ").append(VARIANTS.get(v).name());
            for (String t : qtypes) {
                int n = 0, h = 0;
                double m = 0;
                for (int i = 0; i < nc; i++) {
                    String t2 = cases.get(i).getQtype() == null ? "未标注" : cases.get(i).getQtype();
                    if (!t.equals(t2)) continue;
                    n++;
                    if (main.hit()[v][i]) h++;
                    m += main.mrrCase()[v][i];
                }
                if (t.equals("NEGATIVE")) {
                    sb.append(" | ").append(h).append("/").append(n).append("（未召回下架=对）");
                } else {
                    sb.append(" | ").append(h).append("/").append(n)
                      .append(String.format(" · MRR %.3f", n > 0 ? m / n : 0.0));
                }
            }
            sb.append(" |\n");
        }
        sb.append("\n读法：看**同一档位在不同类型上的落差**——关键词单路在 TERM 组、向量单路在 SEMANTIC/MIXED 组，")
          .append("分别量化两路各自的真实优势面；融合的价值 = 各组短板的互补程度。\n");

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
        sb.append("- 分层标注（qtype）回答\"关键词路在哪类查询上有真实优势\"——组内指标支撑留/降/砍的决策；评测集自身分布 ≠ 线上业务分布，线上占比需真实查询日志。\n");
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
        double[][] mrrCase = new double[nv][nc];
        for (int v = 0; v < nv; v++) {
            Variant var = VARIANTS.get(v);
            boolean degraded = var.degradeSigma() > 0;
            if (degraded) embeddingService.degradeVectors(var.degradeSigma());   // 出险演示：先退化再评测
            try {
                for (int i = 0; i < nc; i++) {
                    EvalCase c = cases.get(i);
                    Set<String> expected = expectedOf(c);
                    List<SearchHit> h = searchService.search(c.getQueryText(), K, var.mode(), var.minShouldMatch(),
                            var.fusion(), SearchService.Filter.NONE, refTime);
                    boolean negative = expected.isEmpty();
                    boolean ok = negative ? !containsAny(h, OFFLINE_IDS) : containsAny(h, expected);
                    hit[v][i] = ok;
                    if (ok) hits[v]++;
                    if (!negative) {
                        double m = mrrOf(h, expected);
                        mrr[v] += m;
                        mrrCase[v][i] = m;
                    }
                }
            } finally {
                if (degraded) embeddingService.indexDocuments(mapper.findActive());   // 全量重嵌恢复
            }
        }
        return new Eval(hits, mrr, hit, mrrCase);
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
