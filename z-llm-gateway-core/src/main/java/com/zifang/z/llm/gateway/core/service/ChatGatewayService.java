package com.zifang.z.llm.gateway.core.service;

import com.zifang.z.agent.kernel.llm.ChatCompletionsRequest;
import com.zifang.z.agent.kernel.llm.ChatCompletionsResponse;
import com.zifang.z.agent.kernel.llm.LlmProvider;
import com.zifang.z.agent.kernel.message.MessageType;
import com.zifang.z.agent.kernel.message.Msg;
import com.zifang.z.agent.kernel.message.ToolCall;
import com.zifang.z.agent.kernel.tool.Tool;
import com.zifang.z.agent.kernel.types.MessageRole;
import com.zifang.z.agent.kernel.types.TokenUsage;
import com.zifang.z.llm.gateway.api.dto.ApiKey;
import com.zifang.z.llm.gateway.api.dto.Choice;
import com.zifang.z.llm.gateway.api.dto.ContentPart;
import com.zifang.z.llm.gateway.api.dto.UnifiedMessage;
import com.zifang.z.llm.gateway.api.dto.UnifiedRequest;
import com.zifang.z.llm.gateway.api.dto.UnifiedResponse;
import com.zifang.z.llm.gateway.api.dto.UnifiedStreamChunk;
import com.zifang.z.llm.gateway.api.dto.UsageInfo;
import com.zifang.z.llm.gateway.api.dto.Vendor;
import com.zifang.z.llm.gateway.api.exception.GatewayException;
import com.zifang.z.llm.gateway.core.auth.AccessControl;
import com.zifang.z.llm.gateway.core.params.ParamTranslator;
import com.zifang.z.llm.gateway.core.registry.LlmCredentialStore;
import com.zifang.z.llm.gateway.core.registry.LlmProviderRegistry;
import com.zifang.z.llm.gateway.core.resilience.ProviderInvoker;
import com.zifang.z.llm.gateway.core.router.ModelRouter;
import com.zifang.z.llm.gateway.core.upstream.UpstreamEndpoints;
import com.zifang.z.llm.gateway.core.usage.CallRecord;
import com.zifang.z.llm.gateway.core.usage.CallRecordSink;
import com.zifang.z.llm.gateway.core.usage.UsageLedger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 核心编排服务 — 把 UnifiedRequest 转为 kernel ChatCompletionsRequest, 调用 provider, 再转回 UnifiedResponse.
 *
 * <p>所有对外 controller (OpenAI / Anthropic) 最终都汇聚到本服务.
 *
 * <p>职责链: 模型路由 → 授权 → 参数下沉 → 跨凭据 failover → 协议回转 → 用量记账.
 */
public class ChatGatewayService {

    private static final Logger log = LoggerFactory.getLogger(ChatGatewayService.class);

    /** in-process 调用 (无外部 ApiKey) 的记账主体. */
    private static final ApiKey INTERNAL_CALLER = internalCaller();

    private static ApiKey internalCaller() {
        ApiKey k = new ApiKey();
        k.setId("internal");
        k.setKey("internal");
        k.setStatus("active");
        return k;
    }

    private final LlmProviderRegistry providerRegistry;
    private final LlmCredentialStore credentialStore;
    private final ModelRouter router;
    private final ProviderInvoker invoker;
    private final UsageLedger usageLedger;
    private final RateLimiter rateLimiter;
    private final AccessControl accessControl;
    private final com.zifang.z.llm.gateway.core.properties.GatewayProperties properties;

    /** 可选协作者: 带图片的请求改由它直连上游 (kernel provider 传不了多模态). */
    private MultimodalChatRelay relay;

    /**
     * 可选协作者: 调用明细出口. 未注入时完全不记账明细 (台账 UsageLedger 不受影响).
     * setter 注入而非构造参数, 是为了不破坏既有直接 new 的调用方与测试.
     */
    private CallRecordSink callRecordSink;

    public void setCallRecordSink(CallRecordSink callRecordSink) {
        this.callRecordSink = callRecordSink;
    }

    public ChatGatewayService(LlmProviderRegistry providerRegistry,
                              LlmCredentialStore credentialStore,
                              ModelRouter router,
                              ProviderInvoker invoker,
                              UsageLedger usageLedger,
                              RateLimiter rateLimiter,
                              AccessControl accessControl,
                              com.zifang.z.llm.gateway.core.properties.GatewayProperties properties) {
        this.providerRegistry = providerRegistry;
        this.credentialStore = credentialStore;
        this.router = router;
        this.invoker = invoker;
        this.usageLedger = usageLedger;
        this.rateLimiter = rateLimiter;
        this.accessControl = accessControl;
        this.properties = properties;
    }

