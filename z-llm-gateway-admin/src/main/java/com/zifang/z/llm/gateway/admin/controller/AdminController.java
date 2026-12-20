package com.zifang.z.llm.gateway.admin.controller;

import com.zifang.z.llm.gateway.admin.service.AdminQueryService;
import com.zifang.z.llm.gateway.api.dto.ApiKey;
import com.zifang.z.llm.gateway.api.dto.LlmCredential;
import com.zifang.z.llm.gateway.api.dto.Vendor;
import com.zifang.z.llm.gateway.api.exception.GatewayException;
import com.zifang.z.llm.gateway.core.credential.ApiKeyService;
import com.zifang.z.llm.gateway.core.registry.CredentialOverrideService;
import com.zifang.z.llm.gateway.core.registry.LlmCredentialStore;
import com.zifang.z.llm.gateway.core.registry.LlmProviderRegistry;
import com.zifang.z.llm.gateway.core.service.RateLimiter;
import com.zifang.z.llm.gateway.core.usage.CallRecord;
import com.zifang.z.llm.gateway.core.usage.RingBufferCallRecordSink;
import com.zifang.z.llm.gateway.core.usage.UsageCostLedger;
import com.zifang.z.llm.gateway.core.usage.UsageLedger;
import com.zifang.z.llm.gateway.core.usage.UsageLedgerQuery;
import com.zifang.z.meta.api.annotation.BizApi;
import com.zifang.z.meta.api.annotation.BizField;
import com.zifang.z.meta.api.annotation.BizParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import com.zifang.util.core.lang.NumberUtil;
import com.zifang.util.core.lang.StringUtil;

/**
 * 控制面 REST 端点 — 在 /z-llm/admin/* 下, 与 OpenAI/Anthropic 公网端点隔离.
 */
@RestController
@RequestMapping("/z-llm/admin")
@ConditionalOnProperty(name = "z.llm.expose-admin", havingValue = "true")
public class AdminController {

    /** 额度使用率达到该比例即告警 (前端/monitoring 高亮). */
    private static final double QUOTA_WARN_RATIO = 0.8;

    private final AdminQueryService query;
    private final LlmCredentialStore credentialStore;
    private final LlmProviderRegistry providerRegistry;
    private final ApiKeyService apiKeyService;
    private final RateLimiter rateLimiter;
    private final UsageLedger usageLedger;

    /** 可选: 调用明细环形缓冲 (setter 注入, 不破坏既有构造与直接 new 的测试). */
    private RingBufferCallRecordSink callRecords;

    /** 可选: 运维覆盖层服务 (由 starter 装配; 纯 admin 部署时为 null). */
    private CredentialOverrideService credentialOverrideService;

    /** 可选: 持久化成本账本查询 (由 z-llm-gateway-config 装配; 无数据源时为 null). */
    private UsageCostLedger usageCostLedger;

    @Autowired(required = false)
    public void setCallRecords(RingBufferCallRecordSink callRecords) {
        this.callRecords = callRecords;
    }

    @Autowired(required = false)
    public void setCredentialOverrideService(CredentialOverrideService credentialOverrideService) {
        this.credentialOverrideService = credentialOverrideService;
    }

    @Autowired(required = false)
    public void setUsageCostLedger(UsageCostLedger usageCostLedger) {
        this.usageCostLedger = usageCostLedger;
    }

    public AdminController(AdminQueryService query,
                           LlmCredentialStore credentialStore,
                           LlmProviderRegistry providerRegistry,
                           ApiKeyService apiKeyService,
                           RateLimiter rateLimiter,
                           UsageLedger usageLedger) {
        this.query = query;
        this.credentialStore = credentialStore;
        this.providerRegistry = providerRegistry;
        this.apiKeyService = apiKeyService;
        this.rateLimiter = rateLimiter;
        this.usageLedger = usageLedger;
    }

    @GetMapping("/overview")
    @BizApi(summary = "overview", description = "", tags = { "z-llm-gateway" })
    public Map<String, Object> overview() {
        return query.overview();
    }

