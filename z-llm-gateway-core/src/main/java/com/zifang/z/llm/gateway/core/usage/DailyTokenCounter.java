package com.zifang.z.llm.gateway.core.usage;

import com.zifang.z.llm.gateway.api.dto.ApiKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 每日 token 计数器 — 按 ApiKey 维度累计"今天"用了多少 token, 供限流做日闸.
 *
 * <p>口径与 TPM 对齐: 记的是上游返回的真实 usage, 不做预估扣费, 因此越过上限的那次
 * 请求会被放行 (它发起时还不知道自己有多大), 之后同 key 的请求被拒绝. 这是全actual
 * 计量的固有语义, 换预估扣费会引入"扣了没用上要回冲"的复杂度, 不值.
 *
 * <p>自然日按 {@code Asia/Shanghai} 固定计算 (不随服务器时区漂移), 日键形如
 * {@code 20261202}; 跨天靠日键翻转自然重置, 无定时任务. 旧日键在访问时惰性清理.
 */
public class DailyTokenCounter {

    private static final Logger log = LoggerFactory.getLogger(DailyTokenCounter.class);
    private static final ZoneOffset ZONE = ZoneOffset.ofHours(8);
    private static final DateTimeFormatter DAY_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final DailyTokenStore store;
    /** bucketKey → 该键上一次被访问时的日键, 用于发现日翻转并清理旧键. */
    private final ConcurrentHashMap<String, String> lastSeenDay = new ConcurrentHashMap<>();

    public DailyTokenCounter() {
        this(new InMemoryDailyTokenStore());
    }

    public DailyTokenCounter(DailyTokenStore store) {
        this.store = store == null ? new InMemoryDailyTokenStore() : store;
    }

    /** 该 key 当日已用 token (日键不存在视为 0). */
    public long usedToday(String apiKeyId) {
        if (apiKeyId == null || apiKeyId.isEmpty()) {
            return 0L;
        }
        String bucket = bucketKey(apiKeyId);
        return store.get(bucket);
    }

    /**
     * 该 key 是否已达到每日上限 (达到 ⇒ 之后的请求被拒).
     *
     * <p>记录一次访问以便日翻转时清理旧计数; 上限未配置 (null/<=0) 恒为 false.
     */
    public boolean limitReached(ApiKey key) {
        if (key == null || key.getId() == null) {
            return false;
        }
        Long limit = key.getDailyTokenLimit();
        if (limit == null || limit <= 0) {
            return false;
        }
        String bucket = bucketKey(key.getId());
        long used = store.get(bucket);
        if (used == 0L) {
            cleanupIfRollover(key.getId(), bucket);
        }
        return used >= limit;
    }

    /** 累加真实 usage; 只记正数. */
    public void recordTokens(String apiKeyId, long tokens) {
        if (apiKeyId == null || apiKeyId.isEmpty() || tokens <= 0) {
            return;
        }
        String bucket = bucketKey(apiKeyId);
        store.addAndGet(bucket, tokens);
        cleanupIfRollover(apiKeyId, bucket);
    }

    /** 距离下一个自然日 (Asia/Shanghai) 还有多少毫秒 — 日闸拒绝时作 Retry-After. */
    public long millisUntilNextDay() {
        ZonedDateTime now = Instant.now().atZone(ZONE);
        ZonedDateTime nextMidnight = now.toLocalDate().plusDays(1).atStartOfDay(ZONE);
        return Math.max(1000L, nextMidnight.toInstant().toEpochMilli() - System.currentTimeMillis());
    }

    private String bucketKey(String apiKeyId) {
        return apiKeyId + "|" + dayKey();
    }

    private static String dayKey() {
        return Instant.now().atZone(ZONE).format(DAY_FORMAT);
    }

    /**
     * 日翻转清理: 该 key 上次访问是昨天 (或更早) 时, 删掉它上一日的计数键.
     *
     * <p>只对内存实现有意义 (共享存储用 TTL 自理), 判据是 lastSeenDay 里的旧日键.
     */
    private void cleanupIfRollover(String apiKeyId, String currentBucket) {
        String prev = lastSeenDay.put(apiKeyId, currentBucket);
        if (prev != null && !prev.equals(currentBucket)) {
            store.remove(prev);
            if (log.isDebugEnabled()) {
                log.debug("daily token counter rolled over for key {}: {} -> {}", apiKeyId, prev, currentBucket);
            }
        }
    }
}
