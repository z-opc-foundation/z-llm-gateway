/**
 * z-llm API client：供应商/模型 CRUD（端点形状对齐 z-llm-gateway-config 的 LlmConfigController）。
 *
 * 默认实例服务 suit 独立跑（suit 侧反代把 /llm-center/** 送到后端）；
 * 主壳嵌入时由 LlmApp 挂载期 bindLlmRequest 注入宿主实例（baseURL=/api/z-llm/config、
 * token 用宿主的 key）。方法路径一律不带前缀，前缀归属各形态的 base。
 */
import {createRequest} from '@yuku123/z-frontend-common'

const request = createRequest({baseURL: '/llm-center', tokenKey: 'zllm_token'})

export default request

export function configureLlm(config) {
    if (config && config.apiBase !== undefined) {
        request.defaults.baseURL = config.apiBase
    }
}

/**
 * 宿主注入请求实例（主壳嵌入形态）。
 *
 * suit 独立跑时用上面这份默认实例（token 存 zllm_token）；主壳嵌入时 token 在宿主
 * 自己的 key（z-opc 是 'token'）、API 前缀也不同（/api/z-llm/config），由宿主侧
 * LlmApp 挂载期 createRequest 后注入，卸载时还原 —— 组件页面只认 llmApi，不感知两形态差异。
 */
let activeRequest = null
export function bindLlmRequest(instance) {
    activeRequest = instance || null
}
function active() {
    return activeRequest || request
}

export const llmApi = {
    providerList: () => active().get('/provider/list'),
    providerCreate: (data) => active().post('/provider/create', data),
    providerUpdate: (data) => active().post('/provider/update', data),
    providerDelete: (id) => active().post('/provider/delete', {id}),

    modelList: () => active().get('/model/list'),
    modelCreate: (data) => active().post('/model/create', data),
    modelUpdate: (data) => active().post('/model/update', data),
    modelDelete: (id) => active().post('/model/delete', {id}),
}
