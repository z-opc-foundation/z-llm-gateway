package com.zifang.z.llm.gateway.config.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.zifang.z.llm.gateway.config.entity.LlmGatewayUsageRecord;
import com.zifang.z.llm.gateway.config.mapper.LlmGatewayUsageRecordMapper;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import com.zifang.z.llm.gateway.core.usage.CallRecord;
import com.zifang.z.llm.gateway.core.usage.UsageCostLedger;
import com.zifang.z.llm.gateway.core.usage.UsageLedgerQuery;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.zifang.util.core.lang.StringUtil;

/**
 * 持久化成本账本：基于 {@code z_llm_gateway_usage_record} 按时间窗口与维度聚合。
 *
 * <p>默认窗口为最近 30 天，时间半开区间 {@code [fromMs, toMs)}。无数据源（mapper 未装配）时
 * 退回空汇总并附 {@code note}，与 {@link DbUsageRecordSink} 的无数据源降级口径一致。
 */
@Service
public class DbCostLedgerService implements UsageCostLedger {

    private static final Logger log = LoggerFactory.getLogger(DbCostLedgerService.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final long DEFAULT_WINDOW_MS = 30L * 24 * 3600 * 1000;

    @Autowired(required = false)
    private LlmGatewayUsageRecordMapper usageRecordMapper;

    @Autowired(required = false)
    private GatewayProperties properties;

    @Override
    public Map<String, Object> summarize(UsageLedgerQuery query) {
        UsageLedgerQuery q = query == null ? new UsageLedgerQuery() : query;
        long now = System.currentTimeMillis();
        Long from = q.getFromMs();
        Long to = q.getToMs();
        if (from == null && to == null) {
            to = now;
            from = now - DEFAULT_WINDOW_MS;
        } else if (to == null) {
            to = now;
        } else if (from == null) {
            from = to - DEFAULT_WINDOW_MS;
        }
        String groupBy = normalizeGroupBy(q.getGroupBy());

        Map<String, Object> out = baseView(from, to, groupBy);
        out.put("currency", properties == null || properties.getCurrency() == null
                ? "USD" : properties.getCurrency());
        if (usageRecordMapper == null) {
            out.put("note", "durable cost ledger unavailable: usage record mapper not wired (no datasource)");
            return out;
        }
        List<LlmGatewayUsageRecord> rows;
        try {
            rows = usageRecordMapper.selectList(buildWrapper(q, from, to));
        } catch (Throwable t) {
            log.warn("cost ledger query failed: {}", t.getMessage());
            out.put("note", "durable cost ledger query failed: " + t.getMessage());
            return out;
        }
        if (rows == null) {
            rows = new ArrayList<>();
        }

        Metric totals = new Metric();
        Map<String, Metric> grouped = new LinkedHashMap<>();
        for (LlmGatewayUsageRecord r : rows) {
            if (r == null) {
                continue;
            }
            totals.add(r);
            grouped.computeIfAbsent(bucketName(r, groupBy), k -> new Metric()).add(r);
        }
        List<Map<String, Object>> buckets = new ArrayList<>();
        List<Map.Entry<String, Metric>> entries = new ArrayList<>(grouped.entrySet());
        entries.sort(Comparator.comparing(Map.Entry::getKey));
        for (Map.Entry<String, Metric> e : entries) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("bucket", e.getKey());
            row.putAll(e.getValue().view());
            buckets.add(row);
        }
        out.put("totals", totals.view());
        out.put("buckets", buckets);
        out.put("recordCount", rows.size());
        return out;
    }

    private static QueryWrapper<LlmGatewayUsageRecord> buildWrapper(UsageLedgerQuery q, long from, long to) {
        QueryWrapper<LlmGatewayUsageRecord> w = new QueryWrapper<>();
        w.ge("started_at_ms", from).lt("started_at_ms", to);
        if (hasText(q.getTenantCode())) {
            w.eq("tenant_code", q.getTenantCode().trim());
        }
        if (hasText(q.getApiKeyId())) {
            w.eq("api_key_id", q.getApiKeyId().trim());
        }
        if (hasText(q.getModel())) {
            String model = q.getModel().trim();
            w.and(x -> x.eq("served_model", model).or().eq("requested_model", model));
        }
        if (hasText(q.getStatus())) {
            w.eq("status", q.getStatus().trim());
        }
        if (hasText(q.getVendor())) {
            w.eq("vendor", q.getVendor().trim());
        }
        if (hasText(q.getProtocol())) {
            w.eq("protocol", q.getProtocol().trim());
        }
        w.orderByAsc("started_at_ms");
        return w;
    }