    /** 一次调用的结果 + 记账所需上下文. */
    public static final class ChatOutcome {
        private final UnifiedResponse response;
        private final UsageLedger.Record usage;
        private final Vendor vendor;
        private final String credential;

        ChatOutcome(UnifiedResponse response, UsageLedger.Record usage, Vendor vendor, String credential) {
            this.response = response;
            this.usage = usage;
            this.vendor = vendor;
            this.credential = credential;
        }

        public UnifiedResponse response() {
            return response;
        }

        public UsageLedger.Record usage() {
            return usage;
        }

        public Vendor vendor() {
            return vendor;
        }

        public String credential() {
            return credential;
        }
    }

    /** 流式调用的结果 (usage 在流结束后才知道). */
    public static final class StreamOutcome {
        private final UsageLedger.Record usage;
        private final Vendor vendor;
        private final String credential;
        private final int chunks;

        StreamOutcome(UsageLedger.Record usage, Vendor vendor, String credential, int chunks) {
            this.usage = usage;
            this.vendor = vendor;
            this.credential = credential;
            this.chunks = chunks;
        }

        public UsageLedger.Record usage() {
            return usage;
        }

        public Vendor vendor() {
            return vendor;
        }

        public String credential() {
            return credential;
        }

        public int chunks() {
            return chunks;
        }
    }

    /**
     * in-process 调用方兼容入口 (z-team / z-agent / z-lc 直接注入本服务, 不经过 HTTP 鉴权).
     *
     * <p>这类调用没有外部 ApiKey, 统一记到一个 internal 主体上: 仍受网关 max_tokens 上限约束、
     * 仍进用量台账, 只是不参与按 key 的白名单与限流.
     */
    public UnifiedResponse chat(UnifiedRequest request) {
        return chat(request, INTERNAL_CALLER).response();
    }

    public StreamOutcome streamChat(UnifiedRequest request,
                                    Consumer<UnifiedStreamChunk> onChunk,
                                    Consumer<Throwable> onError,
                                    Runnable onComplete) {
        return streamChat(request, INTERNAL_CALLER, onChunk, onError, onComplete);
    }

    /** 同步 chat. */
    public ChatOutcome chat(UnifiedRequest request, ApiKey key) {
        long startNs = System.nanoTime();
        long startedAtMs = System.currentTimeMillis();
        String requestId = java.util.UUID.randomUUID().toString();
        // prepare() 会把 request.model 改写成规范名, 原始请求值必须先抄走 (明细要如实记录调用方写的是什么).
        String requestedModel = request == null ? null : request.getModel();
        // 失败明细也要如实记录"最后试到哪个凭据/第几次": 声明在 try 之外, catch 才拿得到.
        final ProviderInvoker.Handle[] served = new ProviderInvoker.Handle[1];
        final java.util.concurrent.atomic.AtomicInteger attempts =
                new java.util.concurrent.atomic.AtomicInteger(-1);
        try {
            ModelRouter.Resolved resolved = prepare(request, key);
            if (useRelay(request, resolved)) {
                MultimodalChatRelay.RelayResult r = relay.chat(request, resolved, key);
                recordCall(baseRecord(requestId, startedAtMs, key, requestedModel, resolved)
                        .setDurationMs(elapsedMs(startNs))
                        .setProtocol(CallRecord.PROTOCOL_MULTIMODAL)
                        .setCredentialAlias(r.credential())
                        .setUsage(r.usage())
                        .setStatus(CallRecord.STATUS_SUCCESS)
                        .setAttempts(r.attempts()));
                return new ChatOutcome(r.response(), r.usage(), resolved.vendor(), r.credential());
            }
            ChatCompletionsRequest kernelReq = toKernelRequest(request, resolved, false);

            final Vendor vendor = resolved.vendor();
            ChatCompletionsResponse kernelResp = invoker.execute(vendor,
                    resolved.credentialAlias(),
                    invoker.attemptsFor(vendor),
                    h -> {
                        served[0] = h;
                        return h.provider().chat(kernelReq);
                    },
                    attempts::set);

            UnifiedResponse out = fromKernelResponse(kernelResp, resolved);
            UsageLedger.Record rec = settle(key, vendor, resolved.bareModel(), out.getUsage());
            String alias = served[0] == null ? null : served[0].alias();
            recordCall(baseRecord(requestId, startedAtMs, key, requestedModel, resolved)
                    .setDurationMs(elapsedMs(startNs))
                    .setProtocol(CallRecord.PROTOCOL_CHAT)
                    .setCredentialAlias(alias)
                    .setUsage(rec)
                    .setStatus(CallRecord.STATUS_SUCCESS)
                    .setAttempts(attempts.get()));
            return new ChatOutcome(out, rec, vendor, alias);
        } catch (Throwable t) {
            if (usageLedger != null) {
                usageLedger.recordFailure(key);
            }
            recordFailure(requestId, startedAtMs, startNs, key, requestedModel, t, false,
                    served[0], attempts.get());
            throw t;
        }
    }

