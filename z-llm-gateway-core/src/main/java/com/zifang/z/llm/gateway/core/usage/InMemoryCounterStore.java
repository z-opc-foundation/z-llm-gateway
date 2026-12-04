package com.zifang.z.llm.gateway.core.usage;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 进程内计数器 — 默认实现, 单实例部署用.
 *
 * <p>过期语义: 每次写操作顺带清理同键的过期时间戳 (惰性过期, 不起后台线程)。
 */
public class InMemoryCounterStore implements DistributedCounterStore {

    private static final class Entry {
        long value;
        long expireAtMs;
    }

    private final ConcurrentHashMap<String, Entry> counters = new ConcurrentHashMap<>();

    @Override
    public long increment(String key, long delta, long ttlSeconds) {
        if (key == null || key.isEmpty()) {
            return 0L;
        }
        Entry entry = counters.compute(key, (k, old) -> {
            long now = System.currentTimeMillis();
            Entry e = (old == null || old.expireAtMs <= now) ? new Entry() : old;
            e.value += delta;
            e.expireAtMs = now + Math.max(1L, ttlSeconds) * 1000L;
            return e;
        });
        return entry.value;
    }

    @Override
    public long decrement(String key, long ttlSeconds) {
        if (key == null || key.isEmpty()) {
            return 0L;
        }
        Entry entry = counters.compute(key, (k, old) -> {
            long now = System.currentTimeMillis();
            Entry e = (old == null || old.expireAtMs <= now) ? new Entry() : old;
            e.value = Math.max(0L, e.value - 1);
            e.expireAtMs = now + Math.max(1L, ttlSeconds) * 1000L;
            return e;
        });
        return entry.value;
    }

    @Override
    public long get(String key) {
        if (key == null || key.isEmpty()) {
            return 0L;
        }
        Entry entry = counters.get(key);
        if (entry == null || entry.expireAtMs <= System.currentTimeMillis()) {
            return 0L;
        }
        return entry.value;
    }

    /** 当前持有的键数 (控制面观测用). */
    public int size() {
        counters.entrySet().removeIf(e -> e.getValue().expireAtMs <= System.currentTimeMillis());
        return counters.size();
    }

    /** 只读快照 (控制面观测用). */
    public Map<String, Long> snapshot() {
        Map<String, Long> out = new java.util.LinkedHashMap<>();
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Entry> e : counters.entrySet()) {
            if (e.getValue().expireAtMs > now) {
                out.put(e.getKey(), e.getValue().value);
            }
        }
        return out;
    }
}
