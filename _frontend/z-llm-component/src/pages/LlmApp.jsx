/** LLM 中心宿主嵌入壳：主壳以 /z-llm/* 挂载，API/token 走宿主口径。 */
import {useMemo} from 'react'
import {Navigate, Route, Routes} from 'react-router-dom'
import {createRequest} from '@yuku123/z-frontend-common'
import Provider from './Provider'
import Model from './Model'
import ComponentDocPage from './ComponentDoc.jsx'
import {bindLlmRequest} from '../services/api'

/**
 * 宿主嵌入形态的 App（对照 z-gw 的 GwApp）：内部相对路由，挂载期注入请求实例。
 *
 * @param apiBase 配置面前缀 —— z-opc 主壳的 LlmConfigController 是 /api/z-llm/config
 * @param tokenKey 宿主 localStorage 里的 token key（z-opc 主壳是 'token'；suit 独立跑不经过本组件）
 */
export default function LlmApp({apiBase = '/api/z-llm/config', tokenKey = 'token'}) {
    // 绑定必须在渲染期同步完成：子页（Provider/Model）的 useEffect 先于父组件
    // 的 useEffect 执行，放进 effect 里首屏请求会打到默认实例（suit 的 /llm-center）。
    // ⚠ 不能在卸载 effect 里解绑：StrictMode（z-opc 主壳 dev 开着）会模拟一次
    //   卸载-重挂 ⇒ 清理把渲染期绑定洗成 null，后续一切请求回落默认实例
    //   （本地实测 /z-llm/models 打到 /llm-center/model/list）。模块级单例换绑
    //   本身幂等，宿主卸载后留着旧实例无副作用 ⇒ 只绑不解。
    const instance = useMemo(() => createRequest({baseURL: apiBase, tokenKey}), [apiBase, tokenKey])
    bindLlmRequest(instance)

    return (
        <Routes>
            <Route index element={<Navigate to="providers" replace/>}/>
            <Route path="providers" element={<Provider/>}/>
            <Route path="models" element={<Model/>}/>
            <Route path="docs" element={<ComponentDocPage/>}/>
        </Routes>
    )
}
