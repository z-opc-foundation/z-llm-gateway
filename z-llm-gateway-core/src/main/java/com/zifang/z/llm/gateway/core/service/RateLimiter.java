package com.zifang.z.llm.gateway.core.service;

import com.zifang.z.llm.gateway.api.dto.ApiKey;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import com.zifang.z.llm.gateway.core.usage.DailyTokenCounter;
import com.zifang.z.llm.gateway.core.usage.DistributedCounterStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 限流 — 每 ApiKey 维度同时限制 RPM / TPM / 并发数 / 每日 token.
 *
 * <p>RPM 此前已生效; TPM 只有记录没有拦截 (recordTokenUsage 全仓零调用点),
 * 现在改为: 请求前查窗口内已用量是否越过额度, 请求后把真实 usage 记进窗口.
 * 上游返回多少 token 就扣多少, 不做预估扣费.
 *
 * <p>并发数是新维度: 流式请求会长时间占住 servlet 线程, 只限 RPM 挡不住
 * 少量慢请求把线程池打满.
 *
 * <p>每日 token (ApiKey#dailyTokenLimit) 管的是自然日总量: 窗口口径挡毛刺,
 * 日口径挡"今天累计超支". 与 TPM 同为 actual 口径 — 越线的那次放行, 之后的请求拒绝.
 * 计数器可注入 (默认进程内), 多实例部署时换共享存储实现即可.
 *
 * <p>分布式场景下, 窗口桶与日计数后续接入 z-cache 原子计数器 / redis 即可替换实现.
 */
public class RateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RateLimiter.class);
    private static final long WINDOW_MS = 60_000L;
    /** 分布式计数的键前缀 (与网关其它键空间隔开). */
    private static final String KEY_PREFIX = "zllm:rl:";
    /** 窗口键的过期秒数: 给到窗口长度的两倍, 保证窗口内不被提前回收. */
    private static final long WINDOW_TTL_SEC = 120L;
    /** 并发占用的过期秒数: 长于上游读超时, 进程异常退出后计数能自行释放. */
    private static final long CONC_TTL_SEC = 600L;

    private final ConcurrentHashMap<String, ApiKeyBucket> buckets = new ConcurrentHashMap<>();
    private final boolean enabled;
    private final int maxConcurrent;
    /** 可选: 每日 token 计数器; 未注入时日闸不生效 (按 key 未配 dailyTokenLimit 同义). */
    private DailyTokenCounter dailyTokenCounter;
    /** 上次被拒是否因日闸 (Retry-After 语义切换用; 成功 acquire 时清零). */
    private final AtomicBoolean lastRejectDaily = new AtomicBoolean();
    /**
     * 可选: 分布式计数器. 注入后 RPM/TPM 窗口桶与并发占用改走共享存储,
     * 多实例部署时限流口径全集群一致; 未注入时退回进程内桶 (单实例语义完整).
     */
    private DistributedCounterStore counterStore;

    public RateLimiter(GatewayProperties properties) {
        this.enabled = properties.isRateLimitEnabled();
        this.maxConcurrent = properties.getMaxConcurrentRequests() == null
                ? 0 : properties.getMaxConcurrentRequests();
    }

    /** 注入每日 token 计数器 (starter 装配; 未注入时日闸关闭). */
    public void setDailyTokenCounter(DailyTokenCounter counter) {
        this.dailyTokenCounter = counter;
    }

    /** 注入分布式计数器 (多实例部署时由宿主提供 z-cache 等共享实现). */
    public void setCounterStore(DistributedCounterStore counterStore) {
        this.counterStore = counterStore;
    }

    /** 当前是否走分布式计数. */
    public boolean isDistributed() {
        return counterStore != null;
    }

    /** 请求进入前: 查 RPM 余量 + 窗口内 TPM 余量 + 并发余量. */
    public boolean tryAcquire(ApiKey key) {
        if (!enabled || key == null) return true;
        if (counterStore != null) {
            return tryAcquireDistributed(key);
        }
        ApiKeyBucket bucket = buckets.computeIfAbsent(key.getId(), k -> new ApiKeyBucket(key));
        return bucket.tryAcquire(key);
    }

    /**
     * 分布式口径的准入判定 — 计数全部落在共享存储上, 多实例看到的余量一致.
     *
     * <p>与进程内口径的差别只有一处: RPM 是"先自增再判超限", 超了再扣回去 ——
     * 共享存储上做"先查后增"会有竞态 (两个实例同时看到还有余量), 而 Redis 侧的
     * 自增是原子的。扣回去是为了保持"只记被放行的请求"这一既有语义。
     */
    private boolean tryAcquireDistributed(ApiKey key) {
        long now = System.currentTimeMillis();
        String slot = slot(now);
        boolean countedConcurrency = false;

        if (maxConcurrent > 0) {
            Long inFlight = safeIncrement(concKey(key.getId()), 1, CONC_TTL_SEC);
            if (inFlight != null) {
                if (inFlight > maxConcurrent) {
                    safeDecrement(concKey(key.getId()), CONC_TTL_SEC);
                    log.warn("Rate limited (concurrency, distributed): keyId={}, inFlight={}/{}",
                            key.getId(), inFlight, maxConcurrent);
                    return false;
                }
                countedConcurrency = true;
            }
        }
        if (key.getRequestsPerMinute() != null) {
            Long count = safeIncrement(rpmKey(key.getId(), slot), 1, WINDOW_TTL_SEC);
            if (count != null) {
                if (count > key.getRequestsPerMinute()) {
                    safeDecrement(rpmKey(key.getId(), slot), WINDOW_TTL_SEC);
                    log.warn("Rate limited (rpm, distributed): keyId={}, count={}/{}",
                            key.getId(), count, key.getRequestsPerMinute());
                    releaseConcurrency(key, countedConcurrency);
                    return false;
                }
            }
        }
        if (key.getTokensPerMinute() != null && key.getTokensPerMinute() > 0) {
            // TPM 记的是上游返回的真实用量, 请求开始时只能查当前水位 —— 与进程内口径同义.
            Long used = safeGet(tpmKey(key.getId(), slot));
            if (used != null && used >= key.getTokensPerMinute()) {
                log.warn("Rate limited (tpm, distributed): keyId={}, tokens={}/{}",
                        key.getId(), used, key.getTokensPerMinute());
                releaseConcurrency(key, countedConcurrency);
                return false;
            }
        }
        if (dailyTokenCounter != null && dailyTokenCounter.limitReached(key)) {
            lastRejectDaily.set(true);
            log.warn("Rate limited (daily tokens, distributed): keyId={}, usedToday={}, limit={}",
                    key.getId(), dailyTokenCounter.usedToday(key.getId()), key.getDailyTokenLimit());
            releaseConcurrency(key, countedConcurrency);
            return false;
        }
        lastRejectDaily.set(false);
        return true;
    }

    /**
     * 共享存储不可用时<b>放行</b> —— 限流是保护措施, 它的故障不该变成网关的可用性故障.
     *
     * <p>返回 null 表示"这一维度读不到, 不拦"; 具体实现 (如 z-cache 适配层) 也各自
     * 兜一层, 两层都在是为了让"自定义实现"和"官方实现"都有同样的失败语义。
     */
    private Long safeIncrement(String key, long delta, long ttlSeconds) {
        try {
            Long value = counterStore.increment(key, delta, ttlSeconds);
            return value == null ? Long.valueOf(0L) : value;
        } catch (Exception e) {
            log.warn("distributed counter increment failed (key={}), failing open: {}",
                    key, e.toString());
            return null;
        }
    }

    private void safeDecrement(String key, long ttlSeconds) {
        try {
            counterStore.decrement(key, ttlSeconds);
        } catch (Exception e) {
            log.warn("distributed counter decrement failed (key={}), ignored: {}",
                    key, e.toString());
        }
    }

    private Long safeGet(String key) {
        try {
            Long value = counterStore.get(key);
            return value == null ? Long.valueOf(0L) : value;
        } catch (Exception e) {
            log.warn("distributed counter get failed (key={}), failing open: {}", key, e.toString());
            return null;
        }
    }

    private void releaseConcurrency(ApiKey key, boolean counted) {
        if (counted && maxConcurrent > 0) {
            safeDecrement(concKey(key.getId()), CONC_TTL_SEC);
        }
    }

    private static String slot(long nowMs) {
        return Long.toString(nowMs / WINDOW_MS);
    }

    private static String rpmKey(String keyId, String slot) {
        return KEY_PREFIX + "rpm:" + keyId + ":" + slot;
    }

    private static String tpmKey(String keyId, String slot) {
        return KEY_PREFIX + "tpm:" + keyId + ":" + slot;
    }

    private static String concKey(String keyId) {
        return KEY_PREFIX + "conc:" + keyId;
    }

    /** 请求完成后: 把真实 token 用量计入当前窗口, 并累加每日计数. */
    public void recordTokenUsage(ApiKey key, long tokens) {
        if (!enabled || key == null || tokens <= 0) return;
        if (counterStore != null) {
            safeIncrement(tpmKey(key.getId(), slot(System.currentTimeMillis())),
                    tokens, WINDOW_TTL_SEC);
            if (dailyTokenCounter != null) {
                dailyTokenCounter.recordTokens(key.getId(), tokens);
            }
            return;
        }
        // 必须是 computeIfAbsent: 用 get() 的话, 记账就依赖于"限流是否先见过这个 key",
        // 绕开 controller 直接调 service 的调用方 (admin / 批处理) 用量会被静默丢掉, TPM 永不生效.
        ApiKeyBucket bucket = buckets.computeIfAbsent(key.getId(), k -> new ApiKeyBucket(key));
        bucket.addTokens(tokens);
        if (dailyTokenCounter != null) {
            dailyTokenCounter.recordTokens(key.getId(), tokens);
        }
    }

    /** 该 key 当日已用 token (无计数器或无记录时为 0) — 控制面对账用. */
    public long dailyTokensUsed(String keyId) {
        return dailyTokenCounter == null || keyId == null ? 0L : dailyTokenCounter.usedToday(keyId);
    }

    public void release(ApiKey key) {
        if (!enabled || key == null) return;
        if (counterStore != null) {
            if (maxConcurrent > 0) {
                safeDecrement(concKey(key.getId()), CONC_TTL_SEC);
            }
            return;
        }
        ApiKeyBucket bucket = buckets.get(key.getId());
        if (bucket != null) {
            bucket.release();
        }
    }

    /** 距离当前限制重置还有多久 (ms), 用于 Retry-After 头: 分钟窗口按窗口界, 日闸按次日零点. */
    public long retryAfterMs(ApiKey key) {
        if (!enabled || key == null) return 0L;
        if (counterStore != null) {
            if (lastRejectDaily.get() && dailyTokenCounter != null) {
                return dailyTokenCounter.millisUntilNextDay();
            }
            long elapsed = System.currentTimeMillis() % WINDOW_MS;
            return Math.max(0L, WINDOW_MS - elapsed);
        }
        ApiKeyBucket bucket = buckets.get(key.getId());
        if (bucket == null) return 0L;
        if (lastRejectDaily.get() && dailyTokenCounter != null) {
            return dailyTokenCounter.millisUntilNextDay();
        }
        return bucket.retryAfterMs();
    }

    public int activeBuckets() {
        return buckets.size();
    }

    public List<String> snapshot() {
        return Collections.unmodifiableList(new ArrayList<>(buckets.keySet()));
    }

    public Map<String, Object> detail(String keyId) {
        ApiKeyBucket bucket = buckets.get(keyId);
        Map<String, Object> out = new LinkedHashMap<>();
        if (bucket == null) {
            return out;
        }
        out.putAll(bucket.snapshot());
        return out;
    }

    private final class ApiKeyBucket {
        final Integer rpmLimit;
        final Long tpmLimit;
        long windowStartMs;
        int reqCount;
        long tokenCount;
        final AtomicInteger inFlight = new AtomicInteger();

        ApiKeyBucket(ApiKey key) {
            this.rpmLimit = key.getRequestsPerMinute();
            this.tpmLimit = key.getTokensPerMinute();
            this.windowStartMs = System.currentTimeMillis();
        }

        synchronized boolean tryAcquire(ApiKey key) {
            long now = System.currentTimeMillis();
            if (now - windowStartMs >= WINDOW_MS) {
                reqCount = 0;
                tokenCount = 0;
                windowStartMs = now;
            }
            if (maxConcurrent > 0 && inFlight.get() >= maxConcurrent) {
                log.warn("Rate limited (concurrency): keyId={}, inFlight={}/{}",
                        key.getId(), inFlight.get(), maxConcurrent);
                return false;
            }
            if (rpmLimit != null && reqCount >= rpmLimit) {
                log.warn("Rate limited (rpm): keyId={}, count={}/{}", key.getId(), reqCount, rpmLimit);
                return false;
            }
            if (tpmLimit != null && tpmLimit > 0 && tokenCount >= tpmLimit) {
                log.warn("Rate limited (tpm): keyId={}, tokens={}/{}", key.getId(), tokenCount, tpmLimit);
                return false;
            }
            if (dailyTokenCounter != null && dailyTokenCounter.limitReached(key)) {
                lastRejectDaily.set(true);
                log.warn("Rate limited (daily tokens): keyId={}, usedToday={}, limit={}",
                        key.getId(), dailyTokenCounter.usedToday(key.getId()), key.getDailyTokenLimit());
                return false;
            }
            lastRejectDaily.set(false);
            reqCount++;
            if (maxConcurrent > 0) {
                inFlight.incrementAndGet();
            }
            return true;
        }

        synchronized void addTokens(long tokens) {
            tokenCount += tokens;
        }

        void release() {
            if (maxConcurrent > 0) {
                inFlight.decrementAndGet();
            }
        }

        synchronized long retryAfterMs() {
            long elapsed = System.currentTimeMillis() - windowStartMs;
            return Math.max(0L, WINDOW_MS - elapsed);
        }

        synchronized Map<String, Object> snapshot() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("rpmLimit", rpmLimit);
            m.put("tpmLimit", tpmLimit);
            m.put("requests", reqCount);
            m.put("tokens", tokenCount);
            m.put("inFlight", inFlight.get());
            m.put("windowResetInMs", retryAfterMs());
            return m;
        }
    }

    /** 限流桶快照 (含每日口径): keyId → 桶状态. */
    public Map<String, Map<String, Object>> snapshotDetail() {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map.Entry<String, ApiKeyBucket> e : buckets.entrySet()) {
            Map<String, Object> m = e.getValue().snapshot();
            if (dailyTokenCounter != null) {
                m.put("dailyTokensUsed", dailyTokenCounter.usedToday(e.getKey()));
            }
            out.put(e.getKey(), m);
        }
        return out;
    }
}
