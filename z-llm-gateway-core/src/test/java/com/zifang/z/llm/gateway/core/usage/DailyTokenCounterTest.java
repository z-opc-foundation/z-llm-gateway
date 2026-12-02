package com.zifang.z.llm.gateway.core.usage;

import com.zifang.z.llm.gateway.api.dto.ApiKey;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class DailyTokenCounterTest {

    private static ApiKey key(String id, long dailyLimit) {
        ApiKey k = new ApiKey();
        k.setId(id);
        k.setStatus("active");
        k.setDailyTokenLimit(dailyLimit);
        return k;
    }

    @Test
    public void limitReachedFlipsOnlyAfterAccumulation() {
        DailyTokenCounter counter = new DailyTokenCounter();
        ApiKey k = key("k1", 100L);
        assertFalse(counter.limitReached(k));
        counter.recordTokens("k1", 60);
        assertFalse("below limit must pass", counter.limitReached(k));
        counter.recordTokens("k1", 40);
        assertTrue("at limit must block subsequent requests", counter.limitReached(k));
        assertEquals(100L, counter.usedToday("k1"));
    }

    @Test
    public void noLimitMeansNeverBlocked() {
        DailyTokenCounter counter = new DailyTokenCounter();
        ApiKey k = key("k2", 0L);
        k.setDailyTokenLimit(null);
        counter.recordTokens("k2", 1_000_000);
        assertFalse(counter.limitReached(k));
    }

    @Test
    public void negativeLimitMeansUnlimited() {
        DailyTokenCounter counter = new DailyTokenCounter();
        ApiKey k = key("k3", -5L);
        counter.recordTokens("k3", 500);
        assertFalse(counter.limitReached(k));
    }

    @Test
    public void keysAreIsolated() {
        DailyTokenCounter counter = new DailyTokenCounter();
        counter.recordTokens("a", 10);
        counter.recordTokens("b", 20);
        assertEquals(10L, counter.usedToday("a"));
        assertEquals(20L, counter.usedToday("b"));
        assertEquals(0L, counter.usedToday("unknown"));
    }

    @Test
    public void nonPositiveTokensAreNotRecorded() {
        DailyTokenCounter counter = new DailyTokenCounter();
        counter.recordTokens("a", 0);
        counter.recordTokens("a", -5);
        assertEquals(0L, counter.usedToday("a"));
    }

    @Test
    public void storeIsConsultedForReads() {
        DailyTokenStore store = new InMemoryDailyTokenStore();
        DailyTokenCounter counter = new DailyTokenCounter(store);
        counter.recordTokens("k", 7);
        assertEquals(7L, store.get("k|" + todayKey()));
    }

    private static String todayKey() {
        return java.time.Instant.now().atZone(java.time.ZoneOffset.ofHours(8))
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd"));
    }
}