    private static Map<String, Object> baseView(long from, long to, String groupBy) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("currency", null);
        out.put("fromMs", from);
        out.put("toMs", to);
        out.put("groupBy", groupBy);
        out.put("totals", new LinkedHashMap<>());
        out.put("buckets", new ArrayList<>());
        out.put("recordCount", 0);
        return out;
    }

    public static String normalizeGroupBy(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return UsageLedgerQuery.GROUP_DAY;
        }
        String g = raw.trim().toLowerCase();
        switch (g) {
            case UsageLedgerQuery.GROUP_DAY:
            case UsageLedgerQuery.GROUP_KEY:
            case UsageLedgerQuery.GROUP_MODEL:
            case UsageLedgerQuery.GROUP_TENANT:
            case UsageLedgerQuery.GROUP_VENDOR:
            case UsageLedgerQuery.GROUP_PROTOCOL:
            case UsageLedgerQuery.GROUP_NONE:
                return g;
            default:
                throw new IllegalArgumentException("unsupported groupBy: " + raw);
        }
    }

    private static String bucketName(LlmGatewayUsageRecord r, String groupBy) {
        switch (groupBy) {
            case UsageLedgerQuery.GROUP_KEY:
                return valueOrUnknown(r.getApiKeyId());
            case UsageLedgerQuery.GROUP_MODEL: {
                String m = r.getServedModel();
                if (m == null || m.trim().isEmpty()) {
                    m = r.getRequestedModel();
                }
                return valueOrUnknown(m);
            }
            case UsageLedgerQuery.GROUP_TENANT:
                return valueOrUnknown(r.getTenantCode());
            case UsageLedgerQuery.GROUP_VENDOR:
                return valueOrUnknown(r.getVendor());
            case UsageLedgerQuery.GROUP_PROTOCOL:
                return valueOrUnknown(r.getProtocol());
            case UsageLedgerQuery.GROUP_NONE:
                return "all";
            case UsageLedgerQuery.GROUP_DAY:
            default:
                return dayOf(r);
        }
    }

    private static String dayOf(LlmGatewayUsageRecord r) {
        Long ms = r.getStartedAtMs();
        if (ms != null) {
            return Instant.ofEpochMilli(ms).atZone(ZONE).toLocalDate().toString();
        }
        if (r.getGmtCreate() != null) {
            return r.getGmtCreate().toLocalDate().toString();
        }
        return "unknown";
    }

    private static String valueOrUnknown(String v) {
        return v == null || v.trim().isEmpty() ? "unknown" : v;
    }

    private static boolean hasText(String v) {
        return StringUtil.isNotBlank(v);
    }

    /** 一组调用的聚合指标。 */
    private static final class Metric {
        long requests;
        long successRequests;
        long failedRequests;
        long promptTokens;
        long completionTokens;
        long cacheReadTokens;
        long cacheWriteTokens;
        long unpricedRequests;
        long peakRequests;
        long durationSum;
        long durationCount;
        long ttftSum;
        long ttftCount;
        double cost;
        long firstStartedAtMs = Long.MAX_VALUE;
        long lastStartedAtMs = Long.MIN_VALUE;

        void add(LlmGatewayUsageRecord r) {
            requests++;
            if (CallRecord.STATUS_SUCCESS.equalsIgnoreCase(r.getStatus())) {
                successRequests++;
            } else if (CallRecord.STATUS_FAILED.equalsIgnoreCase(r.getStatus())) {
                failedRequests++;
            }
            promptTokens += nvl(r.getPromptTokens());
            completionTokens += nvl(r.getCompletionTokens());
            cacheReadTokens += nvl(r.getCacheReadTokens());
            cacheWriteTokens += nvl(r.getCacheWriteTokens());
            if (Integer.valueOf(1).equals(r.getUnpriced())) {
                unpricedRequests++;
            }
            if ("PEAK".equalsIgnoreCase(r.getPriceTier())) {
                peakRequests++;
            }
            if (r.getDurationMs() != null) {
                durationSum += r.getDurationMs();
                durationCount++;
            }
            if (r.getTtftMs() != null) {
                ttftSum += r.getTtftMs();
                ttftCount++;
            }
            if (r.getCost() != null) {
                cost += r.getCost();
            }
            if (r.getStartedAtMs() != null) {
                firstStartedAtMs = Math.min(firstStartedAtMs, r.getStartedAtMs());
                lastStartedAtMs = Math.max(lastStartedAtMs, r.getStartedAtMs());
            }
        }

        Map<String, Object> view() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("requests", requests);
            m.put("successRequests", successRequests);
            m.put("failedRequests", failedRequests);
            m.put("promptTokens", promptTokens);
            m.put("completionTokens", completionTokens);
            m.put("totalTokens", promptTokens + completionTokens);
            m.put("cacheReadTokens", cacheReadTokens);
            m.put("cacheWriteTokens", cacheWriteTokens);
            m.put("unpricedRequests", unpricedRequests);
            m.put("peakRequests", peakRequests);
            m.put("cost", Math.round(cost * 1e8) / 1e8);
            m.put("avgDurationMs", durationCount == 0 ? null
                    : Math.round((double) durationSum / durationCount * 100d) / 100d);
            m.put("avgTtftMs", ttftCount == 0 ? null
                    : Math.round((double) ttftSum / ttftCount * 100d) / 100d);
            m.put("firstStartedAtMs", firstStartedAtMs == Long.MAX_VALUE ? null : firstStartedAtMs);
            m.put("lastStartedAtMs", lastStartedAtMs == Long.MIN_VALUE ? null : lastStartedAtMs);
            return m;
        }

        private static long nvl(Long v) {
            return v == null ? 0L : v;
        }
    }
}
