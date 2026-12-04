package com.zifang.z.llm.gateway.starter.autoconfig;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * z-cache 接入配置 (前缀 {@code z.llm.zcache}).
 *
 * <p>多实例部署时把限流与每日 token 计数放到共享缓存上, 让口径全集群一致;
 * 单实例部署不用配这组参数 (进程内实现语义完整)。
 */
@ConfigurationProperties(prefix = "z.llm.zcache")
public class ZLlmZCacheProperties {

    /** z-cache 服务地址. */
    private String host = "127.0.0.1";

    /** z-cache 服务端口. */
    private int port = 6379;

    /** 键前缀 (多套网关共用一个缓存时区分开). */
    private String keyPrefix = "zllm:";

    /** 每日 token 计数的过期秒数 (给到一天多一点, 跨天由缓存回收). */
    private long dailyTtlSeconds = 172800L;

    public String getHost() {
        return host;
    }

    public void setHost(String host) {
        this.host = host;
    }

    public int getPort() {
        return port;
    }

    public void setPort(int port) {
        this.port = port;
    }

    public String getKeyPrefix() {
        return keyPrefix;
    }

    public void setKeyPrefix(String keyPrefix) {
        this.keyPrefix = keyPrefix;
    }

    public long getDailyTtlSeconds() {
        return dailyTtlSeconds;
    }

    public void setDailyTtlSeconds(long dailyTtlSeconds) {
        this.dailyTtlSeconds = dailyTtlSeconds;
    }
}
