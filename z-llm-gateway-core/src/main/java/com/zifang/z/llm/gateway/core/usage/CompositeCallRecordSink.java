package com.zifang.z.llm.gateway.core.usage;

import java.util.ArrayList;
import java.util.List;

/**
 * 调用明细的汇聚口 — 服务层面向的唯一 sink, 内部是环形缓冲 + 若干旁路 listener.
 *
 * <p>listener 抛异常被逐个吞掉并计数: 旁路 (落库/上报) 坏了只影响它自己,
 * 不能波及环形缓冲, 更不能打断业务调用.
 */
public class CompositeCallRecordSink implements CallRecordSink {

    private final RingBufferCallRecordSink ring;
    private final List<CallRecordListener> listeners;
    private long listenerFailures;

    public CompositeCallRecordSink(RingBufferCallRecordSink ring, List<CallRecordListener> listeners) {
        this.ring = ring;
        this.listeners = listeners == null ? new ArrayList<>() : new ArrayList<>(listeners);
    }

    @Override
    public void record(CallRecord record) {
        if (record == null) {
            return;
        }
        ring.record(record);
        for (CallRecordListener l : listeners) {
            try {
                l.onRecord(record);
            } catch (Throwable t) {
                listenerFailures++;
                if (listenerFailures == 1 || listenerFailures % 100 == 0) {
                    org.slf4j.LoggerFactory.getLogger(CompositeCallRecordSink.class)
                            .warn("call-record listener {} failed {} times, last: {}",
                                    l.getClass().getSimpleName(), listenerFailures, t.getMessage());
                }
            }
        }
    }

    /** 旁路 listener 的累计失败次数 (运维探针). */
    public long listenerFailures() {
        return listenerFailures;
    }
}