    /**
     * 流式等待上限: 上游读超时 + 5s 余量. 超时后按"上游没给完"处理, 不无限挂住请求线程.
     */
    private long streamWaitMillis() {
        int sec = properties == null ? 300 : properties.getUpstreamReadTimeoutSec();
        return Math.max(1, sec) * 1000L + 5000L;
    }

    /**
     * 上游给 finish_reason 之后, 还允许计量块 (usage chunk) 在多久内到达.
     * <p>OpenAI 兼容上游的末片顺序是: 带 finish_reason 的内容片 → 空 choices + usage 的计量片。
     * 计量片若在收尾之后才到, 客户端按 SSE 协议读到 [DONE] 就停 ⇒ 用量丢失。
     */
    private static final long STREAM_FINISH_GRACE_MILLIS = 3000L;

    /** 等待上游流真正结束; true = 上游给了结束信号, false = grace/超时兜底. */
    private boolean awaitStreamEnd(java.util.concurrent.CountDownLatch latch,
                                  java.util.concurrent.atomic.AtomicBoolean sawFinishReason)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + streamWaitMillis();
        long graceDeadline = Long.MAX_VALUE;
        while (true) {
            long now = System.currentTimeMillis();
            if (now >= deadline) {
                return false;
            }
            if (sawFinishReason.get() && graceDeadline == Long.MAX_VALUE) {
                graceDeadline = now + STREAM_FINISH_GRACE_MILLIS;
            }
            long limit = (graceDeadline == Long.MAX_VALUE) ? deadline : Math.min(deadline, graceDeadline);
            long waitMs = Math.min(limit - now, 200L);
            if (waitMs <= 0) {
                // grace 用尽: 上游既没结束也没再给块 ⇒ 兜底收尾, 不让客户端干等读超时.
                return false;
            }
            if (latch.await(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                return true;
            }
        }
    }

