package com.zifang.z.llm.gateway.core.service;

import com.zifang.z.llm.gateway.api.dto.ApiKey;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import com.zifang.z.llm.gateway.core.usage.DailyTokenCounter;
import com.zifang.z.llm.gateway.core.usage.DailyTokenStore;
import com.zifang.z.llm.gateway.core.usage.DistributedCounterStore;
import org.junit.Test;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 分布式限流口径 — 计数落在共享存储上时, 多实例看到的余量必须一致.
 *
 * <p>这里用内存版共享存储模拟"另一个实例": 两个限流器共用同一个 store,
 * 第二个限流器必须看到第一个已经用掉的额度。
 */
public class RateLimiterDistributedTest {

    /** 共享计数存储 (模拟 z-cache). */
    private static class SharedStore implements DistributedCounterStore {
        private final Map<String, Long> values = new ConcurrentHashMap<>();

        @Override
        public long increment(String key, long delta, long ttlSeconds) {
            return values.merge(key, delta, Long::sum);
        }

        @Override
        public long decrement(String key, long ttlSeconds) {
            return values.merge(key, -1L, (a, b) -> Math.max(0L, a + b));
        }

        @Override
        public long get(String key) {
            return values.getOrDefault(key, 0L);
        }
    }

    private GatewayProperties props(int maxConcurrent) {
        GatewayProperties p = new GatewayProperties();
        p.setRateLimitEnabled(true);
        p.setMaxConcurrentRequests(maxConcurrent);
        return p;
    }

    private ApiKey key(String id, Integer rpm, Long tpm) {
        ApiKey k = new ApiKey();
        k.setId(id);
        k.setKey("sk-" + id);
        k.setStatus("active");
        k.setRequestsPerMinute(rpm);
        k.setTokensPerMinute(tpm);
        return k;
    }

    @Test
    public void rpmBudgetIsSharedAcrossLimiters() {
        SharedStore store = new SharedStore();
        RateLimiter first = new RateLimiter(props(0));
        first.setCounterStore(store);
        RateLimiter second = new RateLimiter(props(0));
        second.setCounterStore(store);

        ApiKey k = key("k1", 2, null);
        assertTrue(first.tryAcquire(k));
        assertTrue(first.tryAcquire(k));
        assertFalse("第二个实例必须看到已被用掉的额度", second.tryAcquire(k));
    }

    @Test
    public void rejectedRequestDoesNotBurnBudget() {
        SharedStore store = new SharedStore();
        RateLimiter limiter = new RateLimiter(props(0));
        limiter.setCounterStore(store);
        ApiKey k = key("k1", 1, null);

        assertTrue(limiter.tryAcquire(k));
        assertFalse(limiter.tryAcquire(k));
        // 超限那次已扣回, 额度仍是 1 (与进程内口径一致: 只记被放行的请求).
        long rpm = store.get("zllm:rl:rpm:k1:" + windowSlot());
        assertEquals(1L, rpm);
    }

    @Test
    public void concurrencyIsSharedAndReleased() {
        SharedStore store = new SharedStore();
        RateLimiter first = new RateLimiter(props(1));
        first.setCounterStore(store);
        RateLimiter second = new RateLimiter(props(1));
        second.setCounterStore(store);

        ApiKey k = key("k1", null, null);
        assertTrue(first.tryAcquire(k));
        assertFalse("并发额度跨实例共享", second.tryAcquire(k));

        first.release(k);
        assertTrue("释放后另一个实例可以进来", second.tryAcquire(k));
    }

    @Test
    public void tpmIsCheckedAgainstSharedUsage() {
        SharedStore store = new SharedStore();
        RateLimiter first = new RateLimiter(props(0));
        first.setCounterStore(store);
        RateLimiter second = new RateLimiter(props(0));
        second.setCounterStore(store);

        ApiKey k = key("k1", null, 100L);
        assertTrue(first.tryAcquire(k));
        first.recordTokenUsage(k, 100L);
        assertFalse("TPM 用量跨实例可见", second.tryAcquire(k));
    }

    @Test
    public void dailyLimitIsSharedThroughDailyTokenStore() {
        SharedStore store = new SharedStore();
        DailyTokenStore daily = new DailyTokenStore() {
            private final Map<String, Long> values = new ConcurrentHashMap<>();

            @Override
            public long addAndGet(String bucketKey, long delta) {
                return values.merge(bucketKey, delta, Long::sum);
            }

            @Override
            public long get(String bucketKey) {
                return values.getOrDefault(bucketKey, 0L);
            }

            @Override
            public void remove(String bucketKey) {
                values.remove(bucketKey);
            }
        };
        DailyTokenCounter counter = new DailyTokenCounter(daily);

        RateLimiter first = new RateLimiter(props(0));
        first.setCounterStore(store);
        first.setDailyTokenCounter(counter);
        RateLimiter second = new RateLimiter(props(0));
        second.setCounterStore(store);
        second.setDailyTokenCounter(counter);

        ApiKey k = key("k1", null, null);
        k.setDailyTokenLimit(50L);
        assertTrue(first.tryAcquire(k));
        first.recordTokenUsage(k, 50L);
        assertFalse("日额度跨实例一致", second.tryAcquire(k));
    }

    @Test
    public void counterStoreFailureFailsOpen() {
        DistributedCounterStore broken = new DistributedCounterStore() {
            @Override
            public long increment(String key, long delta, long ttlSeconds) {
                throw new RuntimeException("cache down");
            }

            @Override
            public long decrement(String key, long ttlSeconds) {
                throw new RuntimeException("cache down");
            }

            @Override
            public long get(String key) {
                throw new RuntimeException("cache down");
            }
        };
        RateLimiter limiter = new RateLimiter(props(0));
        limiter.setCounterStore(broken);
        ApiKey k = key("k1", 1, 10L);
        // 共享存储故障时不得把网关打死 — 限流退化为不拦.
        assertTrue(limiter.tryAcquire(k));
    }

    @Test
    public void distributedModeIsReported() {
        RateLimiter limiter = new RateLimiter(props(0));
        assertFalse(limiter.isDistributed());
        limiter.setCounterStore(new SharedStore());
        assertTrue(limiter.isDistributed());
    }

    @Test
    public void memoryModeRemainsDefault() {
        RateLimiter limiter = new RateLimiter(props(0));
        ApiKey k = key("k1", 1, null);
        assertTrue(limiter.tryAcquire(k));
        assertFalse(limiter.tryAcquire(k));
        AtomicInteger ignored = new AtomicInteger();
        assertEquals(0, ignored.get());
    }

    private static String windowSlot() {
        return Long.toString(System.currentTimeMillis() / 60_000L);
    }
}
