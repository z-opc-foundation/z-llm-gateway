package com.zifang.z.llm.gateway.core.usage;

/**
 * 每日 token 计数的存储 SPI — 键为 "keyId|日键", 值为当日累计 token.
 *
 * <p>默认实现是进程内 {@link InMemoryDailyTokenStore}; 多实例部署时由宿主提供
 * 共享存储实现 (如 z-cache 原子计数) 覆盖 bean, 计数语义不变.
 */
public interface DailyTokenStore {

    /** 累加并返回累加后的值. */
    long addAndGet(String bucketKey, long delta);

    /** 读当前值; 不存在的键返回 0. */
    long get(String bucketKey);

    /** 删除一个键 (旧日键清理用). */
    void remove(String bucketKey);
}
