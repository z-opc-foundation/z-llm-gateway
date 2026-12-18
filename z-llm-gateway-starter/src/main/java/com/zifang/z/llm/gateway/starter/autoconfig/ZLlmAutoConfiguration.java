package com.zifang.z.llm.gateway.starter.autoconfig;

import com.zifang.z.llm.gateway.core.auth.AccessControl;
import com.zifang.z.llm.gateway.core.credential.ApiKeyService;
import com.zifang.z.llm.gateway.core.credential.persist.ApiKeyPersistence;
import com.zifang.z.llm.gateway.core.credential.persist.CredentialOverridePersistence;
import com.zifang.z.llm.gateway.core.credential.persist.JsonFileApiKeyPersistence;
import com.zifang.z.llm.gateway.core.credential.persist.JsonFileCredentialOverridePersistence;
import com.zifang.z.llm.gateway.core.credential.persist.NoopApiKeyPersistence;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import com.zifang.z.llm.gateway.core.registry.CredentialOverrideService;
import com.zifang.z.llm.gateway.core.registry.LlmCredentialStore;
import com.zifang.z.llm.gateway.core.registry.LlmManagedRuntime;
import com.zifang.z.llm.gateway.core.realtime.RealtimeAsrTargetResolver;
import com.zifang.z.llm.gateway.starter.realtime.RealtimeAsrHandshakeInterceptor;
import com.zifang.z.llm.gateway.starter.realtime.RealtimeAsrWebSocketConfig;
import com.zifang.z.llm.gateway.starter.realtime.RealtimeAsrWebSocketHandler;
import com.zifang.z.llm.gateway.starter.realtime.StaticRealtimeAsrTargetResolver;
import com.zifang.z.llm.gateway.core.registry.LlmProviderRegistry;
import com.zifang.z.llm.gateway.core.resilience.ProviderInvoker;
import com.zifang.z.llm.gateway.core.router.ModelRouter;
import com.zifang.z.llm.gateway.core.service.ChatGatewayService;
import com.zifang.z.llm.gateway.core.service.EmbeddingService;
import com.zifang.z.llm.gateway.core.service.MultimodalChatRelay;
import com.zifang.z.llm.gateway.core.service.RateLimiter;
import com.zifang.z.llm.gateway.core.service.RerankService;
import com.zifang.z.llm.gateway.core.upstream.LlmHttpUpstream;
import com.zifang.z.llm.gateway.core.upstream.UpstreamHttp;
import com.zifang.z.llm.gateway.core.usage.CallRecordListener;
import com.zifang.z.llm.gateway.core.usage.CallRecordSink;
import com.zifang.z.llm.gateway.core.usage.CompositeCallRecordSink;
import com.zifang.z.llm.gateway.core.usage.DailyTokenCounter;
import com.zifang.z.llm.gateway.core.usage.DailyTokenStore;
import com.zifang.z.llm.gateway.core.usage.DistributedCounterStore;
import com.zifang.z.llm.gateway.core.usage.PriceRegistry;
import com.zifang.z.llm.gateway.core.usage.PriceResolver;
import com.zifang.z.llm.gateway.core.usage.RingBufferCallRecordSink;
import com.zifang.z.llm.gateway.core.usage.UsageLedger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/**
 * z-llm starter 自动装配 — 把网关核心 bean (credential store, registry, gateway service, controllers) 注册到 Spring 容器.
 *
 * <p>Controller 通过 @ComponentScan 自动发现 (z-llm.core.controller 包).
 * <p>本 starter 不依赖 spring-boot-starter-web (由应用方决定是否引入 web 容器).
 *
 * <p>FEATURE066 2026-09-23: 加 @ConditionalOnProperty(name = "z.llm.enabled", havingValue = "true"),
 * 让 z-llm 与 z-opc 内部遗留的 z-agent-llm-gateway-* 共存. 老 Netty 网关走 z-agent.llm-gateway.enabled
 * 控制; 新 Spring MVC 网关走 z.llm.enabled 控制. 两者默认都不启用, 必须显式开.
 * 完全替换后, 此条件可去掉.
 */
