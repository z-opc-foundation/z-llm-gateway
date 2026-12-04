package com.zifang.z.llm.gateway.core.usage;

/**
 * token 估算 — 网关没有各 vendor 的 tokenizer, 只能按字符形态近似.
 *
 * <p>固定"4 字符 = 1 token"的口径对中文严重低估: 一个汉字通常就是 1 个 token
 * (部分还要 2 个), 按 4 字符算会把中文请求的预算低估到四分之一, 调用方据此做
 * 预算判断就会失真。这里按字符形态分档:
 *
 * <ul>
 *   <li>CJK (汉字/假名/谚文) — 约 1 字 1 token</li>
 *   <li>其它非 ASCII (西里尔、希腊、emoji…) — 约 2 字符 1 token</li>
 *   <li>ASCII — 约 4 字符 1 token</li>
 * </ul>
 *
 * <p>这是估算不是精确计数, 与上游 usage 可能有出入; 对外仍以 estimate=true 明示。
 */
public final class TokenEstimator {

    private TokenEstimator() {
    }

    /** 估算一段文本的 token 数; null 视作 0. */
    public static long estimate(String text) {
        if (text == null || text.isEmpty()) {
            return 0L;
        }
        long cjk = 0;
        long wide = 0;
        long ascii = 0;
        int i = 0;
        int n = text.length();
        while (i < n) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (cp < 0x80) {
                ascii++;
            } else if (isCjk(cp)) {
                cjk++;
            } else {
                wide++;
            }
        }
        // 先各自取整再求和, 免得把"半个 token"在多段文本间反复四舍五入.
        return cjk + (wide + 1) / 2 + (ascii + 3) / 4;
    }

    /** 估算多段文本的 token 总数. */
    public static long estimateAll(Iterable<String> parts) {
        if (parts == null) {
            return 0L;
        }
        long total = 0L;
        for (String p : parts) {
            total += estimate(p);
        }
        return total;
    }

    /** 该码点是否按"一字一 token"计. */
    static boolean isCjk(int cp) {
        return (cp >= 0x4E00 && cp <= 0x9FFF)      // 基本汉字
                || (cp >= 0x3400 && cp <= 0x4DBF)   // 扩展 A
                || (cp >= 0x20000 && cp <= 0x2FA1F) // 扩展 B–F
                || (cp >= 0x3040 && cp <= 0x30FF)   // 平假名/片假名
                || (cp >= 0xAC00 && cp <= 0xD7AF)   // 谚文音节
                || (cp >= 0xF900 && cp <= 0xFAFF)   // 兼容汉字
                || (cp >= 0x3000 && cp <= 0x303F)   // CJK 标点
                || (cp >= 0xFF00 && cp <= 0xFFEF);  // 全角符号
    }
}
