package com.zifang.z.llm.gateway.core.service;

import com.zifang.util.json.JsonCursor;
import com.zifang.z.llm.gateway.api.dto.ApiKey;
import com.zifang.z.llm.gateway.api.dto.LlmCredential;
import com.zifang.z.llm.gateway.api.dto.RerankRequest;
import com.zifang.z.llm.gateway.api.dto.RerankResponse;
import com.zifang.z.llm.gateway.api.dto.UsageInfo;
import com.zifang.z.llm.gateway.api.dto.Vendor;
import com.zifang.z.llm.gateway.api.exception.GatewayException;
import com.zifang.z.llm.gateway.core.auth.AccessControl;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import com.zifang.z.llm.gateway.core.registry.LlmCredentialStore;
import com.zifang.z.llm.gateway.core.resilience.ProviderInvoker;
import com.zifang.z.llm.gateway.core.router.ModelRouter;
import com.zifang.z.llm.gateway.core.upstream.UpstreamEndpoints;
import com.zifang.z.llm.gateway.core.upstream.UpstreamHttp;
import com.zifang.z.llm.gateway.core.usage.CallRecord;
import com.zifang.z.llm.gateway.core.usage.CallRecordSink;
import com.zifang.z.llm.gateway.core.usage.UsageLedger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code POST /v1/rerank} —— 网关侧重排序, 行业通行的 Cohere/Jina 形状.
 *
 * <p>与 embeddings 同一条直连思路: kernel 的 {@code LlmProvider} 没有重排序方法,
 * 请求由网关按各家真实端点直连; 凭据选择、冷却与 failover 复用 {@link ProviderInvoker}.
 * 目前只有 DashScope 提供原生 text-rerank 端点 (见 {@link UpstreamEndpoints#supportsRerank}),
 * 其余 vendor 显式 400, 不假装能转发。
 *
 * <p>记账: rerank 只消耗输入侧 token, 上游 usage 的 total_tokens 落 prompt 侧,
 * 与 embeddings 同一口径。
 */
public class RerankService {

    private static final Logger log = LoggerFactory.getLogger(RerankService.class);

    private final GatewayProperties properties;
    private final LlmCredentialStore credentialStore;
    private final ModelRouter router;
    private final ProviderInvoker invoker;
    private final UsageLedger usageLedger;
    private final RateLimiter rateLimiter;
    private final AccessControl accessControl;
    private final UpstreamHttp http;
    /** 可选协作者: 调用明细出口; 未注入时不记账明细. */
    private CallRecordSink callRecordSink;

    public void setCallRecordSink(CallRecordSink callRecordSink) {
        this.callRecordSink = callRecordSink;
    }

    public RerankService(GatewayProperties properties,
                         LlmCredentialStore credentialStore,
                         ModelRouter router,
                         ProviderInvoker invoker,
                         UsageLedger usageLedger,
                         RateLimiter rateLimiter,
                         AccessControl accessControl,
                         UpstreamHttp http) {
        this.properties = properties;
        this.credentialStore = credentialStore;
        this.router = router;
        this.invoker = invoker;
        this.usageLedger = usageLedger;
        this.rateLimiter = rateLimiter;
        this.accessControl = accessControl;
        this.http = http;
    }

    public RerankResponse rerank(RerankRequest req, ApiKey key) {
        long startNs = System.nanoTime();
        long startedAtMs = System.currentTimeMillis();
        String requestId = java.util.UUID.randomUUID().toString();
        String requestedModel = req == null ? null : req.getModel();
        try {
            if (req == null || req.getModel() == null || req.getModel().trim().isEmpty()) {
                throw GatewayException.invalidRequest("'model' is required");
            }
            if (req.getQuery() == null || req.getQuery().trim().isEmpty()) {
                throw GatewayException.invalidRequest("'query' is required");
            }
            List<String> documents = req.getDocuments();
            if (documents.isEmpty()) {
                throw GatewayException.invalidRequest("'documents' must be a non-empty array");
            }
            int cap = properties.getMaxRerankBatch();
            if (cap > 0 && documents.size() > cap) {
                throw GatewayException.invalidRequest(
                        "'documents' carries " + documents.size() + " items, over the gateway batch limit " + cap);
            }

            ModelRouter.Resolved resolved = route(req.getModel().trim());
            if (accessControl != null) {
                accessControl.authorize(key, resolved, null);
            }
            if (properties != null && properties.isRejectUnpriced() && usageLedger != null
                    && !usageLedger.hasPrice(resolved.vendor(), resolved.bareModel())) {
                throw GatewayException.priceNotConfigured(req.getModel());
            }
            final Vendor vendor = resolved.vendor();
            final String bare = resolved.bareModel();
            if (!UpstreamEndpoints.supportsRerank(vendor)) {
                throw GatewayException.invalidRequest(
                        "vendor " + vendor.code() + " has no rerank endpoint");
            }

            java.util.concurrent.atomic.AtomicInteger attempts =
                    new java.util.concurrent.atomic.AtomicInteger(-1);
            JsonCursor raw = invoker.execute(vendor, invoker.attemptsFor(vendor), h -> {
                LlmCredential cred = credentialStore.findByAlias(h.alias());
                if (cred == null) {
                    throw GatewayException.internal("credential " + h.alias() + " vanished", null);
                }
                return http.postJson(UpstreamEndpoints.rerankUrl(cred, vendor),
                        UpstreamEndpoints.headers(cred, vendor),
                        buildBody(vendor, bare, req));
            }, attempts::set);

            RerankResponse out = parse(vendor, raw, documents, req);
            out.setModel(resolved.canonical());
            UsageLedger.Record rec = settle(key, vendor, bare, out.getUsage());
            if (callRecordSink != null) {
                long prompt = rec == null ? 0L : rec.promptTokens();
                recordCall(new CallRecord()
                        .setRequestId(requestId)
                        .setStartedAtMs(startedAtMs)
                        .setDurationMs(Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L))
                        .setApiKeyId(key == null ? "internal" : key.getId())
                        .setTenantCode(key == null ? null : key.getTenantCode())
                        .setRequestedModel(requestedModel)
                        .setServedModel(resolved.canonical())
                        .setVendor(vendor.code())
                        .setProtocol(CallRecord.PROTOCOL_RERANK)
                        .setPromptTokens(prompt)
                        .setTotalTokens(prompt)
                        .setCost(rec == null ? 0d : rec.cost())
                        .setUnpriced(rec != null && rec.estimated())
                        .setStatus(CallRecord.STATUS_SUCCESS)
                        .setAttempts(attempts.get()));
            }
            return out;
        } catch (Throwable t) {
            if (callRecordSink != null) {
                String code = t instanceof GatewayException
                        ? ((GatewayException) t).getCode() : t.getClass().getSimpleName();
                Integer status = ProviderInvoker.httpStatusOf(t);
                if (status == null && t instanceof GatewayException) {
                    status = ((GatewayException) t).getHttpStatus();
                }
                recordCall(new CallRecord()
                        .setRequestId(requestId)
                        .setStartedAtMs(startedAtMs)
                        .setDurationMs(Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L))
                        .setApiKeyId(key == null ? "internal" : key.getId())
                        .setTenantCode(key == null ? null : key.getTenantCode())
                        .setRequestedModel(requestedModel)
                        .setProtocol(CallRecord.PROTOCOL_RERANK)
                        .setStatus(CallRecord.STATUS_FAILED)
                        .setErrorCode(code)
                        .setHttpStatus(status)
                        .setAttempts(-1));
            }
            throw t;
        }
    }

    private void recordCall(CallRecord record) {
        try {
            callRecordSink.record(record);
        } catch (Throwable t) {
            log.warn("call-record sink rejected rerank record: {}", t.getMessage());
        }
    }

    // ---- 路由 ----

    /**
     * rerank 模型不在 provider 的对话模型清单里, 路由补路与 embeddings 相同:
     * 显式 vendor 前缀 / {@code z.llm.rerank-vendor} 归属, 以及
     * "只有一个可服务 vendor 时自动归它"。
     */
    ModelRouter.Resolved route(String model) {
        Vendor forced = forcedVendor();
        if (forced != null) {
            String bare = stripPrefix(model, forced.code());
            requireCredential(forced, model);
            return new ModelRouter.Resolved(forced, bare, model);
        }
        try {
            return router.resolve(model);
        } catch (GatewayException notFound) {
            List<Vendor> candidates = new ArrayList<>();
            for (Vendor v : Vendor.values()) {
                if (UpstreamEndpoints.supportsRerank(v) && credentialStore.findByVendor(v).size() > 0) {
                    candidates.add(v);
                }
            }
            if (candidates.size() == 1) {
                Vendor v = candidates.get(0);
                log.info("rerank model {} is not in any provider catalogue, routed to sole "
                        + "rerank-capable vendor {}", model, v.code());
                return new ModelRouter.Resolved(v, stripPrefix(model, v.code()), model);
            }
            throw GatewayException.modelNotFound(model + " (no rerank match; prefix it with a "
                    + "vendor such as dashscope/ or set z.llm.rerank-vendor)");
        }
    }

    private Vendor forcedVendor() {
        String configured = properties.getRerankVendor();
        if (configured == null || configured.trim().isEmpty()) {
            return null;
        }
        Vendor v = Vendor.fromModel(configured.trim());
        if (v == null) {
            throw GatewayException.internal(
                    "z.llm.rerank-vendor=" + configured + " is not a known vendor", null);
        }
        return v;
    }

    private void requireCredential(Vendor vendor, String model) {
        if (credentialStore.findByVendor(vendor).isEmpty()) {
            throw GatewayException.modelNotFound(model);
        }
    }

    private static String stripPrefix(String model, String vendorCode) {
        if (model.startsWith(vendorCode + "/") && model.length() > vendorCode.length() + 1) {
            return model.substring(vendorCode.length() + 1);
        }
        return model;
    }

    // ---- 各家请求体 ----

    Map<String, Object> buildBody(Vendor vendor, String bare, RerankRequest req) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", bare);
        // 目前只有 dashscope 一个可 rerank 的 vendor; 新增时在这里按 vendor 分形.
        Map<String, Object> input = new LinkedHashMap<>();
        body.put("input", input);
        input.put("query", req.getQuery());
        input.put("documents", new ArrayList<Object>(req.getDocuments()));
        Map<String, Object> parameters = new LinkedHashMap<>();
        body.put("parameters", parameters);
        // 原文回填由网关按 index 自己做, 不依赖上游回传文档.
        parameters.put("return_documents", false);
        if (req.getTopN() != null && req.getTopN() > 0) {
            parameters.put("top_n", req.getTopN());
        }
        return body;
    }

    // ---- 响应解析 ----

    RerankResponse parse(Vendor vendor, JsonCursor raw, List<String> documents, RerankRequest req) {
        if (raw == null || raw.isNull() || raw.isMissing()) {
            throw GatewayException.upstreamFailed("rerank upstream returned an empty body", null);
        }
        JsonCursor results = raw.path("output").path("results");
        if (!results.isArray()) {
            throw GatewayException.upstreamFailed(
                    "dashscope rerank response has no output.results", null);
        }
        List<RerankResponse.Item> items = new ArrayList<>();
        for (JsonCursor e : results.elements()) {
            int index = e.path("index").asInt(-1);
            if (index < 0 || index >= documents.size()) {
                throw GatewayException.upstreamFailed("rerank upstream returned index " + index
                        + " outside 0.." + (documents.size() - 1), null);
            }
            RerankResponse.Item item = new RerankResponse.Item(index,
                    e.path("relevance_score").asDouble(0D));
            if (Boolean.TRUE.equals(req.getReturnDocuments())) {
                item.setDocument(documents.get(index));
            }
            items.add(item);
        }
        // 相关度降序是 Cohere 形状的约定, 上游若乱序回也按分排回去.
        items.sort((a, b) -> Double.compare(
                b.getRelevanceScore() == null ? 0D : b.getRelevanceScore(),
                a.getRelevanceScore() == null ? 0D : a.getRelevanceScore()));
        Integer topN = req.getTopN();
        if (topN != null && topN > 0 && items.size() > topN) {
            items.subList(topN, items.size()).clear();
        }

        RerankResponse out = new RerankResponse();
        out.setResults(items);
        long total = raw.path("usage").path("total_tokens").asLong(0L);
        if (total > 0) {
            out.setUsage(new UsageInfo((int) total, 0, (int) total));
        }
        return out;
    }

    private UsageLedger.Record settle(ApiKey key, Vendor vendor, String bare, UsageInfo usage) {
        long prompt = usage == null || usage.getPromptTokens() == null ? 0L : usage.getPromptTokens();
        UsageLedger.Record rec = usageLedger.record(key, vendor, bare, prompt, 0L);
        if (rateLimiter != null && key != null && prompt > 0) {
            rateLimiter.recordTokenUsage(key, prompt);
        }
        if (log.isDebugEnabled()) {
            log.debug("rerank {} served by {} prompt_tokens {}", bare, vendor.code(), prompt);
        }
        if (rec != null && Double.isNaN(rec.cost())) {
            log.warn("rerank cost came back NaN for {} — check pricing config", bare);
        }
        return rec;
    }
}