    @GetMapping("/vendors")
    @BizApi(summary = "vendors", description = "", tags = { "z-llm-gateway" })
    public List<Map<String, Object>> vendors() {
        return query.providers();
    }

    @GetMapping("/vendors/{vendor}/models")
    @BizApi(summary = "models", description = "", tags = { "z-llm-gateway" })
    public Map<String, Object> models(@PathVariable @BizParam(name = "vendor", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.PATH) String vendor) {
        Vendor v = Vendor.fromModel(vendor + "/x");
        Map<String, Object> out = new HashMap<>();
        out.put("vendor", vendor);
        out.put("models", query.models(v));
        return out;
    }

    @GetMapping("/credentials")
    @BizApi(summary = "credentials", description = "", tags = { "z-llm-gateway" })
    public Map<String, Object> credentials() {
        Map<String, Object> out = new HashMap<>();
        out.put("total", credentialStore.size());
        out.put("byVendor", query.providers());
        return out;
    }

    /**
     * 新增或改写一条上游凭据 (运维覆盖层) — 改完立刻生效, 不必重启.
     *
     * <p>覆盖层优先级高于静态配置与 DB 配置面: 用来临时顶掉一把过期 key 或加一条兜底上游。
     * 响应不回显 apiKey 明文。
     */
    @PostMapping("/credentials")
    @BizApi(summary = "新增或改写一条上游凭据 (运维覆盖层)", description = "新增或改写一条上游凭据 (运维覆盖层), 改完立刻生效不必重启; 覆盖层优先级高于静态配置与 DB 配置面.", tags = { "z-llm-gateway" })
    public Map<String, Object> upsertCredential(
            @RequestBody @BizParam(name = "credential", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.BODY) LlmCredential body) {
        if (credentialOverrideService == null) {
            throw new GatewayException(501, "credential_override_unavailable",
                    "credential override service is not wired (需要 z-llm-gateway-starter 装配)");
        }
        LlmCredential saved = credentialOverrideService.upsert(body);
        Map<String, Object> out = new HashMap<>();
        out.put("alias", saved.getAlias());
        out.put("vendor", saved.getVendor() == null ? null : saved.getVendor().code());
        out.put("status", saved.getStatus());
        out.put("priority", saved.getPriority());
        out.put("overrides", credentialOverrideService.list().size());
        return out;
    }

    /** 撤掉一条覆盖层凭据 — 该 alias 回到静态配置/DB 配置面的版本. */
    @DeleteMapping("/credentials/{alias}")
    @BizApi(summary = "撤掉一条覆盖层凭据", description = "撤掉一条覆盖层凭据 — 该 alias 回到静态配置/DB 配置面的版本.", tags = { "z-llm-gateway" })
    public Map<String, Object> removeCredential(
            @PathVariable @BizParam(name = "alias", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.PATH) String alias) {
        if (credentialOverrideService == null) {
            throw new GatewayException(501, "credential_override_unavailable",
                    "credential override service is not wired (需要 z-llm-gateway-starter 装配)");
        }
        boolean removed = credentialOverrideService.remove(alias);
        Map<String, Object> out = new HashMap<>();
        out.put("alias", alias);
        out.put("removed", removed);
        out.put("overrides", credentialOverrideService.list().size());
        return out;
    }

    /** 从持久化文件重载覆盖层 (运维直接改文件后用). */
    @PostMapping("/credentials/reload")
    @BizApi(summary = "从持久化文件重载覆盖层凭据", description = "从持久化文件重载覆盖层凭据 (运维直接改文件后用).", tags = { "z-llm-gateway" })
    public Map<String, Object> reloadCredentials() {
        if (credentialOverrideService == null) {
            throw new GatewayException(501, "credential_override_unavailable",
                    "credential override service is not wired (需要 z-llm-gateway-starter 装配)");
        }
        int count = credentialOverrideService.reload();
        Map<String, Object> out = new HashMap<>();
        out.put("overrides", count);
        return out;
    }

