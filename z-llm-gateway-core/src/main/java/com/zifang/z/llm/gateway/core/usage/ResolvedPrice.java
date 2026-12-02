package com.zifang.z.llm.gateway.core.usage;

/**
 * 一次解析命中的有效价 — 已含折扣, 供计费直接使用.
 *
 * <p>三价口径: 输入价 / 输出价 / 图片输入价 (可选); 折扣作用于三价 (售价 = 标价 × 折扣).
 * {@code version} 是标价版本号: DB 管理价的版本自增, 静态配置价为 0, 计入调用明细供调价对账.
 */
public final class ResolvedPrice {

    private final double promptPerMillion;
    private final double completionPerMillion;
    /** null = 未单列图片输入价, 按 prompt 价计. */
    private final Double imageInputPerMillion;
    /** null 或 1.0 = 无折扣. */
    private final Double discount;
    private final long version;

    public ResolvedPrice(double promptPerMillion, double completionPerMillion,
                         Double imageInputPerMillion, Double discount, long version) {
        this.promptPerMillion = promptPerMillion;
        this.completionPerMillion = completionPerMillion;
        this.imageInputPerMillion = imageInputPerMillion;
        this.discount = discount;
        this.version = version;
    }

    public static ResolvedPrice flat(double promptPerMillion, double completionPerMillion) {
        return new ResolvedPrice(promptPerMillion, completionPerMillion, null, null, 0L);
    }

    private double factor() {
        return discount == null ? 1.0d : discount;
    }

    /** 有效输入价 (已乘折扣), 每百万 token. */
    public double effectivePromptPerMillion() {
        return promptPerMillion * factor();
    }

    /** 有效输出价 (已乘折扣), 每百万 token. */
    public double effectiveCompletionPerMillion() {
        return completionPerMillion * factor();
    }

    /** 有效图片输入价 (已乘折扣); 未单列时回落到输入价. */
    public double effectiveImagePerMillion() {
        return (imageInputPerMillion == null ? promptPerMillion : imageInputPerMillion) * factor();
    }

    public long version() {
        return version;
    }
}
