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
    /** 缓存命中价, 每百万 token; null = 缓存命中部分免费. */
    private Double cacheReadPerMillion;
    /** 缓存写回价, 每百万 token; null = 回落输入价. */
    private Double cacheWritePerMillion;
    /** 忙时输入价; null = 该模型输入不分档. */
    private Double peakInputPerMillion;
    /** 忙时输出价; null = 回落实时输出价. */
    private Double peakOutputPerMillion;
    /** 忙时缓存命中价; null = 回落实时缓存命中价. */
    private Double peakCacheReadPerMillion;
    /** 忙时缓存写回价; null = 回落实时缓存写回价. */
    private Double peakCacheWritePerMillion;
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

    public Double getCacheReadPerMillion() {
        return cacheReadPerMillion;
    }

    public void setCacheReadPerMillion(Double cacheReadPerMillion) {
        this.cacheReadPerMillion = cacheReadPerMillion;
    }

    public Double getCacheWritePerMillion() {
        return cacheWritePerMillion;
    }

    public void setCacheWritePerMillion(Double cacheWritePerMillion) {
        this.cacheWritePerMillion = cacheWritePerMillion;
    }

    public Double getPeakInputPerMillion() {
        return peakInputPerMillion;
    }

    public void setPeakInputPerMillion(Double peakInputPerMillion) {
        this.peakInputPerMillion = peakInputPerMillion;
    }

    public Double getPeakOutputPerMillion() {
        return peakOutputPerMillion;
    }

    public void setPeakOutputPerMillion(Double peakOutputPerMillion) {
        this.peakOutputPerMillion = peakOutputPerMillion;
    }

    public Double getPeakCacheReadPerMillion() {
        return peakCacheReadPerMillion;
    }

    public void setPeakCacheReadPerMillion(Double peakCacheReadPerMillion) {
        this.peakCacheReadPerMillion = peakCacheReadPerMillion;
    }

    public Double getPeakCacheWritePerMillion() {
        return peakCacheWritePerMillion;
    }

    public void setPeakCacheWritePerMillion(Double peakCacheWritePerMillion) {
        this.peakCacheWritePerMillion = peakCacheWritePerMillion;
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
