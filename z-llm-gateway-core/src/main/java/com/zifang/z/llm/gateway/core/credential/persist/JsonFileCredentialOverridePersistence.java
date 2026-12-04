package com.zifang.z.llm.gateway.core.credential.persist;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zifang.z.llm.gateway.api.dto.LlmCredential;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

/**
 * 覆盖层凭据落 JSON 文件 — 写临时文件 + 原子 move, 避免写一半留下损坏文件.
 *
 * <p>文件里含上游 apiKey 明文, 路径 {@code z.llm.credential-store-path} 必须放在
 * 运行方能管控的位置 (与 {@code z.llm.api-key-store-path} 同级别的密钥材料)。
 */
public class JsonFileCredentialOverridePersistence implements CredentialOverridePersistence {

    private static final Logger log = LoggerFactory.getLogger(JsonFileCredentialOverridePersistence.class);

    private final Path storePath;
    private final ObjectMapper mapper;

    public JsonFileCredentialOverridePersistence(String storePath) {
        this(java.nio.file.Paths.get(storePath));
    }

    public JsonFileCredentialOverridePersistence(Path storePath) {
        this.storePath = storePath;
        this.mapper = new ObjectMapper();
    }

    @Override
    public synchronized void save(List<LlmCredential> overrides) {
        try {
            if (storePath.getParent() != null) {
                Files.createDirectories(storePath.getParent());
            }
            Path tmp = storePath.resolveSibling(storePath.getFileName() + ".tmp");
            Files.write(tmp, mapper.writeValueAsBytes(overrides == null ? List.of() : overrides));
            Files.move(tmp, storePath, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            log.info("persisted credential overrides to {} ({} entries)", storePath,
                    overrides == null ? 0 : overrides.size());
        } catch (IOException e) {
            // 落盘失败不阻断主流程: 网关照常服务, 只是重启后这次变更不保留.
            log.warn("failed to persist credential overrides to {}: {}", storePath, e.toString());
        }
    }

    @Override
    public synchronized List<LlmCredential> load() {
        if (!Files.exists(storePath)) {
            return List.of();
        }
        try {
            byte[] bytes = Files.readAllBytes(storePath);
            if (bytes.length == 0) {
                return List.of();
            }
            return mapper.readValue(bytes, new TypeReference<List<LlmCredential>>() { });
        } catch (IOException e) {
            log.warn("failed to load credential overrides from {}: {}", storePath, e.toString());
            return List.of();
        }
    }
}
