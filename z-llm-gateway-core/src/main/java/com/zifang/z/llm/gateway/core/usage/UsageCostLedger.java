package com.zifang.z.llm.gateway.core.usage;

import java.util.Map;

/**
 * 持久化成本账本查询 SPI —— 由下游模块（如 z-llm-gateway-config）基于调用明细表实现。
 *
 * <p>{@link UsageLedger} 是进程内累计快照，重启清零；本接口回答"过去某段时间花了多少"，
 * 按时间窗口与 key / model / tenant / vendor / protocol 聚合。
 */
public interface UsageCostLedger {

    /**
     * 聚合 {@code [fromMs, toMs)} 内的调用明细。
     *
     * <p>返回结构至少包含 {@code currency} / {@code fromMs} / {@code toMs} / {@code groupBy} /
     * {@code totals} / {@code buckets} / {@code recordCount}；数据源不可用时返回空汇总并带 {@code note}。
     */
    Map<String, Object> summarize(UsageLedgerQuery query);
}
