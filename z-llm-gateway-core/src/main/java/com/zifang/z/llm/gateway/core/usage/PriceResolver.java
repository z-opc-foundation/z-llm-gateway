package com.zifang.z.llm.gateway.core.usage;

import com.zifang.z.llm.gateway.api.dto.Vendor;

/**
 * 有效价解析 SPI — 计费时"这个模型现在卖多少钱"的唯一入口.
 *
 * <p>core 不碰 DB: 默认无实现 (走 {@code z.llm.pricing} 静态配置); 引入 z-llm-gateway-config
 * 的部署由它提供 DB 管理价实现 (版本化标价 + 折扣 + 图片输入价), 推入运行时后立即生效.
 */
public interface PriceResolver {

    /**
     * 解析模型的当前有效价.
     *
     * @param vendor    命中的厂商 (可为 null)
     * @param bareModel 裸模型名 (不带 vendor 前缀)
     * @return null = 该模型没有配价 (是否拒绝调用由 {@code z.llm.reject-unpriced} 决定)
     */
    ResolvedPrice resolve(Vendor vendor, String bareModel);
}
