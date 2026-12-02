package com.zifang.z.llm.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.ArrayList;
import java.util.List;

/**
 * POST /v1/rerank 请求体 — 行业通行的 Cohere/Jina 形状:
 * {@code {model, query, documents[], top_n, return_documents}}.
 *
 * <p>documents 目前只收字符串数组 (纯文本片段); 结构化文档不是各家通行的写法,
 * 网关不替调用方做展平。
 */
public class RerankRequest {

    private String model;
    private String query;
    private List<String> documents;

    /** 最多返回前几条; null/<=0 = 全量返回. */
    @JsonProperty("top_n")
    private Integer topN;

    /** true = 结果里带回原文档文本 (按 index 从请求里的 documents 回填). */
    @JsonProperty("return_documents")
    private Boolean returnDocuments;

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public String getQuery() {
        return query;
    }

    public void setQuery(String query) {
        this.query = query;
    }

    public List<String> getDocuments() {
        return documents == null ? new ArrayList<>() : documents;
    }

    public void setDocuments(List<String> documents) {
        this.documents = documents;
    }

    public Integer getTopN() {
        return topN;
    }

    public void setTopN(Integer topN) {
        this.topN = topN;
    }

    public Boolean getReturnDocuments() {
        return returnDocuments;
    }

    public void setReturnDocuments(Boolean returnDocuments) {
        this.returnDocuments = returnDocuments;
    }
}