    /**
     * 流式 chat. 每个增量 chunk 通过 onChunk 吐给下游.
     *
     * <p>与同步版的差别: 只能在"还没吐出任何 chunk"时安全换凭据, 一旦向客户端吐过内容
     * 再切凭据会让客户端收到两段互相矛盾的回复, 所以中途失败只能报错收尾.
     *
     * <p>onComplete 保证"至多且恰好一次": 上游不给 finish_reason 时, provider.streamChat
     * 正常返回同样收尾, 否则客户端会一直等 [DONE] 直到读超时.
     */
    public StreamOutcome streamChat(UnifiedRequest request,
                                    ApiKey key,
                                    Consumer<UnifiedStreamChunk> onChunk,
                                    Consumer<Throwable> onError,
                                    Runnable onComplete) {
        long startNs = System.nanoTime();
        long startedAtMs = System.currentTimeMillis();
        String requestId = java.util.UUID.randomUUID().toString();
        String requestedModel = request == null ? null : request.getModel();
        // 首块到达时间 (TTFT) 在两条路径上都能观测: 包装的是流经本服务的 onChunk.
        final long[] firstChunkNs = new long[1];
        final Consumer<UnifiedStreamChunk> timedOnChunk = onChunk == null ? null : chunk -> {
            if (firstChunkNs[0] == 0L) {
                firstChunkNs[0] = System.nanoTime();
            }
            onChunk.accept(chunk);
        };
        // 失败明细也要如实记录"最后试到哪个凭据/第几次": 声明在 try 之外, catch 才拿得到.
        final ProviderInvoker.Handle[] served = new ProviderInvoker.Handle[1];
        final java.util.concurrent.atomic.AtomicInteger attempts =
                new java.util.concurrent.atomic.AtomicInteger(-1);
        try {
            ModelRouter.Resolved resolved = prepare(request, key);
            final Vendor vendor = resolved.vendor();
            if (useRelay(request, resolved)) {
                MultimodalChatRelay.RelayResult r = relay.streamChat(
                        request, resolved, key, timedOnChunk, onError, onComplete);
                recordCall(baseRecord(requestId, startedAtMs, key, requestedModel, resolved)
                        .setDurationMs(elapsedMs(startNs))
                        .setProtocol(CallRecord.PROTOCOL_STREAM)
                        .setStream(true)
                        .setCredentialAlias(r.credential())
                        .setUsage(r.usage())
                        .setStatus(CallRecord.STATUS_SUCCESS)
                        .setAttempts(r.attempts())
                        .setTtftMs(millisSince(startNs, firstChunkNs[0])));
                return new StreamOutcome(r.usage(), vendor, r.credential(), r.chunks());
            }
            ChatCompletionsRequest kernelReq = toKernelRequest(request, resolved, true);

            final AtomicBoolean finished = new AtomicBoolean(false);
            final AtomicBoolean emitted = new AtomicBoolean(false);
            /** 上游是否已给 finish_reason (只作信号, 不作收尾判据 —— 计量块还在后面). */
            final AtomicBoolean sawFinishReason = new AtomicBoolean(false);
            final long[] usage = new long[5]; // prompt, completion, seen(flag), cacheRead, cacheWrite
            final String[] modelName = new String[1];
            final int[] chunkCount = new int[1];

            Runnable finish = () -> {
                if (finished.compareAndSet(false, true)) {
                    if (onComplete != null) {
                        onComplete.run();
                    }
                }
            };

            List<ProviderInvoker.Handle> pool = invoker.candidatesForFailover(vendor, resolved.credentialAlias());
            if (pool.isEmpty()) {
                throw GatewayException.internal("No active credential for vendor " + vendor, null);
            }
            final int cap = Math.min(invoker.attemptsFor(vendor), pool.size());
            Throwable lastError = null;
            for (int i = 0; i < cap; i++) {
                ProviderInvoker.Handle h = pool.get(i);
                served[0] = h;
                attempts.set(i + 1);
                emitted.set(false);
                final Throwable[] asyncError = new Throwable[1];
                final java.util.concurrent.CountDownLatch attemptDone = new java.util.concurrent.CountDownLatch(1);
                try {
                    // 必须用带 onComplete 的四参重载: SSE provider 是异步的, 方法返回时
                    // 一个 chunk 都还没来。按"方法返回=流结束"处理会立刻判成功、零 chunk
                    // 记账并给客户端补 [DONE], 上层永远等不到内容。
                    h.provider().streamChat(kernelReq,
                            chunk -> {
                                if (chunk == null) {
                                    return;
                                }
                                TokenUsage tu = chunk.getUsage();
                                if (tu != null) {
                                    usage[0] = tu.getPromptTokens();
                                    usage[1] = tu.getCompletionTokens();
                                    usage[2] = 1L;
                                    usage[3] = tu.getCacheReadTokens();
                                    usage[4] = tu.getCacheWriteTokens();
                                }
                                if (chunk.getModel() != null) {
                                    modelName[0] = chunk.getModel();
                                }
                                chunkCount[0]++;
                                emitted.set(true);
                                timedOnChunk.accept(fromKernelChunk(chunk, resolved));
                                String fr = chunkFinishReason(chunk);
                                if (fr != null) {
                                    // 上游给 finish_reason 之后**还会再发一个 usage 计量块**
                                    // (OpenAI 协议: 请求带 stream_options.include_usage 时,
                                    //  末片 choices 为空、只带 usage)。
                                    // 此前在这里直接 finish() ⇒ [DONE] 写在计量块**前面** ⇒
                                    // 客户端按 SSE 协议读到 [DONE] 就收流 ⇒ 永远拿不到 usage ⇒
                                    // 流式用量对外恒为 0。
                                    // ⇒ 这里只记信号; 收尾交给「上游流真正结束」(provider onComplete),
                                    //   上游不给结束信号时由 grace 窗口兜底。
                                    sawFinishReason.set(true);
                                }
                            },
                            // 上游的失败是通过 onError 回调报出来的 (provider 不抛异常),
                            // 因此这里只暂存, 由外层循环决定"换凭据重试"还是"向客户端报错".
                            err -> {
                                asyncError[0] = err;
                                attemptDone.countDown();
                            },
                            attemptDone::countDown);
                    // 等流真的结束(上游关闭 / 出错), 不能凭 provider 方法返回就判成功。
                    // 上游已给 finish_reason 时只给一小段 grace: 计量块通常紧跟其后到达;
                    // 上游真的不给结束信号 ⇒ grace 用尽后兜底收尾(否则客户端要干等到读超时)。
                    awaitStreamEnd(attemptDone, sawFinishReason);
                } catch (Throwable t) {
                    asyncError[0] = t;
                }

                if (asyncError[0] == null) {
                    lastError = null;
                    invoker.reportSuccess(h);
                    // 这里不能 finish.run(): 零 chunk 的坏流还没被判定, 先报完成会把
                    // 后续的报错吞掉 (onError 依赖 finished 从 false 翻到 true)。
                    break;
                }
                lastError = asyncError[0];
                if (emitted.get() || !ProviderInvoker.retryable(asyncError[0])) {
                    // 已经向客户端吐过内容再换凭据, 会让回复变成两段互相矛盾的内容,
                    // 所以这种失败只能就地报错收尾.
                    invoker.reportFailure(h, asyncError[0]);
                    usageLedger.recordFailure(key, vendor, resolved.bareModel());
                    notifyErrorOnce(onError, finished, asyncError[0]);
                    throw GatewayException.upstreamFailed(
                            "stream failed: " + asyncError[0].getMessage(), asyncError[0]);
                }
                log.warn("stream attempt on {} failed before first chunk, failing over: {}",
                        h.key(), asyncError[0].getMessage());
            }

            // 整池凭据都在首 chunk 之前失败: 绝不能当成"成功但 0 chunk"返回,
            // 否则客户端拿到一个空流而无人报错.
            if (lastError != null) {
                usageLedger.recordFailure(key, vendor, resolved.bareModel());
                notifyErrorOnce(onError, finished, lastError);
                throw GatewayException.upstreamFailed(
                        "stream failed after all credentials: " + lastError.getMessage(), lastError);
            }

            // 流"正常结束但一个 chunk 都没有"同样是坏流: 上游没给内容, 客户端只会拿到
            // 一个空 SSE。这种情况必须报错, 不能安静地当成功 (否则 Agent 就地聊天永远
            // 只显示 [DONE], 没有任何人知道内容被丢在中间)。
            if (chunkCount[0] == 0) {
                usageLedger.recordFailure(key, vendor, resolved.bareModel());
                GatewayException zero = GatewayException.upstreamFailed(
                        "upstream stream produced no chunk", null);
                notifyErrorOnce(onError, finished, zero);
                throw zero;
            }

            finish.run();

            UsageInfo seen = null;
            if (usage[2] == 1L) {
                seen = new UsageInfo((int) Math.min(Integer.MAX_VALUE, usage[0]),
                        (int) Math.min(Integer.MAX_VALUE, usage[1]),
                        (int) Math.min(Integer.MAX_VALUE, usage[0] + usage[1]));
                seen.setCachedTokens((int) Math.min(Integer.MAX_VALUE, usage[3]));
                seen.setCacheWriteTokens((int) Math.min(Integer.MAX_VALUE, usage[4]));
            }
            UsageLedger.Record rec = settle(key, vendor, resolved.bareModel(), seen);
            recordCall(baseRecord(requestId, startedAtMs, key, requestedModel, resolved)
                    .setDurationMs(elapsedMs(startNs))
                    .setProtocol(CallRecord.PROTOCOL_STREAM)
                    .setStream(true)
                    .setCredentialAlias(served[0] == null ? null : served[0].alias())
                    .setUsage(rec)
                    .setStatus(CallRecord.STATUS_SUCCESS)
                    .setAttempts(attempts.get())
                    .setTtftMs(millisSince(startNs, firstChunkNs[0])));
            if (modelName[0] != null && log.isTraceEnabled()) {
                log.trace("stream served model {} chunks {}", modelName[0], chunkCount[0]);
            }
            return new StreamOutcome(rec, vendor, served[0] == null ? null : served[0].alias(), chunkCount[0]);
        } catch (Throwable t) {
            recordFailure(requestId, startedAtMs, startNs, key, requestedModel, t, true,
                    served[0], attempts.get());
            throw t;
        }
    }

