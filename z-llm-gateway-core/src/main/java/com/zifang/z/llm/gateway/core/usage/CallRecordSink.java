package com.zifang.z.llm.gateway.core.usage;

/**
 * 调用明细的接收口 — 网关服务层只依赖本接口.
 *
 * <p>core 模块零 DB 依赖是既定边界: 明细默认进内存环形缓冲 (供控制面查询),
 * 落库/上报等实现由其它模块以 {@link CallRecordListener} 形态挂进
 * {@link CompositeCallRecordSink}, 或由宿主直接覆盖 sink bean.
 */
public interface CallRecordSink {

    /** 接收一条明细; 实现不得抛异常 (记账失败不能打断业务调用), 也不得阻塞调用线程. */
    void record(CallRecord record);
}
