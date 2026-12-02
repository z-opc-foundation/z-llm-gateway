package com.zifang.z.llm.gateway.config.dto;

/**
 * 调价请求 — 每次提交生成新标价版本, 旧版本自动废弃为调价记录.
 */
public class LlmPriceChangeDto {

    /** 价格键: "vendor/model" 精确键或裸 model 键. */
    private String modelKey;
    /** 输入价, 每百万 token. */
    private Double promptPerMillion;
    /** 输出价, 每百万 token. */
    private Double completionPerMillion;
    /** 图片输入价, 每百万 token; null = 按 prompt 价计. */
    private Double imageInputPerMillion;
    /** 售价折扣 (0-1]; null = 无折扣. */
    private Double discount;
    /** 调价原因/备注, 进调价记录. */
    private String remark;

    public String getModelKey() {
        return modelKey;
    }

    public void setModelKey(String modelKey) {
        this.modelKey = modelKey;
    }

    public Double getPromptPerMillion() {
        return promptPerMillion;
    }

    public void setPromptPerMillion(Double promptPerMillion) {
        this.promptPerMillion = promptPerMillion;
    }

    public Double getCompletionPerMillion() {
        return completionPerMillion;
    }

    public void setCompletionPerMillion(Double completionPerMillion) {
        this.completionPerMillion = completionPerMillion;
    }

    public Double getImageInputPerMillion() {
        return imageInputPerMillion;
    }

    public void setImageInputPerMillion(Double imageInputPerMillion) {
        this.imageInputPerMillion = imageInputPerMillion;
    }

    public Double getDiscount() {
        return discount;
    }

    public void setDiscount(Double discount) {
        this.discount = discount;
    }

    public String getRemark() {
        return remark;
    }

    public void setRemark(String remark) {
        this.remark = remark;
    }
}
