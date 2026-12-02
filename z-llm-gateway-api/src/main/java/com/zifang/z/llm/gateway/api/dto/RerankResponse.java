package com.zifang.z.llm.gateway.api.dto;

import com.zifang.util.json.annotation.JsonSerialize;

import java.util.ArrayList;
import java.util.List;

/**
 * POST /v1/rerank 响应体 — 与 Cohere/Jina 的线上格式对齐:
 * {@code {results: [{index, relevance_score, document?}], model}}.
 *
 * <p>results 按相关度降序排列 (与 Cohere 一致), 调用方可以直接按序取 top_n.
 */
public class RerankResponse {

    private String model;

    private List<Item> results = new ArrayList<>();

    private UsageInfo usage;

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public List<Item> getResults() {
        return results;
    }

    public void setResults(List<Item> results) {
        this.results = results;
    }

    public UsageInfo getUsage() {
        return usage;
    }

    public void setUsage(UsageInfo usage) {
        this.usage = usage;
    }

    public static class Item {
        /** 被重排文档在请求 documents[] 里的下标. */
        private Integer index;
        @JsonSerialize(name = "relevance_score")
        private Double relevanceScore;
        /** return_documents=true 时回填的原文档文本. */
        private String document;

        public Item() {
        }

        public Item(Integer index, Double relevanceScore) {
            this.index = index;
            this.relevanceScore = relevanceScore;
        }

        public Integer getIndex() {
            return index;
        }

        public void setIndex(Integer index) {
            this.index = index;
        }

        public Double getRelevanceScore() {
            return relevanceScore;
        }

        public void setRelevanceScore(Double relevanceScore) {
            this.relevanceScore = relevanceScore;
        }

        public String getDocument() {
            return document;
        }

        public void setDocument(String document) {
            this.document = document;
        }
    }
}