    private static String chunkFinishReason(ChatCompletionsResponse chunk) {
        String fr = chunk.getFinishReason();
        if (fr != null && !fr.isEmpty()) {
            return fr;
        }
        if (chunk.getChoices() != null) {
            for (ChatCompletionsResponse.Choice c : chunk.getChoices()) {
                if (c != null && c.getFinishReason() != null && !c.getFinishReason().isEmpty()) {
                    return c.getFinishReason();
                }
            }
        }
        return null;
    }

    /** 只有"尚未收尾"时才对客户端报错, 保证 onError 也至多一次. */
    private static void notifyErrorOnce(Consumer<Throwable> onError, AtomicBoolean finished, Throwable t) {
        if (finished.compareAndSet(false, true) && onError != null) {
            onError.accept(t);
        }
    }

    // ---- 前置: 路由 + 授权 ----

    /** 注入多模态直连面 (可选; 不注入时带图请求按降级/报错两条老路走). */
    public void setRelay(MultimodalChatRelay relay) {
        this.relay = relay;
    }

    /**
     * 本次请求是否该绕过 kernel provider 直连上游.
     *
     * <p>只有"请求里确实带图片"才值得绕开主链路 —— 纯文本请求仍走 provider, 免得两条路
     * 的鉴权/重试行为出现无谓差异。
     *
     * @throws GatewayException 带图但无法直连, 且部署方没打开摊平降级时
     */
    private boolean useRelay(UnifiedRequest request, ModelRouter.Resolved resolved) {
        if (!MultimodalChatRelay.carriesNonTextParts(request)) {
            return false;
        }
        boolean canRelay = relay != null
                && properties != null && properties.isRelayMultimodal()
                && UpstreamEndpoints.canRelayChat(resolved.vendor());
        if (canRelay) {
            return true;
        }
        if (properties != null && properties.isAllowMultimodalDowngrade()) {
            return false;
        }
        throw GatewayException.invalidRequest(
                "request carries image parts but vendor " + resolved.vendor().code()
                        + " cannot receive them (the gateway relays images for openai/deepseek/qwen"
                        + " and anthropic; set z.llm.allow-multimodal-downgrade=true to accept"
                        + " text-only flattening)");
    }

