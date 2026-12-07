package com.rag.kb;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 元数据前置过滤的纯逻辑：归一化、匹配规则、缓存键后缀（不依赖 ES / 模型） */
public class SearchServiceFilterTest {

    @Test
    public void emptyInputs_meanNoFilter() {
        SearchService.Filter f = SearchService.Filter.of("", "   ");
        assertTrue(f.isEmpty());
        assertTrue(f.matches("PROMO_RULE", "价保"));
        assertTrue(f.matches(null, null), "不过滤时，没有元数据的文档也照常召回");
        assertEquals("", f.cacheSuffix(), "不过滤时缓存键后缀必须为空——与加过滤之前的缓存键一致");
    }

    @Test
    public void inputs_areNormalized() {
        SearchService.Filter f = SearchService.Filter.of(" promo_rule ", " 价保 ");
        assertEquals("PROMO_RULE", f.docType());
        assertEquals("价保", f.category());
    }

    @Test
    public void bothConditions_mustMatch() {
        SearchService.Filter f = SearchService.Filter.of("PROMO_RULE", "价保");
        assertTrue(f.matches("PROMO_RULE", "价保"));
        assertFalse(f.matches("PRODUCT", "价保"));
        assertFalse(f.matches("PROMO_RULE", "运费规则"));
    }

    @Test
    public void categoryOnly_doesNotLimitDocType() {
        SearchService.Filter f = SearchService.Filter.of(null, "价保");
        assertTrue(f.matches("PROMO_RULE", "价保"));
        assertTrue(f.matches("PRODUCT", "价保"));
        assertFalse(f.matches("PROMO_RULE", "预售定金"));
    }

    @Test
    public void docWithoutMetadata_isExcluded_onTheFilteredDimension() {
        // 在被过滤的维度上没有元数据的文档一律排除：宁可少召回，不可把别的业务线的内容放进来
        SearchService.Filter onlyDocType = SearchService.Filter.of("PROMO_RULE", null);
        assertFalse(onlyDocType.matches(null, "价保"));
        assertFalse(SearchService.Filter.of(null, "价保").matches("PROMO_RULE", null));
        // 没被过滤的维度不约束：只按 docType 过滤时，category 是什么（甚至没有）都无所谓
        assertTrue(onlyDocType.matches("PROMO_RULE", null));
    }

    @Test
    public void cacheSuffix_distinguishesFilters() {
        assertEquals("", SearchService.Filter.NONE.cacheSuffix());
        assertNotEquals("", SearchService.Filter.of(null, "价保").cacheSuffix());
        assertNotEquals(SearchService.Filter.of(null, "价保").cacheSuffix(),
                        SearchService.Filter.of(null, "运费规则").cacheSuffix());
    }
}
