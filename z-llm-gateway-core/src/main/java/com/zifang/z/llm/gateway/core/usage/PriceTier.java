package com.zifang.z.llm.gateway.core.usage;

/**
 * 忙闲价档位 — 以响应结束时刻（= 落账时刻）所属时段定价.
 *
 * <p>上游厂商按"调用发生时段"区分忙闲单价（典型口径：忙时为北京时间 08:00–22:00），
 * 网关侧以同一口径计价与落账；具体窗口由 {@code z.llm.peak-window-start / -end} 配置，
 * 厂商口径变化时只改配置不改代码。
 */
public enum PriceTier {

    /** 忙时 — 按忙时价计；未配置的忙时字段逐项回落闲时价. */
    PEAK,

    /** 闲时 — 按常规价计. */
    OFF_PEAK,

    /** 不分档（该模型未配任何忙时价，或解析不出有效档位）— 按常规价计. */
    NONE;

    /** 档位字符串（落库口径）：NONE 记 null，历史行自然留空. */
    public String dbValue() {
        return this == NONE ? null : name();
    }
}