    private ModelRouter.Resolved prepare(UnifiedRequest request, ApiKey key) {
        if (request == null) {
            throw GatewayException.invalidRequest("empty request");
        }
        if (request.getMessages() == null || request.getMessages().isEmpty()) {
            throw GatewayException.invalidRequest("'messages' must contain at least one message");
        }
        ModelRouter.Resolved resolved = router.resolve(request.getModel());
        if (accessControl != null) {
            accessControl.authorize(key, resolved, request.getMaxTokens());
        }
        if (properties != null && properties.isRejectUnpriced()
                && usageLedger != null
                && !usageLedger.hasPrice(resolved.vendor(), resolved.bareModel())) {
            throw GatewayException.priceNotConfigured(request.getModel());
        }
        // 路由结果回写, 后续 kernel 转换按裸 model 下发.
        request.setModel(resolved.canonical());
        return resolved;
    }

    // ---- 记账 ----

    private UsageLedger.Record settle(ApiKey key, Vendor vendor, String bareModel, UsageInfo u) {
        long prompt = u == null || u.getPromptTokens() == null ? 0L : u.getPromptTokens();
        long completion = u == null || u.getCompletionTokens() == null ? 0L : u.getCompletionTokens();
        long cacheRead = u == null || u.getCachedTokens() == null ? 0L : u.getCachedTokens();
        long cacheWrite = u == null || u.getCacheWriteTokens() == null ? 0L : u.getCacheWriteTokens();
        UsageLedger.Record rec = usageLedger.record(key, vendor, bareModel,
                prompt, completion, cacheRead, cacheWrite, 0L);
        if (rateLimiter != null && key != null) {
            rateLimiter.recordTokenUsage(key, prompt + completion);
        }
        return rec;
    }

    // ---- 调用明细 ----

    /** 未注入 sink 时是 no-op; sink 自身抛错也不打断业务 (契约如此, 再兜一层). */
    private void recordCall(CallRecord record) {
        if (callRecordSink == null || record == null) {
            return;
        }
        try {
            callRecordSink.record(record);
        } catch (Throwable t) {
            log.warn("call-record sink rejected record: {}", t.getMessage());
        }
    }

    /** 组装明细的公共字段; usage 侧字段由 {@link CallRecord#setUsage} 按台账记录补齐. */
    private CallRecord baseRecord(String requestId, long startedAtMs, ApiKey key,
                                  String requestedModel, ModelRouter.Resolved resolved) {
        return new CallRecord()
                .setRequestId(requestId)
                .setStartedAtMs(startedAtMs)
                .setApiKeyId(key == null ? "internal" : key.getId())
                .setTenantCode(key == null ? null : key.getTenantCode())
                .setRequestedModel(requestedModel)
                .setServedModel(resolved.canonical())
                .setVendor(resolved.vendor() == null ? null : resolved.vendor().code());
    }

    /**
     * 失败明细: 错误码/状态码从异常里如实取, 非 GatewayException 记异常类名;
     * 最后尝试的凭据/次数由调用方带出 (路由/鉴权阶段失败时为 null/-1, 尚未开始尝试).
     */
    private void recordFailure(String requestId, long startedAtMs, long startNs, ApiKey key,
                               String requestedModel, Throwable t, boolean stream,
                               ProviderInvoker.Handle served, int attempts) {
        if (callRecordSink == null) {
            return;
        }
        String code = t instanceof GatewayException ? ((GatewayException) t).getCode() : t.getClass().getSimpleName();
        Integer status = ProviderInvoker.httpStatusOf(t);
        if (status == null && t instanceof GatewayException) {
            status = ((GatewayException) t).getHttpStatus();
        }
        recordCall(new CallRecord()
                .setRequestId(requestId)
                .setStartedAtMs(startedAtMs)
                .setDurationMs(elapsedMs(startNs))
                .setApiKeyId(key == null ? "internal" : key.getId())
                .setTenantCode(key == null ? null : key.getTenantCode())
                .setRequestedModel(requestedModel)
                .setCredentialAlias(served == null ? null : served.alias())
                .setStream(stream)
                .setProtocol(stream ? CallRecord.PROTOCOL_STREAM : CallRecord.PROTOCOL_CHAT)
                .setStatus(CallRecord.STATUS_FAILED)
                .setErrorCode(code)
                .setHttpStatus(status)
                .setAttempts(attempts));
    }

    private static long elapsedMs(long startNs) {
        return Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
    }

    private static Long millisSince(long startNs, long firstChunkNs) {
        return firstChunkNs == 0L ? null : Math.max(0L, (firstChunkNs - startNs) / 1_000_000L);
    }

