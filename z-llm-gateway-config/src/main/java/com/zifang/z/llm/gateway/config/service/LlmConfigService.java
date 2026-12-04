package com.zifang.z.llm.gateway.config.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.zifang.z.llm.gateway.api.dto.LlmCredential;
import com.zifang.z.llm.gateway.config.dto.LlmModelDto;
import com.zifang.z.llm.gateway.config.dto.LlmProviderDto;
import com.zifang.z.llm.gateway.config.dto.RuntimeSyncDto;
import com.zifang.z.llm.gateway.config.dto.ToolTemplateDto;
import com.zifang.z.llm.gateway.config.entity.AgentToolTemplate;
import com.zifang.z.llm.gateway.config.entity.LlmModel;
import com.zifang.z.llm.gateway.config.entity.LlmProvider;
import com.zifang.z.llm.gateway.config.mapper.AgentToolTemplateMapper;
import com.zifang.z.llm.gateway.config.mapper.LlmModelMapper;
import com.zifang.z.llm.gateway.config.mapper.LlmProviderMapper;
import com.zifang.z.llm.gateway.core.registry.LlmManagedRuntime;
import com.zifang.z.meta.api.annotation.BizMethod;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.stream.Collectors;

@Service
public class LlmConfigService {

    @Autowired(required = false)
    private LlmProviderMapper providerMapper;
    @Autowired(required = false)
    private LlmModelMapper modelMapper;
    @Autowired(required = false)
    private AgentToolTemplateMapper toolTemplateMapper;

    /**
     * 网关运行时 (可选). 存在 = 与 z-llm-core 运行时同装, CRUD 后把 DB 配置推给运行时,
     * 使前端新增/修改的供应商+模型立即可被路由. 纯配置面板 (无运行时) 场景下为 null, no-op.
     */
    @Autowired(required = false)
    private LlmManagedRuntime managedRuntime;

    // ==================== Provider ====================

    @BizMethod(name = "listProviders", module = "z-llm-gateway", description = "", operation = BizMethod.Operation.QUERY)
    public List<LlmProviderDto> listProviders() {
        LambdaQueryWrapper<LlmProvider> wrapper = new LambdaQueryWrapper<>();
        wrapper.orderByAsc(LlmProvider::getPriority);
        return providerMapper.selectList(wrapper).stream()
                .map(this::toProviderDto)
                .collect(Collectors.toList());
    }

    @BizMethod(name = "getProvider", module = "z-llm-gateway", description = "", operation = BizMethod.Operation.QUERY)
    public LlmProviderDto getProvider(String providerCode) {
        LambdaQueryWrapper<LlmProvider> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(LlmProvider::getProviderCode, providerCode);
        LlmProvider p = providerMapper.selectOne(wrapper);
        return p != null ? toProviderDto(p) : null;
    }

    @BizMethod(name = "saveProvider", module = "z-llm-gateway", description = "", operation = BizMethod.Operation.CREATE)
    public void saveProvider(LlmProviderDto dto) {
        LlmProvider p = new LlmProvider();
        BeanUtils.copyProperties(dto, p);
        if (dto.getId() != null) {
            providerMapper.updateById(p);
        } else {
            providerMapper.insert(p);
        }
        pushManagedToRuntime();
    }

    @BizMethod(name = "deleteProvider", module = "z-llm-gateway", description = "", operation = BizMethod.Operation.DELETE)
    public void deleteProvider(Long id) {
        providerMapper.deleteById(id);
        // 用户显式删除供应商: 只有 DB 里确实已经没有供应商行时, 才允许把受管凭据清空
        // (否则"从有变全空"的防呆闸会拦下, 删完还得重启进程才能让这些模型下线).
        pushManagedToRuntime(true);
    }

    // ==================== Model ====================

