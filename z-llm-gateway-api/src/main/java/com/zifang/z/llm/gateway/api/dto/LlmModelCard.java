package com.zifang.z.llm.gateway.api.dto;

/**
 * 一条模型卡 — 凭据目录里单个模型的服务元数据.
 *
 * <p>与 {@code allowedModels}（纯字符串白名单）互补：白名单回答"能不能路由"，
 * 卡片回答"这个模型长什么样"（展示名 / 上下文 / 能力位），供 /v1/models 广播
 * 与目录型 provider 的 {@code supportsModel} 判定使用。
 *
 * <p>capabilities 用小写字符串（chat / stream / tools / vision）而非枚举 ——
 * api 模块不依赖 kernel-llm，枚举转换放在消费方（core）。
 */
public class LlmModelCard {

    /** 模型 id（与请求里的 model 字段一致的裸名，如 "zBiz-Text-35B"）。 */
    private String id;

    /** 展示名（如 "Qwen4-35B-A3B (Mac mini)"）。 */
    private String displayName;

    /** 上下文窗口（token 数，未知为 null）。 */
    private Long contextWindow;

    /** 最大输出（token 数，未知为 null）。 */
    private Long maxOutputTokens;

    /** 能力位（chat / stream / tools / vision，可空）。 */
    private java.util.List<String> capabilities;

    public LlmModelCard() {
    }

    public LlmModelCard(String id, String displayName, Long contextWindow, Long maxOutputTokens,
                        java.util.List<String> capabilities) {
        this.id = id;
        this.displayName = displayName;
        this.contextWindow = contextWindow;
        this.maxOutputTokens = maxOutputTokens;
        this.capabilities = capabilities;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }

    public Long getContextWindow() {
        return contextWindow;
    }

    public void setContextWindow(Long contextWindow) {
        this.contextWindow = contextWindow;
    }

    public Long getMaxOutputTokens() {
        return maxOutputTokens;
    }

    public void setMaxOutputTokens(Long maxOutputTokens) {
        this.maxOutputTokens = maxOutputTokens;
    }

    public java.util.List<String> getCapabilities() {
        return capabilities;
    }

    public void setCapabilities(java.util.List<String> capabilities) {
        this.capabilities = capabilities;
    }
}