@Configuration
@ConditionalOnProperty(name = "z.llm.enabled", havingValue = "true")
@EnableWebMvc
@EnableConfigurationProperties(GatewayProperties.class)
@Import(ZLlmCoreScanConfig.class)
public class ZLlmAutoConfiguration {

    /**
     * bean name 统一加 zLlm 前缀：本 starter 的 bean 类型名都很通用
     * （ApiKeyService、RateLimiter、UsageLedger…），默认 bean id 会和同一应用里的
     *  z-script / z-team 等子模块同名 bean 撞车，导致应用启动即失败。
     */
    @Bean("zLlmCredentialStore")
    public LlmCredentialStore llmCredentialStore(GatewayProperties properties) {
        return new LlmCredentialStore(properties);
    }

    @Bean("zLlmProviderRegistry")
    public LlmProviderRegistry llmProviderRegistry(LlmCredentialStore credentialStore) {
        return new LlmProviderRegistry(credentialStore);
    }

    @Bean("zLlmApiKeyService")
    public ApiKeyService apiKeyService(GatewayProperties properties) {
        // 运行期 key 状态持久化: 配了 z.llm.api-key-store-path 才落文件, 否则默认内存态 (向后兼容).
        ApiKeyPersistence storage = (properties.getApiKeyStorePath() == null
                || properties.getApiKeyStorePath().isBlank())
                ? new NoopApiKeyPersistence()
                : new JsonFileApiKeyPersistence(properties.getApiKeyStorePath());
        return new ApiKeyService(properties, storage);
    }

    @Bean("zLlmRateLimiter")
    public RateLimiter rateLimiter(GatewayProperties properties, DailyTokenCounter dailyTokenCounter,
                                   ObjectProvider<DistributedCounterStore> counterStore) {
        RateLimiter limiter = new RateLimiter(properties);
        // 日闸计数器可被宿主覆盖 (zLlmDailyTokenCounter 是 @ConditionalOnMissingBean);
        // 未覆盖时用进程内实现, 单实例部署语义完整.
        limiter.setDailyTokenCounter(dailyTokenCounter);
        // 分布式计数器 (如 z-cache) 存在时, 限流窗口桶与并发占用改走共享存储,
        // 多实例部署口径全集群一致; 没有则保持进程内桶.
        DistributedCounterStore store = counterStore.getIfAvailable();
        if (store != null) {
            limiter.setCounterStore(store);
        }
        return limiter;
    }

    /**
     * 每日 token 计数器 (默认进程内). 多实例部署时宿主提供共享存储实现
     * (实现 {@code DailyTokenStore} 并覆盖本 bean) 即可换成分布式计数.
     */
    @Bean("zLlmDailyTokenCounter")
    @ConditionalOnMissingBean(DailyTokenCounter.class)
    public DailyTokenCounter dailyTokenCounter(ObjectProvider<DailyTokenStore> store) {
        DailyTokenStore shared = store.getIfAvailable();
        return shared == null ? new DailyTokenCounter() : new DailyTokenCounter(shared);
    }

    /** 调用明细的内存环形缓冲 — 控制面 {@code /z-llm/admin/records} 的数据源. */
    @Bean("zLlmRingBufferCallRecordSink")
    @ConditionalOnMissingBean(RingBufferCallRecordSink.class)
    public RingBufferCallRecordSink ringBufferCallRecordSink(GatewayProperties properties) {
        int size = properties.getCallRecordBufferSize() == null
                ? 1000 : Math.max(1, properties.getCallRecordBufferSize());
        return new RingBufferCallRecordSink(size);
    }

    /**
     * 服务层面向的调用明细出口: 环形缓冲 + 所有旁路 listener (落库/上报等).
     *
     * <p>listener 来自任意模块 (如 z-llm-config 的 DB 落库实现), 通过 ObjectProvider
     * 收集 — 不依赖装配顺序, 配置模块装没装都不影响缓冲本体.
     *
     * <p><b>无条件注册并标 {@code @Primary}</b>: ring bean 自身也实现了 CallRecordSink,
     * 原来的 {@code @ConditionalOnMissingBean(CallRecordSink)} 在 ring 已先注册时 (真实宿主
     * 的评估顺序正是如此) 会误判"已有 sink"而跳过 composite ⇒ DB 落库 listener 永远挂不上
     * (0.1.12 引入落库起一直如此, 2026-12-09 司内模型真枪测试才暴露: ring 有记录、
     * usage_record 表恒空、无失败日志、写线程不存在)。去掉条件 + primary 标注后,
     * byType 注入点 (各 service) 拿到 composite, ring 继续供 admin 按具体类型注入.
     */
    @Bean("zLlmCallRecordSink")
    @org.springframework.context.annotation.Primary
    public CallRecordSink callRecordSink(RingBufferCallRecordSink ring,
                                         ObjectProvider<CallRecordListener> listeners) {
        return new CompositeCallRecordSink(ring,
                listeners.orderedStream().collect(java.util.stream.Collectors.toList()));
    }

