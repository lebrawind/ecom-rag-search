package com.rag.cache;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** 缓存键三件套的行为锁定：规范化消噪声、哈希稳定且可区分、版本指纹随内容变 */
class CacheKeysTest {

    @Test
    void 规范化消除措辞噪声() {
        // 语义相同、表层不同的三种写法 → 同一个键
        assertEquals(CacheKeys.normalize("价保怎么申请"), CacheKeys.normalize(" 价保？怎么申请！！ "));
        assertEquals(CacheKeys.normalize("价保怎么申请"), CacheKeys.normalize("价保　怎么申请"));   // 全角空格
        assertEquals(CacheKeys.normalize("How To Refund"), CacheKeys.normalize("how  to refund")); // 大小写+多空格
        assertEquals("价保怎么申请", CacheKeys.normalize("价保？怎么申请"));
    }

    @Test
    void 哈希稳定且可区分() {
        String a = CacheKeys.sha256(CacheKeys.normalize("价保怎么申请"), 16);
        assertEquals(16, a.length());
        assertEquals(a, CacheKeys.sha256(CacheKeys.normalize("价保？怎么申请"), 16));   // 归一化后哈希一致
        assertNotEquals(a, CacheKeys.sha256(CacheKeys.normalize("怎么申请价保"), 16));  // 语序不同≠同键（语义缓存不做的原因）
    }

    @Test
    void 版本指纹随提示词或模型变化() {
        String prompt = "你是电商平台的知识助手。";
        String fp = CacheKeys.versionFingerprint("deepseek-chat", prompt);
        assertEquals(8, fp.length());
        assertEquals(fp, CacheKeys.versionFingerprint("deepseek-chat", prompt));          // 稳定
        assertNotEquals(fp, CacheKeys.versionFingerprint("deepseek-chat", prompt + "\n新增一条规则")); // 提示词改一字→指纹变
        assertNotEquals(fp, CacheKeys.versionFingerprint("deepseek-reasoner", prompt));   // 模型换→指纹变
    }
}
