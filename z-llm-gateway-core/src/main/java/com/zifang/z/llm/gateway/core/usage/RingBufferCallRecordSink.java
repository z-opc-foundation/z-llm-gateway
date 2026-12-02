package com.zifang.z.llm.gateway.core.usage;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.function.Predicate;

/**
 * 内存环形缓冲的调用明细存储 — 控制面查询明细的直接数据源.
 *
 * <p>容量固定 (默认见装配处), 攒满后丢最旧的一条: 明细是诊断数据不是账本,
 * 权威账在 {@link UsageLedger} (累计口径) 与落库实现 (逐笔口径) 上.
 * 只进不出的查询语义按"最新的在前"返回.
 */
public class RingBufferCallRecordSink implements CallRecordSink {

    private final Deque<CallRecord> buffer;
    private final int capacity;
    private long dropped;

    public RingBufferCallRecordSink(int capacity) {
        this.capacity = Math.max(1, capacity);
        this.buffer = new ArrayDeque<>(this.capacity);
    }

    @Override
    public synchronized void record(CallRecord record) {
        if (record == null) {
            return;
        }
        if (buffer.size() >= capacity) {
            buffer.pollFirst();
            dropped++;
        }
        buffer.addLast(record);
    }

    /**
     * 按插入序倒序 (最新在前) 返回至多 {@code limit} 条, 可带过滤条件.
     *
     * @param limit  &lt;=0 表示不限制 (受缓冲容量上限约束)
     * @param filter 可为 null (不过滤)
     */
    public synchronized List<CallRecord> latest(int limit, Predicate<CallRecord> filter) {
        List<CallRecord> out = new ArrayList<>();
        for (CallRecord r : buffer) {
            if (filter != null && !filter.test(r)) {
                continue;
            }
            out.add(r);
        }
        Collections.reverse(out);
        if (limit > 0 && out.size() > limit) {
            return new ArrayList<>(out.subList(0, limit));
        }
        return out;
    }

    public synchronized int size() {
        return buffer.size();
    }

    public synchronized long droppedCount() {
        return dropped;
    }
}
