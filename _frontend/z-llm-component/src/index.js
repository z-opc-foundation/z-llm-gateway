export * from './services/api.js'
// 主壳 /z-llm/* 挂载 App（对照 z-gw 的 GwApp）
export { default as LlmApp } from './pages/LlmApp.jsx'
// 组件文档页（lead 008 §7）：主壳按统一名字取，各仓一致
export { default as ComponentDocPage } from './pages/ComponentDoc.jsx'
