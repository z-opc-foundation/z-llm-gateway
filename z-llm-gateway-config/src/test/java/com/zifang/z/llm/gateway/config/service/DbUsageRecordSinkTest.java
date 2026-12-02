package com.zifang.z.llm.gateway.config.service;

import com.zifang.z.llm.gateway.config.entity.LlmGatewayUsageRecord;
import com.zifang.z.llm.gateway.config.mapper.LlmGatewayUsageRecordMapper;
import com.zifang.z.llm.gateway.core.usage.CallRecord;
import org.junit.After;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 明细落库: 入队 → 批量写 → 实体字段映射, 以及三类容错 (无 mapper / 队列满 / 写库失败)
 * 都必须丢数据不抛错 — 明细是诊断数据, 不能把调用链路拖死.
 */
public class DbUsageRecordSinkTest {

    private DbUsageRecordSink sink;

    @After
    public void tearDown() {
        if (sink != null) {
            sink.shutdown();
        }
    }

    /** JDK 动态代理伪造 mapper (config 模块测试不引 Mockito): 捕获 insert 实体. */
    private static LlmGatewayUsageRecordMapper mapper(List<Object> inserted, CountDownLatch blockOn) {
        return (LlmGatewayUsageRecordMapper) Proxy.newProxyInstance(
                LlmGatewayUsageRecordMapper.class.getClassLoader(),
                new Class<?>[]{LlmGatewayUsageRecordMapper.class},
                (proxy, method, args) -> {
                    if ("insert".equals(method.getName())) {
                        inserted.add(args[0]);
                        if (blockOn != null) {
                            blockOn.await();
                        }
                        return 1;
                    }
                    if ("toString".equals(method.getName())) {
                        return "fake-usage-mapper";
                    }
                    if ("hashCode".equals(method.getName())) {
                        return System.identityHashCode(proxy);
                    }
                    if ("equals".equals(method.getName())) {
                        return proxy == args[0];
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private static void injectMapper(DbUsageRecordSink target, LlmGatewayUsageRecordMapper mapper) {
        try {
            Field f = DbUsageRecordSink.class.getDeclaredField("mapper");
            f.setAccessible(true);
            f.set(target, mapper);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static CallRecord sampleRecord() {
        return new CallRecord()
                .setRequestId("req-1")
                .setStartedAtMs(1700000000000L)
                .setDurationMs(123L)
                .setTtftMs(45L)
                .setApiKeyId("k1")
                .setTenantCode("t-ops")
                .setProtocol(CallRecord.PROTOCOL_STREAM)
                .setRequestedModel("openai/gpt-4o")
                .setServedModel("openai/gpt-4o")
                .setVendor("openai")
                .setCredentialAlias("ak-a")
                .setStream(true)
                .setPromptTokens(11L)
                .setCompletionTokens(7L)
                .setTotalTokens(18L)
                .setCost(0.025)
                .setUnpriced(false)
                .setStatus(CallRecord.STATUS_SUCCESS)
                .setHttpStatus(200)
                .setAttempts(1);
    }

    @Test
    public void drainedRecordsAreMappedToEntities() {
        sink = new DbUsageRecordSink();
        List<Object> inserted = new ArrayList<>();
        injectMapper(sink, mapper(inserted, null));
        sink.disableWriterForTest();

        sink.onRecord(sampleRecord());
        assertEquals(1, sink.drainAndFlushOnce());
        assertEquals(1, inserted.size());
        assertEquals(1, sink.persistedCount());

        LlmGatewayUsageRecord e = (LlmGatewayUsageRecord) inserted.get(0);
        assertEquals("req-1", e.getRequestId());
        assertEquals("k1", e.getApiKeyId());
        assertEquals("t-ops", e.getTenantCode());
        assertEquals(CallRecord.PROTOCOL_STREAM, e.getProtocol());
        assertEquals("openai/gpt-4o", e.getRequestedModel());
        assertEquals("openai/gpt-4o", e.getServedModel());
        assertEquals("openai", e.getVendor());
        assertEquals("ak-a", e.getCredentialAlias());
        assertEquals(Integer.valueOf(1), e.getStream());
        assertEquals(Long.valueOf(11L), e.getPromptTokens());
        assertEquals(Long.valueOf(7L), e.getCompletionTokens());
        assertEquals(Long.valueOf(18L), e.getTotalTokens());
        assertEquals(0.025, e.getCost(), 1e-9);
        assertEquals(Integer.valueOf(0), e.getUnpriced());
        assertEquals(CallRecord.STATUS_SUCCESS, e.getStatus());
        assertNull(e.getErrorCode());
        assertEquals(Integer.valueOf(200), e.getHttpStatus());
        assertEquals(Long.valueOf(123L), e.getDurationMs());
        assertEquals(Long.valueOf(45L), e.getTtftMs());
        assertEquals(Integer.valueOf(1), e.getAttempts());
        assertEquals(Long.valueOf(1700000000000L), e.getStartedAtMs());
        assertEquals(Long.valueOf(-1L), e.getPriceVersion());
    }

    @Test
    public void nullRecordAndNullMapperAreSilentNoOps() {
        sink = new DbUsageRecordSink();
        // 未注入 mapper (纯配置面板部署): 不落库也不计数, 更不能抛错.
        sink.onRecord(sampleRecord());
        sink.onRecord(null);
        assertEquals(0, sink.drainAndFlushOnce());
        assertEquals(0, sink.droppedCount());
        assertEquals(0, sink.persistedCount());
    }

    @Test
    public void insertFailureDropsBatchWithoutThrowing() {
        sink = new DbUsageRecordSink();
        sink.disableWriterForTest();
        // 让 insert 必然失败: 用一个 insert 时抛错的 handler.
        injectMapper(sink, (LlmGatewayUsageRecordMapper) Proxy.newProxyInstance(
                LlmGatewayUsageRecordMapper.class.getClassLoader(),
                new Class<?>[]{LlmGatewayUsageRecordMapper.class},
                (proxy, method, args) -> {
                    if ("insert".equals(method.getName())) {
                        throw new IllegalStateException("db down");
                    }
                    throw new UnsupportedOperationException(method.getName());
                }));

        sink.onRecord(sampleRecord());
        assertEquals(1, sink.drainAndFlushOnce());
        assertEquals("写库失败的批计入丢弃, 不抛错", 1, sink.droppedCount());
        assertEquals(0, sink.persistedCount());
    }

    @Test
    public void queueOverflowDropsNewestIncoming() throws Exception {
        sink = new DbUsageRecordSink();
        CountDownLatch block = new CountDownLatch(1);
        injectMapper(sink, mapper(new ArrayList<>(), block));

        // 第一条触发 writer 启动并阻塞在 insert 上 (手里最多再攥 199 条);
        // 之后灌满队列并超量投递, 超出部分必须被丢弃而不是阻塞调用线程.
        int total = DbUsageRecordSink.QUEUE_CAPACITY + 400;
        for (int i = 0; i < total; i++) {
            sink.onRecord(sampleRecord());
        }
        assertTrue("超出队列容量的明细应被丢弃", sink.droppedCount() > 0);

        block.countDown();
        sink.shutdown();
    }
}
