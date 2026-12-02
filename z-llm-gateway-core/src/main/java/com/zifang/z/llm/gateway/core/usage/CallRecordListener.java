package com.zifang.z.llm.gateway.core.usage;

/**
 * 调用明细的旁路消费者 — 落库、上报等实现的接入形态.
 *
 * <p>与 {@link CallRecordSink} 分开的原因: sink 是服务层的唯一出口,
 * 若落库实现也直接实现 sink, 汇聚 bean 收集 sink 列表时会把"正在创建的自己"也圈进来,
 * 造成循环依赖. 实现本接口即可被汇聚, 不参与 sink 语义.
 */
public interface CallRecordListener {

    void onRecord(CallRecord record);
}
