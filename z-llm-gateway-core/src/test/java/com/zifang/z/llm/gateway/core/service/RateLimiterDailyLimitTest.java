package com.zifang.z.llm.gateway.core.service;

import com.zifang.z.llm.gateway.api.dto.ApiKey;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import com.zifang.z.llm.gateway.core.usage.DailyTokenCounter;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 日闸: tryAcquire 预检 / recordTokenUsage 累加 / Retry-After 语义切换. */
public class RateLimiterDailyLimitTest {

    private GatewayProperties props;
    private DailyTokenCounter counter;
    private RateLimiter limiter;
    private ApiKey key;

    @Before
    public void setUp() {
        props = new GatewayProperties();
        counter = new DailyTokenCounter();
        limiter = new RateLimiter(props);
        limiter.setDailyTokenCounter(counter);
        key = new ApiKey();
        key.setId("k-daily");
        key.setKey("sk-daily");
        key.setStatus("active");
        key.setDailyTokenLimit(100L);
    }

    @Test
    public void dailyLimitBlocksSubsequentRequestsAfterBudgetBurned() {
        assertTrue(limiter.tryAcquire(key));
        limiter.recordTokenUsage(key, 100);
        assertEquals(100L, limiter.dailyTokensUsed("k-daily"));
        assertFalse("budget exactly burned must block the next request", limiter.tryAcquire(key));
    }

    @Test
    public void dailyRejectionRetryAfterPointsToNextDay() {
        limiter.recordTokenUsage(key, 100);
        assertFalse(limiter.tryAcquire(key));
        long wait = limiter.retryAfterMs(key);
        // 距下一个自然日 (Asia/Shanghai) 至多 24h; 分钟窗口早已重置 (60s), 所以只可能是日语义.
        assertTrue("daily rejection must not return a sub-minute window wait, got " + wait,
                wait > 60_000L);
    }

    @Test
    public void windowRejectionRetryAfterStaysMinuteBound() {
        key.setTokensPerMinute(10L);
        key.setDailyTokenLimit(null);
        limiter.recordTokenUsage(key, 10);
        assertFalse(limiter.tryAcquire(key));
        long wait = limiter.retryAfterMs(key);
        assertTrue("minute-window rejection must stay within the window, got " + wait,
                wait <= 60_000L);
    }

    @Test
    public void noCounterMeansDailyGateOff() {
        RateLimiter bare = new RateLimiter(props);
        assertTrue(bare.tryAcquire(key));
        bare.recordTokenUsage(key, 100_000);
        assertTrue("without a counter the daily gate must not exist", bare.tryAcquire(key));
        assertEquals(0L, bare.dailyTokensUsed("k-daily"));
    }

    @Test
    public void unlimitedKeyNeverBlockedByDailyGate() {
        key.setDailyTokenLimit(null);
        for (int i = 0; i < 5; i++) {
            assertTrue(limiter.tryAcquire(key));
            limiter.recordTokenUsage(key, 10_000);
        }
        assertTrue(limiter.tryAcquire(key));
    }

    @Test
    public void disabledRateLimitingBypassesEverything() {
        props.setRateLimitEnabled(false);
        RateLimiter off = new RateLimiter(props);
        off.setDailyTokenCounter(counter);
        assertTrue(off.tryAcquire(key));
        off.recordTokenUsage(key, 500);
        assertEquals("disabled limiter must not feed the counter", 0L, counter.usedToday("k-daily"));
    }
}