    @Bean("zLlmModelRouter")
    public ModelRouter modelRouter(LlmProviderRegistry registry, GatewayProperties properties) {
        return new ModelRouter(registry, properties);
    }

    @Bean("zLlmManagedRuntime")
    public LlmManagedRuntime llmManagedRuntime(LlmCredentialStore credentialStore,
                                               LlmProviderRegistry providerRegistry) {
        return new LlmManagedRuntime(credentialStore, providerRegistry);
    }

    /**
     * 运维覆盖层服务 — 控制面直接改上游凭据, 改完立刻生效.
     *
     * <p>覆盖层落盘到 {@code z.llm.credential-store-path} (配了才落), 重启后自动恢复;
     * 没配就是纯内存态 (重启后覆盖丢失, 但不影响静态配置与 DB 配置面)。
     */
    @Bean("zLlmCredentialOverrideService")
    public CredentialOverrideService credentialOverrideService(GatewayProperties properties,
                                                               LlmCredentialStore credentialStore,
                                                               LlmProviderRegistry providerRegistry) {
        CredentialOverridePersistence persistence = (properties.getCredentialStorePath() == null
                || properties.getCredentialStorePath().isBlank())
                ? new CredentialOverridePersistence.Noop()
                : new JsonFileCredentialOverridePersistence(properties.getCredentialStorePath());
        CredentialOverrideService service = new CredentialOverrideService(credentialStore,
                providerRegistry, persistence);
        service.restore();
        return service;
    }

    @Bean("zLlmProviderInvoker")
    public ProviderInvoker providerInvoker(GatewayProperties properties,
                                           LlmProviderRegistry registry,
                                           LlmCredentialStore credentialStore) {
        return new ProviderInvoker(properties, registry, credentialStore);
    }

    @Bean("zLlmPriceRegistry")
    @ConditionalOnMissingBean(PriceRegistry.class)
    public PriceRegistry priceRegistry() {
        return new PriceRegistry();
    }

    @Bean("zLlmUsageLedger")
    public UsageLedger usageLedger(GatewayProperties properties,
                                   ObjectProvider<PriceResolver> priceResolver) {
        UsageLedger ledger = new UsageLedger(properties);
        PriceResolver resolver = priceResolver.getIfAvailable();
        if (resolver != null) {
            ledger.setPriceResolver(resolver);
        }
        return ledger;
    }

    @Bean("zLlmAccessControl")
    public AccessControl accessControl(GatewayProperties properties, UsageLedger usageLedger) {
        // 注入同一账本实例: 额度校验读的就是 record() 累计出的 cost, 二者必须同源.
        return new AccessControl(properties, usageLedger);
    }

    @Bean("zLlmUpstreamHttp")
    @ConditionalOnMissingBean(UpstreamHttp.class)
    public UpstreamHttp upstreamHttp(GatewayProperties properties) {
        return new LlmHttpUpstream(properties.getUpstreamConnectTimeoutSec(),
                properties.getUpstreamReadTimeoutSec(), properties.getUpstreamWriteTimeoutSec());
    }

    /** 带图片的请求绕过 kernel provider 直连上游 (provider 传不了多模态). */
    @Bean("zLlmMultimodalChatRelay")
    public MultimodalChatRelay multimodalChatRelay(GatewayProperties properties,
                                                    LlmCredentialStore credentialStore,
                                                    ProviderInvoker invoker,
                                                    UsageLedger usageLedger,
                                                    RateLimiter rateLimiter,
                                                    UpstreamHttp upstreamHttp) {
        MultimodalChatRelay relay = new MultimodalChatRelay(credentialStore, invoker, usageLedger,
                rateLimiter, upstreamHttp);
        relay.setProperties(properties);
        return relay;
    }