    // ---- UnifiedRequest → kernel ChatCompletionsRequest ----

    private ChatCompletionsRequest toKernelRequest(UnifiedRequest req,
                                                  ModelRouter.Resolved resolved,
                                                  boolean stream) {
        List<Msg> msgs = new ArrayList<>();
        if (req.getMessages() != null) {
            for (UnifiedMessage m : req.getMessages()) {
                msgs.add(toKernelMessage(m));
            }
        }
        List<Tool> tools = null;
        if (req.getTools() != null && !req.getTools().isEmpty()) {
            tools = new ArrayList<>();
            for (com.zifang.z.llm.gateway.api.dto.ToolSpec ts : req.getTools()) {
                if (ts == null || ts.getFunction() == null) continue;
                tools.add(new SchemaOnlyTool(
                        ts.getFunction().getName(),
                        ts.getFunction().getDescription(),
                        ts.getFunction().getParameters()));
            }
        }
        Map<String, Object> providerParams =
                new LinkedHashMap<>(ParamTranslator.forVendor(resolved.vendor(), req));
        if (stream && properties != null && properties.isInjectStreamUsage()) {
            // OpenAI 只有在带 stream_options.include_usage 时才会在末片回 usage,
            // 否则流式请求的 token 记账永远是 0 —— 由部署方按上游能力显式打开.
            Map<String, Object> so = new LinkedHashMap<>();
            so.put("include_usage", true);
            providerParams.put("stream_options", so);
        }
        return new ChatCompletionsRequest(
                resolved.bareModel(),
                msgs,
                tools,
                req.getTemperature(),
                req.getTopP(),
                req.getMaxTokens(),
                stream,
                providerParams);
    }

    private Msg toKernelMessage(UnifiedMessage m) {
        MessageRole role = parseRole(m.getRole());
        List<ToolCall> tcs = Collections.emptyList();
        if (m.getToolCalls() != null && !m.getToolCalls().isEmpty()) {
            tcs = new ArrayList<>();
            for (com.zifang.z.llm.gateway.api.dto.ToolCall utc : m.getToolCalls()) {
                String args = utc.getFunction() == null ? "{}" :
                        (utc.getFunction().getArguments() == null ? "{}" : utc.getFunction().getArguments());
                tcs.add(new ToolCall(utc.getId(),
                        utc.getFunction() == null ? null : utc.getFunction().getName(),
                        args));
            }
        }
        MessageType type = MessageType.TEXT;
        if (role == MessageRole.TOOL) {
            type = MessageType.TOOL_RESULT;
        } else if (!tcs.isEmpty()) {
            type = MessageType.TOOL_CALL;
        }
        return new Msg(role, m.getName(), textOf(m), type,
                m.getToolCallId(), tcs, Collections.emptyMap());
    }

