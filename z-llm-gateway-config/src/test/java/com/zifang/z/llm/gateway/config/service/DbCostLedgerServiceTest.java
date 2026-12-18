package com.zifang.z.llm.gateway.config.service;

import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.zifang.z.llm.gateway.config.entity.LlmGatewayUsageRecord;
import com.zifang.z.llm.gateway.config.mapper.LlmGatewayUsageRecordMapper;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import com.zifang.z.llm.gateway.core.usage.CallRecord;
import com.zifang.z.llm.gateway.core.usage.UsageLedgerQuery;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** 持久化成本账本聚合: 按天/维度分组、时间默认窗口、过滤条件与无数据源降级. */
public class DbCostLedgerServiceTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static final class FakeMapper implements java.lang.reflect.InvocationHandler {
        final List<LlmGatewayUsageRecord> store = new ArrayList<>();
        AbstractWrapper<?, ?, ?> captured;

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
            if ("selectList".equals(method.getName())) {
                if (args.length > 0 && args[0] instanceof AbstractWrapper<?, ?, ?> w) {
                    captured = w;
                    w.getSqlSegment();
                }
                return new ArrayList<>(store);
            }
            if ("toString".equals(method.getName())) {
                return "fake-usage-record-mapper";
            }
            if ("hashCode".equals(method.getName())) {
                return System.identityHashCode(proxy);
            }
            if ("equals".equals(method.getName())) {
                return proxy == args[0];
            }
            throw new UnsupportedOperationException(method.getName());
        }
    }

    private static LlmGatewayUsageRecord row(long startedAtMs, String keyId, String tenant,
                                             String model, String vendor, String protocol,
                                             String status, long prompt, long completion,
                                             long cacheRead, double cost, boolean unpriced,
                                             long durationMs, Long ttftMs, String tier) {
        LlmGatewayUsageRecord r = new LlmGatewayUsageRecord();
        r.setStartedAtMs(startedAtMs);
        r.setApiKeyId(keyId);
        r.setTenantCode(tenant);
        r.setRequestedModel(model);
        r.setServedModel(model);
        r.setVendor(vendor);
        r.setProtocol(protocol);
        r.setStatus(status);
        r.setPromptTokens(prompt);
        r.setCompletionTokens(completion);
        r.setCacheReadTokens(cacheRead);
        r.setCacheWriteTokens(0L);
        r.setCost(cost);
        r.setUnpriced(unpriced ? 1 : 0);
        r.setDurationMs(durationMs);
        r.setTtftMs(ttftMs);
        r.setPriceTier(tier);
        return r;
    }

    private static long at(String date, int hour) {
        return LocalDate.parse(date).atTime(hour, 0).atZone(ZONE).toInstant().toEpochMilli();
    }

    private DbCostLedgerService service(FakeMapper fake, GatewayProperties props) {
        DbCostLedgerService svc = new DbCostLedgerService();
        LlmGatewayUsageRecordMapper mapper = (LlmGatewayUsageRecordMapper) Proxy.newProxyInstance(
                LlmGatewayUsageRecordMapper.class.getClassLoader(),
                new Class<?>[]{LlmGatewayUsageRecordMapper.class}, fake);
        inject(svc, "usageRecordMapper", mapper);
        inject(svc, "properties", props);
        return svc;
    }

    private static void inject(Object target, String field, Object value) {
        try {
            Field f = target.getClass().getDeclaredField(field);
            f.setAccessible(true);
            f.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void summarizesTotalsAndDayBucketsInShanghaiTimezone() {
        FakeMapper fake = new FakeMapper();
        fake.store.add(row(at("2026-12-17", 23), "k1", "t1", "deepseek/deepseek-chat",
                "deepseek", "chat", CallRecord.STATUS_SUCCESS, 1000, 500, 200, 0.0004,
                false, 120, 30L, "PEAK"));
        fake.store.add(row(at("2026-12-17", 23) + 60_000, "k2", "t1", "openai/gpt-4o",
                "openai", "stream", CallRecord.STATUS_FAILED, 0, 0, 0, 0d,
                false, 80, null, null));
        fake.store.add(row(at("2026-12-18", 0) + 1, "k1", "t2", "deepseek/deepseek-chat",
                "deepseek", "chat", CallRecord.STATUS_SUCCESS, 100, 0, 0, 0d,
                true, 40, 10L, null));

        GatewayProperties props = new GatewayProperties();
        props.setCurrency("CNY");
        DbCostLedgerService svc = service(fake, props);
        Map<String, Object> out = svc.summarize(new UsageLedgerQuery().setGroupBy("day"));

        assertEquals("CNY", out.get("currency"));
        assertEquals(3, out.get("recordCount"));
        assertEquals("day", out.get("groupBy"));
        assertNotNull(fake.captured);
        String sql = fake.captured.getSqlSegment();
        assertTrue(sql, sql.contains("started_at_ms"));

        Map<String, Object> totals = (Map<String, Object>) out.get("totals");
        assertEquals(3L, totals.get("requests"));
        assertEquals(2L, totals.get("successRequests"));
        assertEquals(1L, totals.get("failedRequests"));
        assertEquals(1100L, totals.get("promptTokens"));
        assertEquals(500L, totals.get("completionTokens"));
        assertEquals(1600L, totals.get("totalTokens"));
        assertEquals(200L, totals.get("cacheReadTokens"));
        assertEquals(1L, totals.get("unpricedRequests"));
        assertEquals(1L, totals.get("peakRequests"));
        assertEquals(0.0004d, (Double) totals.get("cost"), 1e-12);
        assertEquals(80.0d, (Double) totals.get("avgDurationMs"), 1e-9);
        assertEquals(20.0d, (Double) totals.get("avgTtftMs"), 1e-9);

        List<Map<String, Object>> buckets = (List<Map<String, Object>>) out.get("buckets");
        assertEquals(2, buckets.size());
        assertEquals("2026-12-17", buckets.get(0).get("bucket"));
        assertEquals(2L, buckets.get(0).get("requests"));
        assertEquals(0.0004d, (Double) buckets.get(0).get("cost"), 1e-12);
        assertEquals("2026-12-18", buckets.get(1).get("bucket"));
        assertEquals(1L, buckets.get(1).get("unpricedRequests"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void groupsByKeyModelTenantAndAppliesFilters() {
        FakeMapper fake = new FakeMapper();
        fake.store.add(row(at("2026-12-17", 10), "k1", "t1", "openai/gpt-4o",
                "openai", "chat", CallRecord.STATUS_SUCCESS, 10, 5, 0, 0.1, false, 10, null, null));
        fake.store.add(row(at("2026-12-17", 11), "k2", "t1", "openai/gpt-4o",
                "openai", "chat", CallRecord.STATUS_SUCCESS, 20, 5, 0, 0.2, false, 20, null, null));
        DbCostLedgerService svc = service(fake, null);

        Map<String, Object> byKey = svc.summarize(new UsageLedgerQuery()
                .setFromMs(at("2026-12-17", 0)).setToMs(at("2026-12-18", 0))
                .setGroupBy("key").setTenantCode("t1").setApiKeyId("k1").setModel("openai/gpt-4o")
                .setStatus("success").setVendor("openai").setProtocol("chat"));
        List<Map<String, Object>> keyBuckets = (List<Map<String, Object>>) byKey.get("buckets");
        // 本 fake 只校验 wrapper 生成成功并返回全部行；过滤条件的参数值应都进入 wrapper.
        fake.captured.getSqlSegment();
        assertTrue(fake.captured.getParamNameValuePairs().values().contains("t1"));
        assertTrue(fake.captured.getParamNameValuePairs().values().contains("k1"));
        assertTrue(fake.captured.getParamNameValuePairs().values().contains("openai/gpt-4o"));
        assertTrue(keyBuckets.size() >= 1);

        Map<String, Object> byNone = svc.summarize(new UsageLedgerQuery().setGroupBy("none"));
        List<Map<String, Object>> noneBuckets = (List<Map<String, Object>>) byNone.get("buckets");
        assertEquals(1, noneBuckets.size());
        assertEquals("all", noneBuckets.get(0).get("bucket"));
    }

    @Test
    public void defaultWindowIsLast30Days() {
        FakeMapper fake = new FakeMapper();
        DbCostLedgerService svc = service(fake, null);
        long before = System.currentTimeMillis();
        Map<String, Object> out = svc.summarize(new UsageLedgerQuery());
        long from = (Long) out.get("fromMs");
        long to = (Long) out.get("toMs");
        assertTrue("to 应为当前时刻", to >= before && to <= System.currentTimeMillis());
        assertEquals(30L * 24 * 3600 * 1000, to - from);
        assertEquals("USD", out.get("currency"));
    }

    @Test
    public void missingMapperDegradesWithNote() {
        DbCostLedgerService svc = new DbCostLedgerService();
        Map<String, Object> out = svc.summarize(new UsageLedgerQuery());
        assertEquals(0, out.get("recordCount"));
        assertNotNull(out.get("note"));
        assertTrue(((Map<?, ?>) out.get("totals")).isEmpty());
    }

    @Test
    public void invalidGroupByRejected() {
        DbCostLedgerService svc = new DbCostLedgerService();
        assertThrows(IllegalArgumentException.class,
                () -> svc.summarize(new UsageLedgerQuery().setGroupBy("bogus")));
    }
}