    @Bean("zLlmEmbeddingService")
    public EmbeddingService embeddingService(GatewayProperties properties,
                                             LlmCredentialStore credentialStore,
                                             ModelRouter router,
                                             ProviderInvoker invoker,
                                             UsageLedger usageLedger,
                                             RateLimiter rateLimiter,
                                             AccessControl accessControl,
                                             UpstreamHttp upstreamHttp,
                                             CallRecordSink callRecordSink) {
        EmbeddingService service = new EmbeddingService(properties, credentialStore, router, invoker,
                usageLedger, rateLimiter, accessControl, upstreamHttp);
        service.setCallRecordSink(callRecordSink);
        return service;
    }

    @Bean("zLlmRerankService")
    public RerankService rerankService(GatewayProperties properties,
                                       LlmCredentialStore credentialStore,
                                       ModelRouter router,
                                       ProviderInvoker invoker,
                                       UsageLedger usageLedger,
                                       RateLimiter rateLimiter,
                                       AccessControl accessControl,
                                       UpstreamHttp upstreamHttp,
                                       CallRecordSink callRecordSink) {
        RerankService service = new RerankService(properties, credentialStore, router, invoker,
                usageLedger, rateLimiter, accessControl, upstreamHttp);
        service.setCallRecordSink(callRecordSink);
        return service;
    }

    @Bean("zLlmChatGatewayService")
    public ChatGatewayService chatGatewayService(LlmProviderRegistry registry,
                                                 LlmCredentialStore credentialStore,
                                                 ModelRouter router,
                                                 ProviderInvoker invoker,
                                                 UsageLedger usageLedger,
                                                 RateLimiter rateLimiter,
                                                 AccessControl accessControl,
                                                 GatewayProperties properties,
                                                 MultimodalChatRelay relay,
                                                 CallRecordSink callRecordSink) {
        ChatGatewayService service = new ChatGatewayService(registry, credentialStore, router, invoker,
                usageLedger, rateLimiter, accessControl, properties);
        service.setRelay(relay);
        service.setCallRecordSink(callRecordSink);
        return service;
    }


    // ── 实时语音 ASR WebSocket 代理 ──

    @Bean("zLlmRealtimeAsrTargetResolver")
    public RealtimeAsrTargetResolver staticRealtimeAsrTargetResolver(GatewayProperties properties) {
        return new StaticRealtimeAsrTargetResolver(properties);
    }

    @Bean("zLlmRealtimeAsrHandshakeInterceptor")
    @ConditionalOnProperty(name = "z.llm.realtime-asr.enabled", havingValue = "true", matchIfMissing = true)
    public RealtimeAsrHandshakeInterceptor realtimeAsrHandshakeInterceptor(
            ApiKeyService apiKeyService,
            RealtimeAsrTargetResolver targetResolver,
            GatewayProperties properties,
            UsageLedger usageLedger) {
        return new RealtimeAsrHandshakeInterceptor(apiKeyService, targetResolver, properties, usageLedger);
    }

    @Bean("zLlmRealtimeAsrWebSocketHandler")
    @ConditionalOnProperty(name = "z.llm.realtime-asr.enabled", havingValue = "true", matchIfMissing = true)
    public RealtimeAsrWebSocketHandler realtimeAsrWebSocketHandler(UsageLedger usageLedger,
                                                                   CallRecordSink callRecordSink) {
        return new RealtimeAsrWebSocketHandler(usageLedger, callRecordSink);
    }

    @Bean("zLlmRealtimeAsrWebSocketConfig")
    @ConditionalOnProperty(name = "z.llm.realtime-asr.enabled", havingValue = "true", matchIfMissing = true)
    public RealtimeAsrWebSocketConfig realtimeAsrWebSocketConfig(
            RealtimeAsrWebSocketHandler handler,
            RealtimeAsrHandshakeInterceptor interceptor) {
        return new RealtimeAsrWebSocketConfig(handler, interceptor);
    }
}
