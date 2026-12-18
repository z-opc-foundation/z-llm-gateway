package com.zifang.z.llm.gateway.core.usage;

import com.zifang.util.text.token.TokenEstimator;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * token 估算 — 固定"4 字符 = 1 token"对中文严重低估, 必须按字符形态分档.
 */
public class TokenEstimatorTest {

    @Test
    public void asciiIsFourCharsPerToken() {
        assertEquals(1L, TokenEstimator.estimate("abcd"));
        assertEquals(2L, TokenEstimator.estimate("abcdefgh"));
        assertEquals(0L, TokenEstimator.estimate(""));
        assertEquals(0L, TokenEstimator.estimate(null));
    }

    @Test
    public void chineseIsRoughlyOneTokenPerChar() {
        String chinese = "今天天气不错";
        long tokens = TokenEstimator.estimate(chinese);
        assertEquals("中文按一字一 token 估", chinese.length(), tokens);
    }

    @Test
    public void chineseIsNotUnderestimated() {
        // 旧口径: 6 个汉字 -> ceil(6/4)=2 token, 严重低估.
        String chinese = "今天天气不错";
        long oldStyle = (long) Math.ceil(chinese.length() / 4.0);
        long now = TokenEstimator.estimate(chinese);
        assertTrue("中文估算必须高于旧的固定 4 字符口径: old=" + oldStyle + " now=" + now,
                now > oldStyle);
    }

    @Test
    public void mixedTextCountsBothWays() {
        // "你好ab" = 2 个汉字 + 2 个 ASCII => 2 + ceil(2/4)=1 => 3
        assertEquals(3L, TokenEstimator.estimate("你好ab"));
    }

    @Test
    public void fullWidthPunctuationCountsAsCjk() {
        assertEquals(2L, TokenEstimator.estimate("，。"));
    }

    @Test
    public void surrogatePairIsOneChar() {
        // emoji (U+1F600) 属非 CJK 的宽字符 => 1 token
        assertEquals(1L, TokenEstimator.estimate("😀"));
    }

    @Test
    public void estimateAllSumsParts() {
        assertEquals(3L, TokenEstimator.estimateAll(java.util.Arrays.asList("abcd", "你好")));
        assertEquals(0L, TokenEstimator.estimateAll(null));
    }
}
