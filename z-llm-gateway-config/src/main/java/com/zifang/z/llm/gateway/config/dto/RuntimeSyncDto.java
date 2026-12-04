package com.zifang.z.llm.gateway.config.dto;

/**
 * 一次 DB → 网关运行时对账的结果.
 *
 * <p>{@code runtimePresent} 区分"没有运行时" (纯配置面板部署) 与"推送被防呆闸拒绝":
 * 前者是正常形态, 后者是异常, 调用方要能一眼分开。
 */
public class RuntimeSyncDto {

    /** 部署里是否装了网关运行时 (没装则配置面只落库, 不推运行时). */
    private boolean runtimePresent;

    /** 推送是否被接受; false = 被"从有变全空"防呆闸拒绝, 运行时保持旧快照. */
    private boolean applied;

    /** 本次下发的受管凭据条数. */
    private int credentials;

    public RuntimeSyncDto() {
    }

    public RuntimeSyncDto(boolean runtimePresent, boolean applied, int credentials) {
        this.runtimePresent = runtimePresent;
        this.applied = applied;
        this.credentials = credentials;
    }

    public boolean isRuntimePresent() {
        return runtimePresent;
    }

    public void setRuntimePresent(boolean runtimePresent) {
        this.runtimePresent = runtimePresent;
    }

    public boolean isApplied() {
        return applied;
    }

    public void setApplied(boolean applied) {
        this.applied = applied;
    }

    public int getCredentials() {
        return credentials;
    }

    public void setCredentials(int credentials) {
        this.credentials = credentials;
    }
}
