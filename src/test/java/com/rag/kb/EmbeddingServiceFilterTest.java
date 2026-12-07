package com.rag.kb;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 向量路的前置过滤：过滤在算余弦之前生效，候选只在满足条件的文档里产生。
 * 会真实加载进程内的 BGE 模型（不联网、不需要 API key）。
 */
public class EmbeddingServiceFilterTest {

    private static KbDocument doc(String id, String docType, String category, String title, String content) {
        KbDocument d = new KbDocument();
        d.setId(id);
        d.setDocType(docType);
        d.setCategory(category);
        d.setTitle(title);
        d.setContent(content);
        return d;
    }

    private static EmbeddingService service() {
        EmbeddingService s = new EmbeddingService();
        s.indexDocuments(List.of(
                doc("R1", "PROMO_RULE", "价保", "价保规则", "下单后 7 天内商品降价，可申请补差价。"),
                doc("R2", "PROMO_RULE", "运费规则", "运费规则", "订单满 99 元包邮，否则收取 8 元运费。"),
                doc("P1", "PRODUCT", "数码配件", "无线耳机", "无线蓝牙耳机，支持主动降噪。")));
        return s;
    }

    private static List<String> ids(List<Map.Entry<String, Double>> recall) {
        return recall.stream().map(Map.Entry::getKey).collect(Collectors.toList());
    }

    @Test
    public void noFilter_recallsAllDocs() {
        assertEquals(3, service().recall("价保", 10).size());
    }

    @Test
    public void docTypeFilter_onlyReturnsThatType() {
        // R1、R2 都是规则，P1 是商品：按 docType 过滤后商品不出现，且过滤后仍按相似度排序
        List<String> r = ids(service().recall("价保", 10, SearchService.Filter.of("PROMO_RULE", null)));
        assertEquals(2, r.size());
        assertFalse(r.contains("P1"));
        assertEquals("R1", r.get(0));
    }

    @Test
    public void categoryFilter_onlyReturnsThatCategory() {
        List<String> r = ids(service().recall("价保", 10, SearchService.Filter.of(null, "数码配件")));
        assertEquals(List.of("P1"), r);
    }

    @Test
    public void k_isTakenAfterFiltering() {
        // k=1：过滤后的集合里只有 R2，所以取到的就是 R2。
        // 如果实现成"先取 Top1 再筛"，这里会得到空——这是前置过滤和后置过滤的区别
        List<String> r = ids(service().recall("价保", 1, SearchService.Filter.of(null, "运费规则")));
        assertEquals(List.of("R2"), r);
    }

    @Test
    public void unknownCategory_recallsNothing() {
        assertTrue(service().recall("价保", 10, SearchService.Filter.of(null, "不存在的分类")).isEmpty());
    }

    @Test
    public void removedDoc_isNotRecalled() {
        EmbeddingService s = service();
        s.removeSingle("R1");
        assertEquals(2, s.docCount());
        assertTrue(ids(s.recall("价保", 10, SearchService.Filter.of(null, "价保"))).isEmpty());
    }
}
