package com.zifang.z.llm.gateway.starter.autoconfig;

import com.zifang.z.cache.client.ZCacheClient;
import com.zifang.z.llm.gateway.core.usage.DailyTokenStore;
import com.zifang.z.llm.gateway.core.usage.DistributedCounterStore;
import com.zifang.z.llm.gateway.core.usage.ZCacheCounterStore;
import com.zifang.z.llm.gateway.core.usage.ZCacheDailyTokenStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigureAfter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * z-cache 分布式限流自动装配 — 多实例部署时把限流/日计数放到共享缓存.
 *
 * <p>开关 {@code z.llm.zcache.enabled=true}; 需要 classpath 上有 z-cache-client
 * (本仓把它当 provided/optional 依赖, 不传递) —— 客户端不在时这段自动配置整体不装配,
 * 网关退回进程内限流, 功能不缺只是口径不跨实例。
 */
@Configuration
@ConditionalOnClass(ZCacheClient.class)
@ConditionalOnProperty(name = "z.llm.zcache.enabled", havingValue = "true")
@EnableConfigurationProperties(ZLlmZCacheProperties.class)
@AutoConfigureAfter(ZLlmAutoConfiguration.class)
public class ZLlmZCacheAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(ZLlmZCacheAutoConfiguration.class);

    @Bean("zLlmZCacheClient")
    @ConditionalOnMissingBean(ZCacheClient.class)
    public ZCacheClient zCacheClient(ZLlmZCacheProperties properties) {
        ZCacheClient client = new ZCacheClient(properties.getHost(), properties.getPort());
        client.connect();
        log.info("z-cache client connected: {}:{}", properties.getHost(), properties.getPort());
        return client;
    }

    /** 分布式计数器 (限流窗口桶 + 并发占用). */
    @Bean("zLlmDistributedCounterStore")
    @ConditionalOnMissingBean(DistributedCounterStore.class)
    public DistributedCounterStore distributedCounterStore(ZCacheClient client) {
        return new ZCacheCounterStore(client);
    }

    /** 每日 token 计数的共享实现. */
    @Bean("zLlmDailyTokenStore")
    @ConditionalOnMissingBean(DailyTokenStore.class)
    public DailyTokenStore dailyTokenStore(ZCacheClient client, ZLlmZCacheProperties properties) {
        return new ZCacheDailyTokenStore(client, properties.getDailyTtlSeconds());
    }
}
