package com.rag.gen;

import com.rag.cache.QueryCacheService;
import com.rag.kb.KbDocument;
import com.rag.kb.KbDocumentMapper;
import com.rag.kb.SearchHit;
import com.rag.kb.SearchService;
import com.fasterxml.jackson.core.type.TypeReference;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 答案生成服务：检索 → 证据门控 → 取全文 → 构建 LLM 上下文 → 调模型 → 引用校验 → 降级兜底。
 *
 * 设计决策：
 * - 采集/查询用确定性代码（确定性的活交给代码），只有"生成自然语言回答"调 LLM
 * - 证据门控：证据不足时不调 LLM 直接返回"未找到"——省成本 + 防"证据不足硬答"的幻觉
 * - 引用校验：回答里的 [n] 必须指向真实 source；越界引用 = LLM 编造的来源，标记出来
 * - LLM 超时/异常 → 降级返回检索原文（用户至少能看到规则内容，不是空白页）
 */
@Service
public class AskService {

    private static final int TOP_K = 5;
    private static final int MAX_CONTENT_LEN = 300;
    private static final Duration LLM_TIMEOUT = Duration.ofSeconds(10);

    // 证据门控阈值：向量 Top1 相似度低于此值 且 关键词路也没命中 → 证据不足
    // 依据：40 题里期望文档的余弦 min=0.52 / median=0.715；负例「银耳羹怎么泡」Top1 仅 0.468
    private static final double EVIDENCE_MIN_SIM = 0.50;
    private static final Pattern CITATION = Pattern.compile("\\[(\\d+)\\]");

    private final SearchService searchService;
    private final KbDocumentMapper mapper;
    private final ChatModel model;
    private final QueryCacheService cache;

    public AskService(SearchService searchService,
                      KbDocumentMapper mapper,
                      QueryCacheService cache,
                      @Value("${deepseek.api-key}") String apiKey,
                      @Value("${deepseek.base-url}") String baseUrl) {
        this.searchService = searchService;
        this.mapper = mapper;
        this.cache = cache;
        this.model = OpenAiChatModel.builder()
                .apiKey(apiKey)
                .baseUrl(baseUrl)
                .modelName("deepseek-chat")
                .temperature(0.3)
                .timeout(LLM_TIMEOUT)
                .build();
    }

    public AskResult ask(String question) {
        // ① 先查缓存：命中直接返回（cacheHit=true，供压测观测）
        AskResult cached = cache.load("ask:" + question, new TypeReference<AskResult>() {});
        if (cached != null) {
            return new AskResult(cached.question(), cached.answer(), cached.sources(),
                    cached.degraded(), cached.degradationReason(), cached.latencyMs(), true, cached.evidence());
        }

        long t0 = System.currentTimeMillis();
        try {
            AskResult r = doAsk(question, t0);
            // ② 写缓存：证据不足/降级 60s（防穿透），正常 300s+随机（防雪崩）
            long ttl = (r.degraded() || r.sources().isEmpty())
                    ? 60 : 300 + ThreadLocalRandom.current().nextInt(0, 60);
            cache.store("ask:" + question, r, Duration.ofSeconds(ttl));
            return r;
        } catch (Exception e) {
            // 检索或 LLM 任一环节失败 → 降级（不能让异常裸飞成 500）
            return new AskResult(question, "服务暂时不可用，请稍后再试或联系人工客服。",
                    List.of(), true, "错误: " + e.getMessage(), System.currentTimeMillis() - t0, false,
                    new AskResult.Evidence(0, false, false, List.of(), List.of(), false));
        }
    }

