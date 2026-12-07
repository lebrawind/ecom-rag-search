package com.rag.gen;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * AskResult 的缓存往返：Redis 里存的是 JSON。
 * 多了分段耗时/token 字段、且 record 多了一个 8 参构造器之后，Jackson 必须仍按规范构造器反序列化；
 * 加字段之前写入的旧缓存（没有这些字段）要能读成 0，而不是报错。
 */
public class AskResultJsonTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    public void roundTrip_keepsTimingAndTokens() throws Exception {
        AskResult r = new AskResult("价保多久", "15 天 [1]",
                List.of(new AskResult.SourceRef("R1", "价保规则")), false, "", 1200, false,
                new AskResult.Evidence(0.8, true, true, List.of(1), List.of(), true),
                110, 1000, 650, 40);
        AskResult back = mapper.readValue(mapper.writeValueAsString(r), AskResult.class);
        assertEquals(110, back.retrievalMs());
        assertEquals(1000, back.llmMs());
        assertEquals(650, back.inputTokens());
        assertEquals(40, back.outputTokens());
        assertEquals(List.of(1), back.evidence().citations());
        assertEquals("R1", back.sources().get(0).docId());
    }

    @Test
    public void jsonWithoutNewFields_readsAsZero() throws Exception {
        // 加字段之前写进 Redis 的缓存长这样（没有 retrievalMs 等四个字段）
        String old = "{\"question\":\"q\",\"answer\":\"a\",\"sources\":[],\"degraded\":true,"
                + "\"degradationReason\":\"证据不足\",\"latencyMs\":113,\"cacheHit\":false,"
                + "\"evidence\":{\"top1VectorSim\":0.47,\"keywordTop1Hit\":false,\"sufficient\":false,"
                + "\"citations\":[],\"invalidCitations\":[],\"citationValid\":false}}";
        AskResult back = mapper.readValue(old, AskResult.class);
        assertEquals(113, back.latencyMs());
        assertEquals(0, back.retrievalMs());
        assertEquals(0, back.llmMs());
        assertEquals(0, back.inputTokens());
        assertFalse(back.evidence().sufficient());
    }

    @Test
    public void tokenCapture_returnsZerosWhenNothingCaptured() {
        long[] usage = AskService.TokenCapture.take();
        assertArrayEquals(new long[]{0, 0}, usage, "没调模型时不能返回 null");
    }
}
