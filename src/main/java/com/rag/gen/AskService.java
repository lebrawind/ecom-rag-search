package com.rag.gen;

import com.rag.kb.KbDocument;
import com.rag.kb.KbDocumentMapper;
import com.rag.kb.SearchHit;
import com.rag.kb.SearchService;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import com.rag.cache.QueryCacheService;
import com.fasterxml.jackson.core.type.TypeReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 答案生成服务：检索 → 取全文 → 构建 LLM 上下文 → 调模型 → 降级兜底。
 *
 * 设计决策：
 * - 采集/查询用确定性代码（确定性的活交给代码），只有"生成自然语言回答"调 LLM
 * - LLM 超时/异常 → 降级返回检索原文（用户至少能看到规则内容，不是空白页）
 * - temperature=0.3（比裁决低：知识问答要稳定；比摘要高：回答自然）
 */
@Service
public class AskService {

    private static final int TOP_K = 5;
    private static final int MAX_CONTENT_LEN = 300;
    private static final Duration LLM_TIMEOUT = Duration.ofSeconds(10);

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
                    cached.degraded(), cached.degradationReason(), cached.latencyMs(), true);
        }

        long t0 = System.currentTimeMillis();
        try {
            AskResult r = doAsk(question, t0);
            // ② 写缓存：空结果/降级 60s（防穿透），正常 300s+随机（防雪崩）
            long ttl = (r.degraded() || r.sources().isEmpty())
                    ? 60 : 300 + ThreadLocalRandom.current().nextInt(0, 60);
            cache.store("ask:" + question, r, Duration.ofSeconds(ttl));
            return r;
        } catch (Exception e) {
            // 检索或 LLM 任一环节失败 → 降级（不能让异常裸飞成 500）
            return new AskResult(question, "服务暂时不可用，请稍后再试或联系人工客服。",
                    List.of(), true, "错误: " + e.getMessage(), System.currentTimeMillis() - t0, false);
        }
    }

    private AskResult doAsk(String question, long t0) throws Exception {
        // ① 检索
        List<SearchHit> hits = searchService.search(question, TOP_K);
        if (hits.isEmpty()) {
            return new AskResult(question, "未找到相关信息，请换个说法或联系人工客服。",
                    List.of(), true, "无检索结果", System.currentTimeMillis() - t0, false);
        }

        // ② 取全文（SearchHit 只有 id/title，生成需要 content）
        List<KbDocument> docs = hits.stream()
                .map(h -> mapper.findById(h.docId()))
                .filter(Objects::nonNull)
                .toList();

        // ③ 构建上下文 + 调 LLM
        String context = buildContext(docs);
        String prompt = buildPrompt(question, context);

        try {
            String answer = model.chat(prompt);
            long latency = System.currentTimeMillis() - t0;
            return new AskResult(question, answer,
                    docs.stream().map(d -> new AskResult.SourceRef(d.getId(), d.getTitle())).toList(),
                    false, "", latency, false);
        } catch (Exception e) {
            // 降级：LLM 不可用时返回检索原文，用户至少能看到规则内容
            String fallback = docs.stream()
                    .map(d -> "【" + d.getTitle() + "】" + abbreviate(d.getContent(), 200))
                    .collect(Collectors.joining("\n\n"));
            long latency = System.currentTimeMillis() - t0;
            return new AskResult(question, "（AI 暂不可用，以下为相关规则原文）\n" + fallback,
                    docs.stream().map(d -> new AskResult.SourceRef(d.getId(), d.getTitle())).toList(),
                    true, "LLM 调用失败: " + e.getMessage(), latency, false);
        }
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

    private String buildPrompt(String question, String context) {
        return "你是电商平台的知识助手。根据以下参考资料回答用户问题。\n"
             + "如果资料不足以回答，请明确说明。\n"
             + "回答中引用资料时使用 [编号] 标注来源。\n\n"
             + "参考资料：\n" + context + "\n\n"
             + "用户问题：" + question;
    }

    private static String abbreviate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}