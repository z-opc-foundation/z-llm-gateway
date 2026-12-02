package com.zifang.z.llm.gateway.core.usage;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 每日 token 计数的进程内实现.
 *
 * <p>单实例部署的默认形态; 旧日键由 {@link DailyTokenCounter} 在日翻转时清理.
 */
public class InMemoryDailyTokenStore implements DailyTokenStore {

    private final ConcurrentHashMap<String, AtomicLong> counters = new ConcurrentHashMap<>();

    @Override
    public long addAndGet(String bucketKey, long delta) {
        AtomicLong c = counters.computeIfAbsent(bucketKey, k -> new AtomicLong());
        return delta <= 0 ? c.get() : c.addAndGet(delta);
    }

    @Override
    public long get(String bucketKey) {
        AtomicLong c = counters.get(bucketKey);
        return c == null ? 0L : c.get();
    }

    @Override
    public void remove(String bucketKey) {
        counters.remove(bucketKey);
    }
}