    @BizMethod(name = "listModels", module = "z-llm-gateway", description = "", operation = BizMethod.Operation.QUERY)
    public List<LlmModelDto> listModels(String providerCode) {
        LambdaQueryWrapper<LlmModel> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(LlmModel::getEnabled, 1);
        if (StringUtils.hasText(providerCode)) {
            wrapper.eq(LlmModel::getProviderCode, providerCode);
        }
        wrapper.orderByDesc(LlmModel::getGmtCreate);
        return modelMapper.selectList(wrapper).stream()
                .map(this::toModelDto)
                .collect(Collectors.toList());
    }

    @BizMethod(name = "listModelsByProvider", module = "z-llm-gateway", description = "", operation = BizMethod.Operation.QUERY)
    public List<LlmModelDto> listModelsByProvider(String providerCode) {
        LambdaQueryWrapper<LlmModel> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(LlmModel::getEnabled, 1);
        wrapper.eq(StringUtils.hasText(providerCode), LlmModel::getProviderCode, providerCode);
        return modelMapper.selectList(wrapper).stream()
                .map(this::toModelDto)
                .collect(Collectors.toList());
    }

    @BizMethod(name = "pageModels", module = "z-llm-gateway", description = "", operation = BizMethod.Operation.QUERY)
    public Page<LlmModelDto> pageModels(String providerCode, String keyword, int pageNum, int pageSize) {
        Page<LlmModel> page = new Page<>(pageNum, pageSize);
        LambdaQueryWrapper<LlmModel> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(providerCode)) {
            wrapper.eq(LlmModel::getProviderCode, providerCode);
        }
        if (StringUtils.hasText(keyword)) {
            wrapper.like(LlmModel::getModelName, keyword).or()
                    .like(LlmModel::getModelCode, keyword);
        }
        wrapper.orderByDesc(LlmModel::getGmtCreate);
        Page<LlmModel> result = modelMapper.selectPage(page, wrapper);
        Page<LlmModelDto> dtoPage = new Page<>(result.getCurrent(), result.getSize(), result.getTotal());
        dtoPage.setRecords(result.getRecords().stream().map(this::toModelDto).collect(Collectors.toList()));
        return dtoPage;
    }

    @BizMethod(name = "getModel", module = "z-llm-gateway", description = "", operation = BizMethod.Operation.QUERY)
    public LlmModelDto getModel(String modelCode) {
        LambdaQueryWrapper<LlmModel> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(LlmModel::getModelCode, modelCode);
        LlmModel m = modelMapper.selectOne(wrapper);
        return m != null ? toModelDto(m) : null;
    }

    @BizMethod(name = "saveModel", module = "z-llm-gateway", description = "", operation = BizMethod.Operation.CREATE)
    public void saveModel(LlmModelDto dto) {
        LlmModel m = new LlmModel();
        BeanUtils.copyProperties(dto, m);
        if (dto.getId() != null) {
            modelMapper.updateById(m);
        } else {
            modelMapper.insert(m);
        }
        pushManagedToRuntime();
    }

    @BizMethod(name = "deleteModel", module = "z-llm-gateway", description = "", operation = BizMethod.Operation.DELETE)
    public void deleteModel(Long id) {
        modelMapper.deleteById(id);
        pushManagedToRuntime();
    }

    // ==================== Tool Template ====================

    @BizMethod(name = "listToolTemplates", module = "z-llm-gateway", description = "", operation = BizMethod.Operation.QUERY)
    public List<ToolTemplateDto> listToolTemplates() {
        LambdaQueryWrapper<AgentToolTemplate> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(AgentToolTemplate::getEnabled, 1);
        return toolTemplateMapper.selectList(wrapper).stream()
                .map(this::toToolTemplateDto)
                .collect(Collectors.toList());
    }

    @BizMethod(name = "getToolTemplate", module = "z-llm-gateway", description = "", operation = BizMethod.Operation.QUERY)
    public ToolTemplateDto getToolTemplate(String toolCode) {
        LambdaQueryWrapper<AgentToolTemplate> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(AgentToolTemplate::getToolCode, toolCode);
        AgentToolTemplate t = toolTemplateMapper.selectOne(wrapper);
        return t != null ? toToolTemplateDto(t) : null;
    }

    @BizMethod(name = "saveToolTemplate", module = "z-llm-gateway", description = "", operation = BizMethod.Operation.CREATE)
    public void saveToolTemplate(ToolTemplateDto dto) {
        AgentToolTemplate t = new AgentToolTemplate();
        BeanUtils.copyProperties(dto, t);
        if (dto.getId() != null) {
            toolTemplateMapper.updateById(t);
        } else {
            toolTemplateMapper.insert(t);
        }
    }

    @BizMethod(name = "deleteToolTemplate", module = "z-llm-gateway", description = "", operation = BizMethod.Operation.DELETE)
    public void deleteToolTemplate(Long id) {
        toolTemplateMapper.deleteById(id);
    }

    // ==================== 运行时下发 (DB → 网关运行时) ====================

    /**
     * 把 DB 里启用的供应商/模型全量映射成受管凭据, 推给网关运行时.
     *
     * <p>无运行时 (纯配置面板) 时为 no-op. 有运行时则覆盖式下发: 受管凭据按 alias
     * 合并进凭据池并重建 provider 注册表, 使前端新增/修改的模型立即可被 ModelRouter 路由.
     */
    @BizMethod(name = "把 DB 里启用的供应商/模型全量映射成受管凭据, 推给网关运行时", module = "z-llm-gateway", description = "把 DB 里启用的供应商/模型全量映射成受管凭据, 推给网关运行时. 无运行时 (纯配置面板) 时为 no-op. 有运行时则覆盖式下发: 受管凭据按 alias 合并进凭据池并重建 provider 注册表, 使前端新增/修改的模型立即可被 ModelRouter 路由.", operation = BizMethod.Operation.ACTION)
    public RuntimeSyncDto pushManagedToRuntime() {
        return pushManagedToRuntime(false);
    }

    /**
     * 推送受管凭据; {@code explicitWipe} 表达"调用方明确知道 DB 里已无供应商".
     *
     * <p>只有真删光供应商时受管凭据才会变空, 此时允许清空运行时快照 (否则删完还得重启);
     * 其余来源 (定时对账、手动同步) 一律按普通推送处理, 空集会被防呆闸拦下。
     */
    private RuntimeSyncDto pushManagedToRuntime(boolean explicitWipe) {
        if (managedRuntime == null) {
            return new RuntimeSyncDto(false, false, 0);
        }
        if (providerMapper == null || modelMapper == null) {
            // 无数据源的部署 (只装了配置面板): 没有 DB 就没有可对账的真相, 直接跳过.
            return new RuntimeSyncDto(true, false, 0);
        }
        List<LlmProvider> providers = providerMapper.selectList(null);
        List<LlmModel> models = modelMapper.selectList(null);
        List<LlmCredential> managed = ManagedCredentialMapper.toCredentials(providers, models);
        boolean wipe = explicitWipe && providers != null && providers.isEmpty();
        boolean applied = managedRuntime.applyManaged(managed, wipe);
        return new RuntimeSyncDto(true, applied, managed.size());
    }

    /** 供控制器/运维手动触发一次 DB→运行时同步. */
    @BizMethod(name = "供控制器/运维手动触发一次 DB→运行时同步", module = "z-llm-gateway", description = "供控制器/运维手动触发一次 DB→运行时同步.", operation = BizMethod.Operation.ACTION)
    public RuntimeSyncDto syncRuntime() {
        return pushManagedToRuntime(false);
    }

    // ==================== DTO Converters ====================

    private LlmProviderDto toProviderDto(LlmProvider p) {
        LlmProviderDto dto = new LlmProviderDto();
        BeanUtils.copyProperties(p, dto);
        return dto;
    }

    private LlmModelDto toModelDto(LlmModel m) {
        LlmModelDto dto = new LlmModelDto();
        BeanUtils.copyProperties(m, dto);
        return dto;
    }

    private ToolTemplateDto toToolTemplateDto(AgentToolTemplate t) {
        ToolTemplateDto dto = new ToolTemplateDto();
        BeanUtils.copyProperties(t, dto);
        return dto;
    }
}