    /**
     * API Key 清单 — 只给掩码, 不给原文.
     *
     * <p>{@link ApiKey#getKey()} 就是鉴权用的凭证本身; 直接序列化 DTO 会让这个
     * 不带鉴权的端点变成一张"可拿来调网关的全部凭证"清单.
     */
    @GetMapping("/api-keys")
    @BizApi(summary = "API Key 清单 — 只给掩码, 不给原文", description = "API Key 清单 — 只给掩码, 不给原文. ApiKey#getKey() 就是鉴权用的凭证本身; 直接序列化 DTO 会让这个 不带鉴权的端点变成一张\"可拿来调网关的全部凭证\"清单.", tags = { "z-llm-gateway" })
    public List<Map<String, Object>> apiKeys(
            @org.springframework.web.bind.annotation.RequestParam(value = "tenant", required = false)
            @BizParam(name = "tenant", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.QUERY) String tenant) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ApiKey k : apiKeyService.list()) {
            if (tenant != null && !tenant.isEmpty()
                    && !tenant.equalsIgnoreCase(k.getTenantCode())) {
                continue;
            }
            out.add(maskedView(k));
        }
        return out;
    }

    /** 无参重载 (向后兼容: 直接调用/测试用), 等价于不带租户过滤的全量列表. */
    public List<Map<String, Object>> apiKeys() {
        return apiKeys((String) null);
    }

    /**
     * 签发一把新 API Key (控制面的对外交付口).
     *
     * <p>body 支持: {@code name}, {@code ownerId}, {@code quota}, {@code allowedModels}(数组),
     * {@code allowedVendors}(数组), {@code tokensPerMinute}, {@code requestsPerMinute},
     * {@code expiresInDays}(从当前起算, 可选).
     *
     * <p>完整 key ({@code sk-zopc-***}) **只在本次响应返回一次**, 之后所有视图一律脱敏.
     * 已配 admin-token 时本端点受控制面鉴权保护.
     */
    @PostMapping("/api-keys")
    @BizApi(summary = "签发一把新 API Key (控制面的对外交付口)", description = "签发一把新 API Key (控制面的对外交付口). body 支持: name, ownerId, quota, allowedModels(数组), allowedVendors(数组), tokensPerMinute, requestsPerMinute, expiresInDays(从当前起算, 可选). 完整 key (sk-zopc-*) 只在本次响应返回一次, 之后所有视图一律脱敏. 已配 admin-token 时本端点受控制面鉴权保护.", tags = { "z-llm-gateway" })
    public Map<String, Object> issueKey(@RequestBody @BizParam(name = "body", type = BizField.FieldType.JSON, description = "", position = BizParam.Position.BODY) Map<String, Object> body) {
        ApiKey tpl = new ApiKey();
        tpl.setName(str(body.get("name")));
        tpl.setOwnerId(str(body.get("ownerId")));
        // 租户隔离: 签发时可绑定租户 (tenantCode / ownerId 任一来源, 便于两种命名习惯).
        String tenant = str(body.get("tenantCode"));
        if (tenant == null) {
            tenant = str(body.get("ownerId"));
        }
        tpl.setTenantCode(tenant);
        tpl.setQuota(toDouble(body.get("quota")));
        tpl.setAllowedModels(strList(body.get("allowedModels")));
        List<Vendor> vendors = strList(body.get("allowedVendors")).stream()
                .map(v -> Vendor.fromModel(v + "/x"))
                .filter(java.util.Objects::nonNull)
                .collect(java.util.stream.Collectors.toList());
        if (!vendors.isEmpty()) {
            tpl.setAllowedVendors(vendors);
        }
        tpl.setTokensPerMinute(toLong(body.get("tokensPerMinute")));
        tpl.setRequestsPerMinute(toInt(body.get("requestsPerMinute")));
        tpl.setDailyTokenLimit(toLong(body.get("dailyTokenLimit")));
        Integer days = toInt(body.get("expiresInDays"));
        if (days != null && days > 0) {
            tpl.setExpiresAt(System.currentTimeMillis() + days * 86400_000L);
        }
        ApiKey issued = apiKeyService.issue(tpl);
        Map<String, Object> out = maskedView(issued);
        out.put("key", issued.getKey()); // 明文仅本次返回
        return out;
    }

    /** 调额/充值: body 传 {@code quota}(绝对值, 可 null=不限) 或 {@code delta}(增量). */
    @PostMapping("/api-keys/{id}/quota")
    @BizApi(summary = "调额/充值: body 传 quota(绝对值, 可 null=不限) 或 delta(增量)", description = "调额/充值: body 传 quota(绝对值, 可 null=不限) 或 delta(增量).", tags = { "z-llm-gateway" })
    public Map<String, Object> updateQuota(@PathVariable @BizParam(name = "id", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.PATH) String id, @RequestBody @BizParam(name = "body", type = BizField.FieldType.JSON, description = "", position = BizParam.Position.BODY) Map<String, Object> body) {
        ApiKey k;
        if (body != null && body.containsKey("quota")) {
            k = apiKeyService.setQuota(id, toDouble(body.get("quota")));
        } else if (body != null && body.containsKey("delta")) {
            Double d = toDouble(body.get("delta"));
            k = apiKeyService.topUp(id, d == null ? 0d : d);
        } else {
            throw GatewayException.invalidRequest("provide 'quota' (absolute) or 'delta' (increment)");
        }
        return maskedView(k);
    }

    /** 停用某 key: 立即从生效表移除, 之后鉴权失败. */
    @PostMapping("/api-keys/{id}/disable")
    @BizApi(summary = "停用某 key: 立即从生效表移除, 之后鉴权失败", description = "停用某 key: 立即从生效表移除, 之后鉴权失败.", tags = { "z-llm-gateway" })
    public Map<String, Object> disableKey(@PathVariable @BizParam(name = "id", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.PATH) String id) {
        if (!apiKeyService.disable(id)) {
            throw new GatewayException(404, "api_key_not_found", "API key not found: " + id);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("status", "disabled");
        return out;
    }

    /**
     * 调用明细 — 逐次调用的查询视图 (与 /usage 的累计台账互补).
     *
     * <p>数据源是网关的内存环形缓冲: 只保留最近若干条 (容量 z.llm.call-record-buffer-size),
     * 重启清零; 更早的明细与长期对账走 DB 落库表. 不返回请求/响应正文 — 缓冲里就没有.
     *
     * <p>过滤参数: {@code keyId} (按调用方 key), {@code status} (success / failed),
     * {@code limit} (返回条数上限, 默认 100, 上限 1000).
     */
    @GetMapping("/records")
    @BizApi(summary = "调用明细查询 (内存环形缓冲)", description = "逐次调用的查询视图, 数据源为网关内存环形缓冲, 重启清零; 支持 keyId/status/limit 过滤.", tags = { "z-llm-gateway" })
    public Map<String, Object> records(
            @org.springframework.web.bind.annotation.RequestParam(value = "keyId", required = false)
            @BizParam(name = "keyId", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.QUERY) String keyId,
            @org.springframework.web.bind.annotation.RequestParam(value = "status", required = false)
            @BizParam(name = "status", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.QUERY) String status,
            @org.springframework.web.bind.annotation.RequestParam(value = "limit", required = false, defaultValue = "100")
            @BizParam(name = "limit", type = BizField.FieldType.INTEGER, description = "", position = BizParam.Position.QUERY) Integer limit) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (callRecords == null) {
            out.put("records", new ArrayList<>());
            out.put("note", "ring buffer not present (z.llm.enabled=false or buffer bean overridden)");
            return out;
        }
        List<Predicate<CallRecord>> filters = new ArrayList<>();
        if (keyId != null && !keyId.isEmpty()) {
            filters.add(r -> keyId.equals(r.getApiKeyId()));
        }
        if (status != null && !status.isEmpty()) {
            filters.add(r -> status.equalsIgnoreCase(r.getStatus()));
        }
        Predicate<CallRecord> filter = filters.isEmpty() ? null : r -> {
            for (Predicate<CallRecord> f : filters) {
                if (!f.test(r)) {
                    return false;
                }
            }
            return true;
        };
        int capped = limit == null || limit <= 0 ? 100 : Math.min(limit, 1000);
        List<CallRecord> latest = callRecords.latest(capped, filter);
        List<Map<String, Object>> rows = new ArrayList<>(latest.size());
        for (CallRecord r : latest) {
            rows.add(recordView(r));
        }
        out.put("records", rows);
        out.put("bufferSize", callRecords.size());
        out.put("dropped", callRecords.droppedCount());
        return out;
    }

    private static Map<String, Object> recordView(CallRecord r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("requestId", r.getRequestId());
        m.put("startedAtMs", r.getStartedAtMs());
        m.put("durationMs", r.getDurationMs());
        m.put("ttftMs", r.getTtftMs());
        m.put("apiKeyId", r.getApiKeyId());
        m.put("tenantCode", r.getTenantCode());
        m.put("protocol", r.getProtocol());
        m.put("requestedModel", r.getRequestedModel());
        m.put("servedModel", r.getServedModel());
        m.put("vendor", r.getVendor());
        m.put("credentialAlias", r.getCredentialAlias());
        m.put("stream", r.isStream());
        m.put("promptTokens", r.getPromptTokens());
        m.put("completionTokens", r.getCompletionTokens());
        m.put("totalTokens", r.getTotalTokens());
        m.put("cost", r.getCost());
        m.put("unpriced", r.isUnpriced());
        m.put("cacheReadTokens", r.getCacheReadTokens());
        m.put("cacheWriteTokens", r.getCacheWriteTokens());
        m.put("priceVersion", r.getPriceVersion());
        m.put("priceTier", r.getPriceTier());
        m.put("resourceType", r.getResourceType());
        m.put("resourceUnits", r.getResourceUnits());
        m.put("resourceUnit", r.getResourceUnit());
        m.put("status", r.getStatus());
        m.put("errorCode", r.getErrorCode());
        m.put("httpStatus", r.getHttpStatus());
        m.put("attempts", r.getAttempts());
        return m;
    }

    private static Double toDouble(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Number) {
            return ((Number) v).doubleValue();
        }
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : Double.valueOf(s);
    }

    private static Long toLong(Object v) {
        if (v == null) {
            return null;
        }
        Long parsed = NumberUtil.toLongOrNull(v);
        if (parsed == null) {
            if (StringUtil.isBlank(StringUtil.toString(v))) {
                return null;
            }
            throw new NumberFormatException(String.valueOf(v));
        }
        return parsed;
    }

    private static Integer toInt(Object v) {
        if (v == null) {
            return null;
        }
        Integer parsed = NumberUtil.toIntOrNull(v);
        if (parsed == null) {
            if (StringUtil.isBlank(StringUtil.toString(v))) {
                return null;
            }
            throw new NumberFormatException(String.valueOf(v));
        }
        return parsed;
    }

    private static String str(Object v) {
        return StringUtil.toString(v);
    }

    private static List<String> strList(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Collection<?>) {
            List<String> out = new ArrayList<>();
            for (Object o : (Collection<?>) v) {
                if (o != null) {
                    out.add(String.valueOf(o));
                }
            }
            return out.isEmpty() ? null : out;
        }
        return null;
    }

    private Map<String, Object> maskedView(ApiKey k) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", k.getId());
        m.put("name", k.getName());
        m.put("ownerId", k.getOwnerId());
        m.put("tenantCode", k.getTenantCode());
        m.put("status", k.getStatus());
        m.put("maskedKey", mask(k.getKey()));
        m.put("expiresAt", k.getExpiresAt());
        m.put("allowedModels", k.getAllowedModels());
        m.put("allowedVendors", k.getAllowedVendors());
        m.put("tokensPerMinute", k.getTokensPerMinute());
        m.put("requestsPerMinute", k.getRequestsPerMinute());
        // 每日 token 闸: 上限 / 当日已用 (限流器计数)
        m.put("dailyTokenLimit", k.getDailyTokenLimit());
        m.put("dailyTokensUsed", rateLimiter == null ? 0L : rateLimiter.dailyTokensUsed(k.getId()));
        // 预付额度对账: 上限 / 已用(来自账本) / 剩余
        double used = usageLedger == null ? 0d : usageLedger.totalCost(k);
        Double quota = k.getQuota();
        m.put("quota", quota);
        m.put("used", used);
        m.put("remaining", quota == null ? null : Math.max(0d, quota - used));
        // 额度告警阈值: 达到上限 80% 即 warning, 前端可直接高亮
        m.put("usageRatio", quota == null || quota <= 0 ? 0d : Math.min(1d, used / quota));
        m.put("warning", quota != null && quota > 0 && used >= quota * QUOTA_WARN_RATIO);
        m.put("createdAt", k.getCreatedAt());
        return m;
    }

    /** 留头尾各 4 位供人工对号, 中间一律打星. */
    static String mask(String key) {
        if (key == null || key.isEmpty()) {
            return null;
        }
        if (key.length() <= 8) {
            return "****";
        }
        return key.substring(0, 4) + "****" + key.substring(key.length() - 4);
    }

    @GetMapping("/rate-limit")
    @BizApi(summary = "rateLimit", description = "", tags = { "z-llm-gateway" })
    public Object rateLimit() {
        return rateLimiter.snapshot();
    }

    /**
     * 用量与花费台账 (按 ApiKey / 按 ApiKey+model 两级).
     *
     * <p>原先 {@link UsageLedger#snapshot()} 有实现但没有任何 controller 调用点 ⇒
     * 记账口是摆设; 补上这个控制面端点后, 运维/调用方都能按 key 精确对账烧了多少钱.
     * 走 /z-llm/admin/* 且由 {@code z.llm.expose-admin=true} 门控, 与公网 /v1 隔离.
     */
    @GetMapping("/usage")
    @BizApi(summary = "用量与花费台账 (按 ApiKey / 按 ApiKey+model 两级)", description = "用量与花费台账 (按 ApiKey / 按 ApiKey+model 两级). 原先 UsageLedger#snapshot() 有实现但没有任何 controller 调用点 ⇒ 记账口是摆设; 补上这个控制面端点后, 运维/调用方都能按 key 精确对账烧了多少钱. 走 /z-llm/admin/* 且由 z.llm.expose-admin=true 门控, 与公网 /v1 隔离.", tags = { "z-llm-gateway" })
    public Map<String, Object> usage(
            @org.springframework.web.bind.annotation.RequestParam(value = "tenant", required = false)
            @BizParam(name = "tenant", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.QUERY) String tenant) {
        if (tenant != null && !tenant.isEmpty()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("tenant", usageLedger.snapshotByTenant(tenant));
            out.put("totalCost", usageLedger.totalCostByTenant(tenant));
            return out;
        }
        return usageLedger.snapshot();
    }

    /** 无参重载 (向后兼容), 等价于全量 usage 快照. */
    public Map<String, Object> usage() {
        return usage((String) null);
    }

    /**
     * 持久化成本账本：按时间窗口从 {@code z_llm_gateway_usage_record} 聚合请求/token/成本。
     *
     * <p>{@code from}/{@code to} 支持 epoch 毫秒、ISO 时间、或 {@code yyyy-MM-dd}
     * （日期型 from 取东八区 00:00，日期型 to 取次日 00:00，即日期区间两端都含）。
     * 未传时间范围默认最近 30 天；窗口为 {@code [from, to)}。
     */
    @GetMapping("/usage/ledger")
    @BizApi(summary = "持久化成本账本聚合", description = "基于调用明细表按时间窗口聚合 requests/tokens/cost，可按 day/key/model/tenant/vendor/protocol 分组。", tags = { "z-llm-gateway" })
    public Map<String, Object> usageLedger(
            @org.springframework.web.bind.annotation.RequestParam(value = "from", required = false)
            @BizParam(name = "from", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.QUERY) String from,
            @org.springframework.web.bind.annotation.RequestParam(value = "to", required = false)
            @BizParam(name = "to", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.QUERY) String to,
            @org.springframework.web.bind.annotation.RequestParam(value = "groupBy", required = false)
            @BizParam(name = "groupBy", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.QUERY) String groupBy,
            @org.springframework.web.bind.annotation.RequestParam(value = "tenant", required = false)
            @BizParam(name = "tenant", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.QUERY) String tenant,
            @org.springframework.web.bind.annotation.RequestParam(value = "keyId", required = false)
            @BizParam(name = "keyId", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.QUERY) String keyId,
            @org.springframework.web.bind.annotation.RequestParam(value = "model", required = false)
            @BizParam(name = "model", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.QUERY) String model,
            @org.springframework.web.bind.annotation.RequestParam(value = "status", required = false)
            @BizParam(name = "status", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.QUERY) String status,
            @org.springframework.web.bind.annotation.RequestParam(value = "vendor", required = false)
            @BizParam(name = "vendor", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.QUERY) String vendor,
            @org.springframework.web.bind.annotation.RequestParam(value = "protocol", required = false)
            @BizParam(name = "protocol", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.QUERY) String protocol) {
        UsageLedgerQuery q = new UsageLedgerQuery()
                .setFromMs(parseTimeBound(from, false))
                .setToMs(parseTimeBound(to, true))
                .setGroupBy(groupBy)
                .setTenantCode(tenant)
                .setApiKeyId(keyId)
                .setModel(model)
                .setStatus(status)
                .setVendor(vendor)
                .setProtocol(protocol);
        if (q.getFromMs() != null && q.getToMs() != null && q.getFromMs() >= q.getToMs()) {
            throw GatewayException.invalidRequest("'from' must be earlier than 'to'");
        }
        if (usageCostLedger == null) {
            Map<String, Object> out = new LinkedHashMap<>();
            Object currency = usageLedger == null ? null : usageLedger.snapshot().get("currency");
            out.put("currency", currency);
            out.put("fromMs", q.getFromMs());
            out.put("toMs", q.getToMs());
            out.put("groupBy", q.getGroupBy() == null ? UsageLedgerQuery.GROUP_DAY : q.getGroupBy());
            out.put("totals", new LinkedHashMap<>());
            out.put("buckets", new ArrayList<>());
            out.put("recordCount", 0);
            out.put("note", "durable cost ledger unavailable (z-llm-gateway-config not wired)");
            return out;
        }
        try {
            return usageCostLedger.summarize(q);
        } catch (IllegalArgumentException e) {
            throw GatewayException.invalidRequest(e.getMessage());
        }
    }

    /** 无参重载 (测试/直接调用用), 等价于不带过滤的全量持久化账本汇总. */
    public Map<String, Object> usageLedger() {
        return usageLedger(null, null, null, null, null, null, null, null, null);
    }

    private static final java.time.ZoneId LEDGER_ZONE = java.time.ZoneId.of("Asia/Shanghai");

    private static Long parseTimeBound(String raw, boolean endExclusiveForDate) {
        if (raw == null) {
            return null;
        }
        String v = raw.trim();
        if (v.isEmpty()) {
            return null;
        }
        try {
            if (v.matches("-?\\d+")) {
                return Long.parseLong(v);
            }
            if (v.length() == 10 && v.charAt(4) == '-' && v.charAt(7) == '-') {
                java.time.LocalDate d = java.time.LocalDate.parse(v);
                if (endExclusiveForDate) {
                    d = d.plusDays(1);
                }
                return d.atStartOfDay(LEDGER_ZONE).toInstant().toEpochMilli();
            }
            if (v.contains("T")) {
                try {
                    return java.time.Instant.parse(v).toEpochMilli();
                } catch (java.time.format.DateTimeParseException ignored) {
                }
                try {
                    return java.time.OffsetDateTime.parse(v).toInstant().toEpochMilli();
                } catch (java.time.format.DateTimeParseException ignored) {
                }
                return java.time.LocalDateTime.parse(v).atZone(LEDGER_ZONE).toInstant().toEpochMilli();
            }
            return java.time.LocalDate.parse(v).atStartOfDay(LEDGER_ZONE).toInstant().toEpochMilli();
        } catch (RuntimeException e) {
            throw GatewayException.invalidRequest("invalid time bound: " + raw);
        }
    }

    @GetMapping("/health")
    @BizApi(summary = "health", description = "", tags = { "z-llm-gateway" })
    public Map<String, Object> health() {
        Map<String, Object> out = new HashMap<>();
        out.put("status", "UP");
        out.put("providers", providerRegistry.keys().size());
        out.put("credentials", credentialStore.size());
        return out;
    }
}

