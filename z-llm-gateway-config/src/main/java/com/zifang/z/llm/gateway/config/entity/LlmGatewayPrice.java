package com.zifang.z.llm.gateway.config.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.zifang.z.meta.api.annotation.BizField;
import com.zifang.z.meta.api.annotation.BizModel;

import java.time.LocalDateTime;

/**
 * 模型标价 — 版本化: 每次调价插入新行 (id 即版本号), 旧行置 superseded 保留作调价记录.
 *
 * <p>价格键与静态 pricing 同形: {@code modelKey} 为 "vendor/model" 精确键或裸 model 键.
 */
@BizModel(name = "z_llm_gateway_price", module = "z-llm-gateway", description = "z_llm_gateway_price")
@TableName("z_llm_gateway_price")
public class LlmGatewayPrice {

    /** active = 当前生效价; superseded = 历史版本 (调价记录). */
    public static final int STATUS_ACTIVE = 1;
    public static final int STATUS_SUPERSEDED = 0;

    @TableId(type = IdType.AUTO)
    @BizField(name = "id", type = BizField.FieldType.INTEGER)
    private Long id;
    @BizField(name = "modelKey", type = BizField.FieldType.STRING)
    private String modelKey;
    @BizField(name = "promptPerMillion", type = BizField.FieldType.DECIMAL)
    private Double promptPerMillion;
    @BizField(name = "completionPerMillion", type = BizField.FieldType.DECIMAL)
    private Double completionPerMillion;
    @BizField(name = "imageInputPerMillion", type = BizField.FieldType.DECIMAL)
    private Double imageInputPerMillion;
    @BizField(name = "discount", type = BizField.FieldType.DECIMAL)
    private Double discount;
    @BizField(name = "status", type = BizField.FieldType.INTEGER)
    private Integer status;
    @BizField(name = "remark", type = BizField.FieldType.STRING)
    private String remark;
    @BizField(name = "gmtCreate", type = BizField.FieldType.DATETIME)
    private LocalDateTime gmtCreate;
    @BizField(name = "gmtModified", type = BizField.FieldType.DATETIME)
    private LocalDateTime gmtModified;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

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

    public Integer getStatus() {
        return status;
    }

    public void setStatus(Integer status) {
        this.status = status;
    }

    public String getRemark() {
        return remark;
    }

    public void setRemark(String remark) {
        this.remark = remark;
    }

    public LocalDateTime getGmtCreate() {
        return gmtCreate;
    }

    public void setGmtCreate(LocalDateTime gmtCreate) {
        this.gmtCreate = gmtCreate;
    }

    public LocalDateTime getGmtModified() {
        return gmtModified;
    }

    public void setGmtModified(LocalDateTime gmtModified) {
        this.gmtModified = gmtModified;
    }
}
