package com.rag.cache;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * 缓存键构造：规范化 + 哈希 + 版本指纹。
 *
 * 三层设计（对应"缓存键优化的三档"）：
 * ① normalize：trim / 全角转半角 / 小写 / 去标点与空白——消除"措辞噪声"导致的肤浅 miss。
 *    与售后 Agent 的 ToolGuard.canonical 同思想：规范化就是工程化地定义"什么算相同"。
 * ② sha256：定长键——消除长问题与特殊字符问题（原查询仍在 value 里，可追溯）。
 * ③ versionFingerprint：模型名+提示词模板的内容哈希进键——提示词或模型一改，缓存自动全失效。
 *    内容寻址思想（git blob hash 同源）；短 TTL 是它的"时间近似"：不知道改了什么，只知道过了 N 分钟可能过时。
 *
 * 语义级缓存（按相似度命中）**刻意不做**：规则问答的答案敏感于细节——差一个数字答案就完全不同，
 * 错配返回错误答案比 miss 危险；若未来要做，命中结果必须再过引用校验兜底。
 */
public final class CacheKeys {

    private CacheKeys() {}

    /** 查询规范化：全角 ASCII 转半角 → 小写 → 只保留字母数字（标点/空白一律丢弃） */
    public static String normalize(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        for (char c : raw.toCharArray()) {
            if (c >= 0xFF01 && c <= 0xFF5E) c = (char) (c - 0xFEE0);   // 全角标点/字母/数字 → 半角
            else if (c == 0x3000) c = ' ';                             // 全角空格
            if (Character.isLetterOrDigit(c)) sb.append(Character.toLowerCase(c));
        }
        return sb.toString().trim();
    }

    /** SHA-256 前 len 位十六进制（定长指纹） */
    public static String sha256(String s, int len) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d).substring(0, Math.min(len, d.length * 2));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /** 版本指纹：模型名 + 提示词模板的内容哈希——任一变化，缓存键整体变化（自动失效） */
    public static String versionFingerprint(String model, String promptTemplate) {
        return sha256(model + "|" + promptTemplate, 8);
    }
}
