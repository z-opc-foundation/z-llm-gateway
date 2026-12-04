package com.zifang.z.llm.gateway.core.usage;

import com.zifang.z.cache.client.ZCacheClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * z-cache 实现的分布式计数器 — 多实例部署时让限流口径在全集群一致.
 *
 * <p>用 z-cache 的原子 INCRBY/DECRBY + EXPIRE: 窗口桶的键自带窗口序号, 过期时间给到
 * 窗口长度的一倍, 旧窗口的键由缓存自己回收。
 *
 * <p>失败语义一律<b>放行</b>: z-cache 不可达时限流退化为"不拦", 而不是把整个网关打挂 ——
 * 限流是保护措施, 它的故障不该变成可用性故障。放行时打 warn 日志, 便于发现。
 */
public class ZCacheCounterStore implements DistributedCounterStore {

    private static final Logger log = LoggerFactory.getLogger(ZCacheCounterStore.class);

    private final ZCacheClient client;

    public ZCacheCounterStore(ZCacheClient client) {
        this.client = client;
    }

    @Override
    public long increment(String key, long delta, long ttlSeconds) {
        if (key == null || key.isEmpty() || client == null) {
            return 0L;
        }
        try {
            Long value = client.incrBy(key, delta);
            if (value == null) {
                return 0L;
            }
            // 首次创建时才需要设过期; 已有 TTL 时重复设置会顺延窗口, 这里用"TTL 缺失才补"的写法:
            // Redis 的 TTL 为 -1 表示无过期, -2 表示键不存在.
            Long ttl = client.ttl(key);
            if (ttl != null && ttl < 0) {
                client.expire(key, Math.max(1L, ttlSeconds));
            }
            return value;
        } catch (Exception e) {
            log.warn("z-cache increment failed (key={}), failing open: {}", key, e.toString());
            return 0L;
        }
    }

    @Override
    public long decrement(String key, long ttlSeconds) {
        if (key == null || key.isEmpty() || client == null) {
            return 0L;
        }
        try {
            Long value = client.decrBy(key, 1);
            return value == null ? 0L : Math.max(0L, value);
        } catch (Exception e) {
            log.warn("z-cache decrement failed (key={}), failing open: {}", key, e.toString());
            return 0L;
        }
    }

    @Override
    public long get(String key) {
        if (key == null || key.isEmpty() || client == null) {
            return 0L;
        }
        try {
            String raw = client.get(key);
            if (raw == null || raw.isEmpty()) {
                return 0L;
            }
            return Long.parseLong(raw.trim());
        } catch (Exception e) {
            log.warn("z-cache get failed (key={}), failing open: {}", key, e.toString());
            return 0L;
        }
    }
}
