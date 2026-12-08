package com.zifang.z.llm.gateway.core.usage;

import java.util.Objects;

/**
 * 一次解析命中的有效价 — 已含折扣, 供计费直接使用.
 *
 * <p>价格口径 (每百万 token):
 * <ul>
 *   <li>输入价 / 输出价 / 图片输入价 (可选) — 基础三价;</li>
 *   <li>缓存命中价 (可选, null = 缓存命中部分免费) / 缓存写回价 (可选, null = 回落输入价,
 *       缓存写入绝不按 0 计);</li>
 *   <li>忙时四价 (可选) — 输入/输出/缓存命中/缓存写回的忙时段价; 全部为空 = 该模型不分档,
 *       部分为空 = 逐字段回落实时价 (忙时价缺哪档就落回基础价).</li>
 * </ul>
 * 折扣作用于所有价 (售价 = 标价 × 折扣).
 *
 * <p>{@code version} 是标价版本号: DB 管理价的版本自增, 静态配置价为 0, 计入调用明细供调价对账.
 */
public final class ResolvedPrice {

    private final double promptPerMillion;
    private final double completionPerMillion;
    /** null = 未单列图片输入价, 按 prompt 价计. */
    private final Double imageInputPerMillion;
    /** null = 缓存命中部分免费 (配了才计). */
    private final Double cacheReadPerMillion;
    /** null = 回落输入价. */
    private final Double cacheWritePerMillion;
    /** 忙时输入价; null = 不分档或逐字段回落. */
    private final Double peakInputPerMillion;
    private final Double peakOutputPerMillion;
    private final Double peakCacheReadPerMillion;
    private final Double peakCacheWritePerMillion;
    /** null 或 1.0 = 无折扣. */
    private final Double discount;
    private final long version;

    public ResolvedPrice(double promptPerMillion, double completionPerMillion,
                         Double imageInputPerMillion, Double discount, long version) {
        this(promptPerMillion, completionPerMillion, imageInputPerMillion,
                null, null, null, null, null, null, discount, version);
    }

    public ResolvedPrice(double promptPerMillion, double completionPerMillion,
                         Double imageInputPerMillion,
                         Double cacheReadPerMillion, Double cacheWritePerMillion,
                         Double peakInputPerMillion, Double peakOutputPerMillion,
                         Double peakCacheReadPerMillion, Double peakCacheWritePerMillion,
                         Double discount, long version) {
        this.promptPerMillion = promptPerMillion;
        this.completionPerMillion = completionPerMillion;
        this.imageInputPerMillion = imageInputPerMillion;
        this.cacheReadPerMillion = cacheReadPerMillion;
        this.cacheWritePerMillion = cacheWritePerMillion;
        this.peakInputPerMillion = peakInputPerMillion;
        this.peakOutputPerMillion = peakOutputPerMillion;
        this.peakCacheReadPerMillion = peakCacheReadPerMillion;
        this.peakCacheWritePerMillion = peakCacheWritePerMillion;
        this.discount = discount;
        this.version = version;
    }

    public static ResolvedPrice flat(double promptPerMillion, double completionPerMillion) {
        return new ResolvedPrice(promptPerMillion, completionPerMillion, null, null, 0L);
    }

    private double factor() {
        return discount == null ? 1.0d : discount;
    }

    /** 该模型是否参与忙闲分档: 至少一个忙时字段非空. */
    public boolean isTiered() {
        return peakInputPerMillion != null || peakOutputPerMillion != null
                || peakCacheReadPerMillion != null || peakCacheWritePerMillion != null;
    }

    /**
     * 取指定档位视图: 忙时档按"逐字段回落"补齐 (忙时字段为空回落基础价);
     * 闲时/无档返回原价本身 (共享快照, 不可变所以安全).
     */
    public ResolvedPrice tierView(PriceTier tier) {
        if (tier != PriceTier.PEAK) {
            return this;
        }
        return new ResolvedPrice(
                peakInputPerMillion != null ? peakInputPerMillion : promptPerMillion,
                peakOutputPerMillion != null ? peakOutputPerMillion : completionPerMillion,
                imageInputPerMillion,
                peakCacheReadPerMillion != null ? peakCacheReadPerMillion : cacheReadPerMillion,
                peakCacheWritePerMillion != null ? peakCacheWritePerMillion : cacheWritePerMillion,
                null, null, null, null,
                discount, version);
    }

    /** 有效输入价 (已乘折扣), 每百万 token. */
    public double effectivePromptPerMillion() {
        return promptPerMillion * factor();
    }

    /** 有效输出价 (已乘折扣), 每百万 token. */
    public double effectiveCompletionPerMillion() {
        return completionPerMillion * factor();
    }

    /** 有效图片输入价 (已乘折扣); 未单列时回落到输入价. */
    public double effectiveImagePerMillion() {
        return (imageInputPerMillion == null ? promptPerMillion : imageInputPerMillion) * factor();
    }

    /**
     * 有效缓存命中价 (已乘折扣); null = 免费语义, 由调用方按 0 计.
     * 与缓存写回不同: 命中价缺失不回落输入价, 否则缓存优化反而更贵.
     */
    public Double effectiveCacheReadPerMillion() {
        return cacheReadPerMillion == null ? null : cacheReadPerMillion * factor();
    }

    /** 有效缓存写回价 (已乘折扣); 未单列时回落输入价 (写回绝不按 0 计). */
    public double effectiveCacheWritePerMillion() {
        return (cacheWritePerMillion == null ? promptPerMillion : cacheWritePerMillion) * factor();
    }

    public long version() {
        return version;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof ResolvedPrice that)) {
            return false;
        }
        return Double.compare(promptPerMillion, that.promptPerMillion) == 0
                && Double.compare(completionPerMillion, that.completionPerMillion) == 0
                && Objects.equals(imageInputPerMillion, that.imageInputPerMillion)
                && Objects.equals(cacheReadPerMillion, that.cacheReadPerMillion)
                && Objects.equals(cacheWritePerMillion, that.cacheWritePerMillion)
                && Objects.equals(peakInputPerMillion, that.peakInputPerMillion)
                && Objects.equals(peakOutputPerMillion, that.peakOutputPerMillion)
                && Objects.equals(peakCacheReadPerMillion, that.peakCacheReadPerMillion)
                && Objects.equals(peakCacheWritePerMillion, that.peakCacheWritePerMillion)
                && Objects.equals(discount, that.discount)
                && version == that.version;
    }

    @Override
    public int hashCode() {
        return Objects.hash(promptPerMillion, completionPerMillion, imageInputPerMillion,
                cacheReadPerMillion, cacheWritePerMillion,
                peakInputPerMillion, peakOutputPerMillion, peakCacheReadPerMillion, peakCacheWritePerMillion,
                discount, version);
    }
}