    private AskResult doAsk(String question, long t0) throws Exception {
        // ① 检索
        List<SearchHit> hits = searchService.search(question, TOP_K);
        if (hits.isEmpty()) {
            return insufficient(question, t0, 0, false, "无检索结果");
        }

        // ② 证据门控：Top1 向量相似度低 且 关键词路没命中 Top1 → 证据不足，不调 LLM
        SearchHit top1 = hits.get(0);
        double top1Sim = top1.vectorSim() == null ? 0 : top1.vectorSim();
        boolean kwHit = top1.keywordRank() != null && top1.keywordRank() == 1;
        if (top1Sim < EVIDENCE_MIN_SIM && !kwHit) {
            return insufficient(question, t0, top1Sim, kwHit,
                    String.format("证据不足（Top1 相似度 %.2f < %.2f，且关键词未精确命中）", top1Sim, EVIDENCE_MIN_SIM));
        }

        // ③ 取全文（SearchHit 只有 id/title，生成需要 content）
        List<KbDocument> docs = hits.stream()
                .map(h -> mapper.findById(h.docId()))
                .filter(Objects::nonNull)
                .toList();

        // ④ 构建上下文 + 调 LLM
        String context = buildContext(docs);
        String prompt = buildPrompt(question, context, docs.size());
        List<AskResult.SourceRef> sources = docs.stream()
                .map(d -> new AskResult.SourceRef(d.getId(), d.getTitle())).toList();

        try {
            String answer = model.chat(prompt);
            long latency = System.currentTimeMillis() - t0;
            // ⑤ 引用校验：越界的 [n] 是编造的引用
            AskResult.Evidence ev = verifyCitations(answer, sources.size(), top1Sim, kwHit);
            return new AskResult(question, answer, sources, false, "", latency, false, ev);
        } catch (Exception e) {
            // 降级：LLM 不可用时返回检索原文，用户至少能看到规则内容
            String fallback = docs.stream()
                    .map(d -> "【" + d.getTitle() + "】" + abbreviate(d.getContent(), 200))
                    .collect(Collectors.joining("\n\n"));
            long latency = System.currentTimeMillis() - t0;
            return new AskResult(question, "（AI 暂不可用，以下为相关规则原文）\n" + fallback,
                    sources, true, "LLM 调用失败: " + e.getMessage(), latency, false,
                    new AskResult.Evidence(top1Sim, kwHit, true, List.of(), List.of(), false));
        }
    }

    private AskResult insufficient(String question, long t0, double top1Sim, boolean kwHit, String reason) {
        return new AskResult(question, "未找到相关信息，请换个说法或联系人工客服。",
                List.of(), true, reason, System.currentTimeMillis() - t0, false,
                new AskResult.Evidence(top1Sim, kwHit, false, List.of(), List.of(), false));
    }

    /** 引用校验：提取回答中的 [n]，越界（n > source 数 或 n < 1）的记为 invalid */
    static AskResult.Evidence verifyCitations(String answer, int sourceCount, double top1Sim, boolean kwHit) {
        List<Integer> citations = new ArrayList<>();
        List<Integer> invalid = new ArrayList<>();
        Matcher m = CITATION.matcher(answer);
        while (m.find()) {
            int n = Integer.parseInt(m.group(1));
            if (n >= 1 && n <= sourceCount) citations.add(n);
            else invalid.add(n);
        }
        boolean valid = !citations.isEmpty() && invalid.isEmpty();
        return new AskResult.Evidence(top1Sim, kwHit, true,
                List.copyOf(new LinkedHashSet<>(citations)), List.copyOf(new LinkedHashSet<>(invalid)), valid);
    }

    private String buildContext(List<KbDocument> docs) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < docs.size(); i++) {
            KbDocument d = docs.get(i);
            sb.append("[").append(i + 1).append("] ").append(d.getTitle()).append("\n");
            sb.append(abbreviate(d.getContent(), MAX_CONTENT_LEN)).append("\n\n");
        }
        return sb.toString();
    }

    private String buildPrompt(String question, String context, int sourceCount) {
        return "你是电商平台的知识助手。根据以下参考资料回答用户问题。\n"
             + "如果资料不足以回答，请明确说明。\n"
             + "回答中引用资料时使用 [编号] 标注来源，编号只能是 1 到 " + sourceCount + "。\n\n"
             + "参考资料：\n" + context + "\n\n"
             + "用户问题：" + question;
    }

    private static String abbreviate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
