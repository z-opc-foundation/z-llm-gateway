package com.zifang.z.llm.gateway.core.usage;

/**
 * 分布式计数器 SPI — 限流窗口桶 (RPM/TPM) 与并发占用的共享存储.
 *
 * <p>默认实现是进程内的 {@link InMemoryCounterStore}: 单实例部署语义完整, 但多实例部署时
 * 每个实例各记各的, 实际放行量是"配置值 × 实例数"。宿主提供共享实现 (如 z-cache) 后,
 * 限流口径在全集群范围内一致。
 *
 * <p>键的形状由调用方决定 (限流器用 {@code llm:rl:rpm:<keyId>:<窗口序号>} 这种带窗口号的键),
 * 实现方只管原子自增与过期。
 */
public interface DistributedCounterStore {

    /**
     * 原子自增并返回增量后的值; 首次创建时按 {@code ttlSeconds} 设置过期.
     *
     * <p>实现必须是原子的 (多实例并发下不能丢增量)。
     */
    long increment(String key, long delta, long ttlSeconds);

    /**
     * 原子自减 (释放并发占用), 返回扣减后的值; 键不存在时按 0 处理.
     */
    long decrement(String key, long ttlSeconds);

    /**
     * 读当前值; 键不存在返回 0.
     */
    long get(String key);
}
