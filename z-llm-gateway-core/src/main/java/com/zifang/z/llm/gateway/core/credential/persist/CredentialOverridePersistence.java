package com.zifang.z.llm.gateway.core.credential.persist;

import com.zifang.z.llm.gateway.api.dto.LlmCredential;

import java.util.List;

/**
 * 运维覆盖层凭据的持久化 SPI.
 *
 * <p>与 {@link ApiKeyPersistence} 同构: 存的是"运行期被运维改过的上游凭据",
 * 重启后要靠它恢复, 否则改一次 key 重启就丢。
 */
public interface CredentialOverridePersistence {

    /** 落盘当前覆盖层. */
    void save(List<LlmCredential> overrides);

    /** 读回覆盖层; 没有文件时返回空列表. */
    List<LlmCredential> load();

    /** 空实现 — 不配置持久化路径时用. */
    class Noop implements CredentialOverridePersistence {

        @Override
        public void save(List<LlmCredential> overrides) {
        }

        @Override
        public List<LlmCredential> load() {
            return List.of();
        }
    }
}
