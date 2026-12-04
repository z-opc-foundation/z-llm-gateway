package com.zifang.z.llm.gateway.core.usage;

import com.zifang.z.cache.client.ZCacheClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * z-cache 实现的每日 token 计数 — 多实例部署时"今天用了多少"要全集群一个口径.
 *
 * <p>键自带日号 (由 {@link DailyTokenCounter} 拼), 过期时间给到当日剩余秒数 + 一天的余量,
 * 跨天自然由缓存回收。
 *
 * <p>失败语义<b>放行</b>: 缓存不可达时当日额度检查退化为"不拦", 并打 warn 日志。
 */
public class ZCacheDailyTokenStore implements DailyTokenStore {

    private static final Logger log = LoggerFactory.getLogger(ZCacheDailyTokenStore.class);

    private final ZCacheClient client;
    /** 日键的过期秒数 (日切后自动回收). */
    private final long ttlSeconds;

    public ZCacheDailyTokenStore(ZCacheClient client, long ttlSeconds) {
        this.client = client;
        this.ttlSeconds = ttlSeconds;
    }

    @Override
    public long addAndGet(String bucketKey, long delta) {
        if (bucketKey == null || bucketKey.isEmpty() || client == null) {
            return 0L;
        }
        try {
            Long value = client.incrBy(bucketKey, delta);
            if (value == null) {
                return 0L;
            }
            Long ttl = client.ttl(bucketKey);
            if (ttl != null && ttl < 0) {
                client.expire(bucketKey, Math.max(60L, ttlSeconds));
            }
            return value;
        } catch (Exception e) {
            log.warn("z-cache daily token increment failed (key={}), failing open: {}",
                    bucketKey, e.toString());
            return 0L;
        }
    }

    @Override
    public long get(String bucketKey) {
        if (bucketKey == null || bucketKey.isEmpty() || client == null) {
            return 0L;
        }
        try {
            String raw = client.get(bucketKey);
            if (raw == null || raw.isEmpty()) {
                return 0L;
            }
            return Long.parseLong(raw.trim());
        } catch (Exception e) {
            log.warn("z-cache daily token get failed (key={}), failing open: {}",
                    bucketKey, e.toString());
            return 0L;
        }
    }

    @Override
    public void remove(String bucketKey) {
        if (bucketKey == null || bucketKey.isEmpty() || client == null) {
            return;
        }
        try {
            client.del(bucketKey);
        } catch (Exception e) {
            log.warn("z-cache daily token remove failed (key={}): {}", bucketKey, e.toString());
        }
    }
}