    /**
     * 多模态摊平路径: kernel 的 provider 只把 {@code Msg.content} 当文本下发 (它不读
     * {@code Msg.metadata}), 所以走这条路的图片必然到不了模型。
     * 默认不会走到这里 —— {@code useRelay} 会先要求直连或显式报错, 只有部署方打开
     * {@code z.llm.allow-multimodal-downgrade} 才允许静默丢图。
     */
    private String textOf(UnifiedMessage m) {
        List<ContentPart> parts = m.getContents();
        if (parts == null || parts.isEmpty()) {
            return m.getContent();
        }
        StringBuilder sb = new StringBuilder();
        List<String> dropped = new ArrayList<>();
        for (ContentPart p : parts) {
            if (p == null) {
                continue;
            }
            if (p.getText() != null && !p.getText().isEmpty()) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(p.getText());
            } else if (p.getImageUrl() != null) {
                dropped.add("image_url");
            }
        }
        if (!dropped.isEmpty()) {
            log.warn("message role={} carried {} non-text part(s) {} which were flattened to text "
                            + "because z.llm.allow-multimodal-downgrade is on — the model never saw "
                            + "them, so the answer is text-only by construction",
                    m.getRole(), dropped.size(), dropped);
        }
        return sb.length() == 0 ? m.getContent() : sb.toString();
    }

    private MessageRole parseRole(String role) {
        if (role == null) return MessageRole.USER;
        switch (role.toLowerCase()) {
            case "system": return MessageRole.SYSTEM;
            case "user": return MessageRole.USER;
            case "assistant": return MessageRole.ASSISTANT;
            case "tool": return MessageRole.TOOL;
            case "function": return MessageRole.FUNCTION;
            default: return MessageRole.USER;
        }
    }

    // ---- kernel 响应 → Unified ----

    private UnifiedResponse fromKernelResponse(ChatCompletionsResponse r, ModelRouter.Resolved resolved) {
        UnifiedResponse out = new UnifiedResponse();
        out.setId(r.getId());
        // 对外回显调用方使用的命名空间 id, 而不是 vendor 内部裸 id.
        out.setModel(ModelNames.external(r.getModel(), resolved));
        out.setCreated(System.currentTimeMillis() / 1000L);
        out.setObject("chat.completion");
        List<Choice> choices = new ArrayList<>();
        if (r.getChoices() != null) {
            for (ChatCompletionsResponse.Choice c : r.getChoices()) {
                choices.add(toApiChoice(c));
            }
        }
        out.setChoices(choices);
        TokenUsage u = r.getUsage();
        if (u != null) {
            UsageInfo ui = new UsageInfo(
                    safeInt(u.getPromptTokens()),
                    safeInt(u.getCompletionTokens()),
                    safeInt(u.getTotalTokens()));
            ui.setCachedTokens(safeInt(u.getCacheReadTokens()));
            ui.setCacheWriteTokens(safeInt(u.getCacheWriteTokens()));
            out.setUsage(ui);
        }
        return out;
    }

    private UnifiedStreamChunk fromKernelChunk(ChatCompletionsResponse c, ModelRouter.Resolved resolved) {
        UnifiedStreamChunk chunk = new UnifiedStreamChunk();
        chunk.setId(c.getId());
        // 流式与同步必须回显同一个 id: 此前这里直接透传上游裸名, 同一个模型经两条路
        // 会得到 "gpt-4o" 和 "openai/gpt-4o" 两种答案.
        chunk.setModel(ModelNames.external(c.getModel(), resolved));
        chunk.setCreated(System.currentTimeMillis() / 1000L);
        chunk.setObject("chat.completion.chunk");
        List<Choice> choices = new ArrayList<>();
        if (c.getChoices() != null) {
            for (ChatCompletionsResponse.Choice kc : c.getChoices()) {
                Choice ch = new Choice();
                ch.setIndex(kc.getIndex());
                ch.setFinishReason(kc.getFinishReason());
                Choice.Delta d = new Choice.Delta();
                d.setRole("assistant");
                if (kc.getContent() != null && !kc.getContent().isEmpty()) {
                    d.setContent(kc.getContent());
                }
                if (kc.getToolCalls() != null && !kc.getToolCalls().isEmpty()) {
                    List<com.zifang.z.llm.gateway.api.dto.ToolCall> tcs = new ArrayList<>();
                    for (ToolCall tc : kc.getToolCalls()) {
                        tcs.add(toApiToolCall(tc));
                    }
                    d.setToolCalls(tcs);
                }
                ch.setDelta(d);
                choices.add(ch);
            }
        }
        chunk.setChoices(choices);
        TokenUsage cu = c.getUsage();
        if (cu != null) {
            // 上游在末片回 usage 时必须透传给客户端, 否则流式调用对外永远没有用量.
            UsageInfo ui = new UsageInfo(safeInt(cu.getPromptTokens()),
                    safeInt(cu.getCompletionTokens()),
                    safeInt(cu.getTotalTokens()));
            ui.setCachedTokens(safeInt(cu.getCacheReadTokens()));
            ui.setCacheWriteTokens(safeInt(cu.getCacheWriteTokens()));
            chunk.setUsage(ui);
        }
        return chunk;
    }

    private Choice toApiChoice(ChatCompletionsResponse.Choice c) {
        Choice ch = new Choice();
        ch.setIndex(c.getIndex());
        ch.setFinishReason(c.getFinishReason());
        UnifiedMessage um = new UnifiedMessage();
        um.setRole("assistant");
        um.setContent(c.getContent());
        if (c.getToolCalls() != null && !c.getToolCalls().isEmpty()) {
            List<com.zifang.z.llm.gateway.api.dto.ToolCall> tcs = new ArrayList<>();
            for (ToolCall tc : c.getToolCalls()) {
                tcs.add(toApiToolCall(tc));
            }
            um.setToolCalls(tcs);
        }
        ch.setMessage(um);
        return ch;
    }

    private com.zifang.z.llm.gateway.api.dto.ToolCall toApiToolCall(ToolCall tc) {
        com.zifang.z.llm.gateway.api.dto.ToolCall utc = new com.zifang.z.llm.gateway.api.dto.ToolCall();
        utc.setId(tc.getId());
        utc.setType("function");
        com.zifang.z.llm.gateway.api.dto.ToolCall.FunctionCall fn = new com.zifang.z.llm.gateway.api.dto.ToolCall.FunctionCall();
        fn.setName(tc.getName());
        fn.setArguments(tc.getArgumentsJson());
        utc.setFunction(fn);
        return utc;
    }

    private static Integer safeInt(long v) {
        return (int) Math.min(Integer.MAX_VALUE, Math.max(Integer.MIN_VALUE, v));
    }
}
