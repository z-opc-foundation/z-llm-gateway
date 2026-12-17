package com.zifang.z.llm.gateway.core.realtime;

/**
 * 实时 ASR 代理目标解析：按请求的模型名解析出上游 WS 目标。
 *
 * <p>默认实现来自网关静态配置；配置面模块（{@code z-llm-config}）接入后由 DB 中的
 * ASR 模型/供应商行提供，并以静态配置兜底。
 */
public interface RealtimeAsrTargetResolver {

    /**
     * @param model 请求 ?model= 指定的模型名（空/null 时取默认 ASR 模型）
     * @return 上游目标；模型不可用（不存在/未启用/非 ASR/上游地址缺失）返回 null
     */
    RealtimeAsrTarget resolve(String model);

    /** 默认 ASR 模型名（请求未带 model 时使用）；无可用模型返回 null */
    String defaultModel();
}
