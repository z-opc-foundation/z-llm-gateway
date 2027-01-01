# z-llm-gateway

> LLM 网关 —— 对外一张 **OpenAI Chat Completions / Anthropic Messages** 双协议面，对内一张多 vendor 凭据池。

它把"各家模型 API 形状不一样、密钥散落、用量没人记账"这三件事收在一层：调用方只会说 OpenAI 或
Anthropic 的话，网关负责鉴权（自己签发的 ApiKey）、模型路由、采样参数按 vendor 下沉、同 vendor
多凭据 failover 与冷却、RPM/TPM/并发三口径限流，以及按 `z.llm.pricing` 的 token 记账。
上游真正打 HTTP 的那段代码不在本仓 —— 由 `z-agent-kernel-llm` 的 provider 承担，本仓只做编排。

---

## 📋 基本信息

| 字段 | 值 |
|------|-----|
| **仓库** | `z-llm-gateway`（LLM Gateway，中心化协议面） |
| **Maven 坐标** | `io.github.yuku123:z-llm-gateway`（聚合 pom）+ `z-llm-gateway-api` / `z-llm-gateway-core` / `z-llm-gateway-starter` / `z-llm-gateway-config` / `z-llm-gateway-admin` |
| **当前版本** | `0.1.15`（根 POM `<revision>`，CI-friendly versions + 常开 `flatten-maven-plugin`（`oss` 模式，剥 parent）） |
| **父项目** | `io.github.yuku123:z-boot-parent:1.2.6`（`<relativePath/>` 留空，parent 在 repo1 不在磁盘；2026-09-29 从"无 parent 自包含"迁过来，版本键由 12 格收到 9 格） |
| **Maven Central** | 已发布并实测（2026-10-24 逐件 ranged GET）：`0.1.9` 的 `z-llm-gateway`（聚合，仅 pom）/ `z-llm-gateway-api` / `z-llm-gateway-core` / `z-llm-gateway-starter` / `z-llm-gateway-config` 全 200；**`z-llm-gateway-admin` 未发**（`0.1.7` / `0.1.8` / `0.1.9` 三版 pom 实测均 404）。`maven-metadata.xml` 的 `latest`/`release` 均为 `0.1.9`。改名前的旧坐标 `z-llm` / `z-llm-api` / `z-llm-core` / `z-llm-starter` / `z-llm-admin` 只到 `0.1.7`（`0.1.8` 起实测 404） |
| **版本对齐** | 接入面 pin 现在在 `z-boot-parent`（`z-boot-fleet` 文件夹已退役）：`<z-llm.version>0.1.7</z-llm.version>`，**落后本仓 `<revision>0.1.9` 一格**（2026-11-06 已抬到 0.1.10 并发布）——`z-boot-parent` 抬格后本仓这批坐标才会被消费方按 `0.1.7` 解析 |
| **模块数** | 5（`z-llm-gateway-api` / `z-llm-gateway-core` / `z-llm-gateway-starter` / `z-llm-gateway-config` / `z-llm-gateway-admin`，全部在 reactor 里；`maven.deploy.skip` 命中 0 处，但 admin 仍**不在** Central 上） |
| **默认端口** | 不适用 —— 本仓是库 + starter，**没有** bootable 主类、`application*.yml` 或 `server.port`（实测全仓 0 个 `application*` 文件）。端点挂在宿主应用的端口与 context-path 之下 |
| **运行口径** | Java 17 · Spring Boot 3.3.13 · `javax.servlet` |
| **配置前缀** | `z.llm`（`GatewayProperties`），总开关 `z.llm.enabled` |
| **最近更新** | 2026-09-30 |

---

## 🎯 能力清单

每一条都能对应到 `z-llm-gateway-core/src/main/java/com/zifang/z/llm/gateway/core/` 下的一个类（最后两行落在
`z-llm-gateway-starter` 与 `z-llm-gateway-admin`）：

| 能力 | 实现 | 说明 |
|------|------|------|
| OpenAI 协议面 | `controller/OpenAIController` | `POST /v1/chat/completions`（非流式 + SSE）、`POST /v1/embeddings`、`POST /v1/rerank`、`GET /v1/models`、`GET /v1/models/**` |
| Anthropic 协议面 | `controller/AnthropicController` | `POST /v1/messages`（含原生事件帧序流式）、`POST /v1/messages/count_tokens` |
| 调用方鉴权 | `credential/AuthorizationExtractor` + `credential/ApiKeyService` | `Authorization: Bearer <key>`，也认 Anthropic 客户端习惯的 `x-api-key`；过期由 `expiresAt` 判定 |
| 请求映射 | `mapper/OpenAIRequestMapper`、`mapper/AnthropicRequestMapper` | 线格式 ↔ `UnifiedRequest`；Anthropic 的 `system` 上提/回落、`tool_result` 归位 |
| 采样参数下沉 | `params/ParamTranslator` | 按 vendor 过滤 + 改名后经 `providerParams` 透传（Anthropic 对多余 top-level 字段报 400，不能无脑全量透传） |
| 模型路由 | `router/ModelRouter` | 别名 → vendor 前缀 → provider 能力判定，四步全空才 404 |
| 凭据保管与 provider 装配 | `registry/LlmCredentialStore`、`registry/LlmProviderRegistry` | 按 `(vendor, alias)` 缓存 kernel provider 实例，凭据变更即重建（复用旧实例会把轮换掉的 key 留在服务路径上） |
| 跨凭据 failover / 冷却 | `resilience/ProviderInvoker` | 同一 vendor 凭据池内换 key，429/5xx 不直接抛给调用方 |
| 限流 | `service/RateLimiter` | 按 ApiKey 的 RPM / TPM / 并发 / 每日 token 四口径，被拒带 `Retry-After` |
| 用量记账 | `usage/UsageLedger` | 按 `(key, model)` 累计请求数、token、成本；未配单价的模型计入 `unpricedRequests` |
| 调用明细 | `usage/CallRecord` + `RingBufferCallRecordSink` + `CompositeCallRecordSink` | 逐次调用一条明细（协议/凭据/用量/TTFT/状态），环形缓冲供 admin 查询，监听器扇出落库 |
| 明细落库 | `z-llm-gateway-config` → `DbUsageRecordSink` | 守护线程异步批量写 `z_llm_gateway_usage_record`，队列满/写库失败丢明细不拖调用链 |
| 持久化成本账本 | `core` → `UsageCostLedger` / `UsageLedgerQuery`，`config` → `DbCostLedgerService` | 按 `[fromMs, toMs)` 从明细表聚合 requests/tokens/cost，支持按 day/key/model/tenant/vendor/protocol 分桶；无数据源时降级带 `note` |
| 实时 ASR 计量 | `usage/RealtimeAsrMeter` + WebSocket handler | 会话关闭时按会话毫秒时长 × `pricePerMinute` 结算，幂等写 `UsageLedger.recordResource` 与 `CallRecord`（`protocol=realtime_asr`、`resourceType=audio`、`resourceUnits=ms`）；未配价计 `unpriced` 且成本为 0 |
| 每日限额 | `usage/DailyTokenCounter` + `RateLimiter` | ApiKey 级 `dailyTokenLimit`（Asia/Shanghai 自然日滚动，跨请求实际值记账）；分布式部署由宿主提供 `DailyTokenStore`（z-cache）实现 |
| 受管凭据防呆 | `registry/LlmCredentialStore#applyManaged` | 配置面推送"从有变全空"时拒绝并保持旧快照（防配错库清空凭据） |
| 凭据运行时热更 | `registry/CredentialOverrideService` + `z-llm-gateway-config` → `LlmRuntimeReconciler` | 三条路：① 控制面 `POST /z-llm/admin/credentials` 直接改上游凭据（覆盖层优先级最高，可落盘）；② 配置面 CRUD 后立即下发；③ 周期对账把 DB 变更同步进运行时（`config.reconcile-interval-seconds`）。删光供应商可显式清空，不必重启进程 |
| 分布式限流 | `usage/DistributedCounterStore` + `usage/ZCacheCounterStore` | RPM/TPM 窗口桶与并发占用可落在 z-cache 上，多实例口径一致；共享存储故障时**放行**（限流是保护措施，不该变成可用性故障） |
| token 估算 | `z-util-text` 的 `com.zifang.util.text.token.TokenEstimator` | `count_tokens` 按字符形态分档（CJK 约 1 字 1 token），不再用固定"4 字符 1 token"低估中文 |
| 价格体系 | `usage/PriceResolver` + `PriceRegistry` + `z-llm-gateway-config` → `LlmPriceService` | 三价（输入/输出/图片输入）+ 售价折扣 + 版本化标价（`z_llm_gateway_price`，调价即插新版本行留调价记录）；受管价优先于静态 `pricing`，调价后立即生效 |
| 缺价拒绝 | `z.llm.reject-unpriced` | 打开后没配价的模型 403（`price_not_configured`），不再按 0 成本放行 |
| 授权边界 | `auth/AccessControl` | 强制 ApiKey 的 `allowed-models` / `allowed-vendors` 白名单与 `max-tokens-limit` |
| 多模态直连 | `service/MultimodalChatRelay` | 带图请求绕过 kernel provider 直连上游（provider 传不了图） |
| 向量端点 | `service/EmbeddingService` | 各家 embeddings 形状分形 |
| 状态码信封 | `controller/GlobalExceptionHandler` | `{"error":{"message","type","code","param"}}` |
| 自动装配 | `z-llm-gateway-starter` → `ZLlmAutoConfiguration`（23 个 `@Bean`，全部 `zLlm` 前缀）+ `ZLlmCoreScanConfig` | `META-INF/spring.factories` 注册，`z.llm.enabled=true` 才装配 |
| 控制面 | `z-llm-gateway-admin`：`AdminController` / `AdminUiController` / `AdminQueryService` / `ZLlmAdminAutoConfiguration` | `z.llm.expose-admin=true` 才注册 |

### vendor 支持口径（只讲代码，不背书连通性）

`Vendor` 枚举共 6 家：`openai` / `anthropic` / `deepseek` / `qwen` / `dashscope` / `gemini`。
`LlmProviderRegistry#buildProvider` 的 switch 为这 6 家分别构造 `z-agent-kernel-llm` 的
`OpenAIProvider` / `AnthropicProvider` / `DeepSeekProvider` / `QwenProvider` / `DashScopeProvider` /
`GeminiProvider`，默认 base URL 一律引用 kernel provider 的 `DEFAULT_BASE_URL` 常量（网关不另抄一份）。

**这只说明"代码能为这 6 家构造请求"，不构成"某一家现在一定能调通"的证据**：本仓不做任何 vendor
连通性验证，历史上部分网关的凭据在真实环境里已失效。唯一的真实上游用例是
`RealUpstreamE2ETest`，只覆盖 OpenAI 与 Anthropic 两家、由环境变量门控、缺 key 时是 `skipped`。
其余四家的"支持"停在协议层（端点拼装 + 鉴权头 + 单测用替身）。凭据一律由部署方注入，
本 README 只写配置键与环境变量名，**不写任何 key 值，也不写带凭据的租户端点**。

直连面（`UpstreamEndpoints` 实测）分三层，与"注册了 6 家"不是一回事：

- 带图 chat 可转发：`openai` / `deepseek` / `qwen`（OpenAI 兼容 `{base}/chat/completions`）+ `anthropic`
  （原生 `{base}/v1/messages`，`x-api-key` + `anthropic-version`）；`dashscope` / `gemini` 明确拒绝
- embeddings 可转发：除 `anthropic`（Messages API 无向量端点）外都可拼 URL；`gemini` 用
  `x-goog-api-key` 且模型名在路径里
- 其余路径一律走 kernel provider 主链路

---

## 🏗️ 项目结构

```
z-llm-gateway/
├── pom.xml                # 聚合 POM：继承 z-boot-parent:1.2.6，<revision>=0.1.15 单一真源，常开 oss flatten
├── LICENSE                # MIT
├── z-llm-gateway-api/             # DTO + Vendor 枚举 + GatewayException（只依赖 jackson-annotations，无 Spring）
├── z-llm-gateway-core/            # 网关核心：controller / mapper / router / registry / resilience / service / usage / upstream
├── z-llm-gateway-starter/         # ZLlmAutoConfiguration + ZLlmCoreScanConfig + META-INF/spring.factories
├── z-llm-gateway-config/          # 配置面：LlmProvider / LlmModel / AgentToolTemplate 实体 + mapper + ZLlmConfigAutoConfiguration
└── z-llm-gateway-admin/           # 控制面 REST + Thymeleaf 概览页（templates/z-llm-admin/index.html）
```

代码体量实测：`src/main/java` 共 121 支（api 20 / core 56 / starter 9 / config 29 / admin 7）；`src/test/java` 的各模块支数**只点名不计数**（api 无测试，config 新建 mapper/auth/落库单测，core / starter / admin 有）—— 本仓 README 自守卫也落在 core 里，写死即漂。

下面几条差异都是 POM 与发布层面的实测事实（与 z-ctc 那类仓对照着看最容易踩）：

- **`z-llm-gateway-admin` 不上 Central**：它虽然没写 `maven.deploy.skip`（5 个 POM 里命中 0 处），
  但 repo1 上 `z-llm-gateway-admin` 的 `0.1.7` 与 `0.1.8` pom **实测均 404**（旧坐标 `z-llm-admin:0.1.7` 倒是 200，
  那是改名前那一版的产物）。它的 `/z-llm/admin/api-keys` 只回显掩码，但**部署方若把
  控制面暴露到公网仍需自行挂鉴权** —— 见 [API 一览](#-api-一览)。
- **`z-llm-gateway-admin` 不是可执行应用**：它是 `jar` 打包、没有 `spring-boot-maven-plugin` 的 repackage、
  也没有主类，`target/` 里就是普通库 jar。想跑 HTTP 服务必须挂进宿主应用（如 z-opc 主 starter）。
- **控制面是 compile 线上唯一带 `spring-boot-starter-web` 的一支**（另带 thymeleaf）；
  `z-llm-gateway-core` / `z-llm-gateway-starter` 只取 `spring-web` / `spring-webmvc` / `spring-boot(-autoconfigure)`，
  容器由宿主决定。
- **本仓不落库**：全仓没有任何 MyBatis/JDBC/连接池依赖，凭据与 ApiKey 只来自配置。
- **没有 `_doc/` 目录**，也没有 `Dockerfile` / `docker-compose*.yml` / `deploy/` / `k8s/` / `Makefile`
  （`find` 实测 0 命中）—— 所以本 README 不设「文档目录」章节，也不编造部署资产。

---

## 🔧 技术栈

版本取自 `z-llm-gateway-core:0.1.8` 与 `z-agent-kernel-llm:0.1.0` 在 repo1 上的**已发布 POM**（不是本仓源码里的属性名）：

| 层级 | 技术 |
|------|------|
| 语言 / 运行时 | Java 17（`maven.compiler.source/target=17` 由 `z-boot-parent` 下发） |
| 框架 | Spring Boot 2.7.18（版本由 `z-boot-parent` 自带地板供给，本仓不再 import Boot BOM） |
| Web 层 | `spring-web` / `spring-webmvc` 5.3.39，SSE 用手写 `PrintWriter`；Servlet API 锁 `javax.servlet-api` 4.0.1 |
| JSON | `jackson-databind` / `jackson-core` 2.18.6（`z-llm-gateway-api` 只用 `jackson-annotations` 把 DTO 钉成 OpenAI 线格式） |
| 上游调用 | `z-agent-kernel-llm` / `-message` / `-types` / `-tool` **0.1.0**，其 HTTP 走 okhttp `4.12.0`（+ `okhttp-sse`） |
| 日志 | 只依赖 `slf4j-api` 门面 1.7.36；实现由宿主带。地板对 `spring-boot-starter-logging` 挂 `*:*` 排除，本仓刻意不补回 logback/log4j2 |
| 控制面视图 | `spring-boot-starter-thymeleaf`（单页 `z-llm-gateway-admin/index.html`） |
| 测试 | JUnit 4.13.2 + `spring-test`（MockMvc）+ `json-path`；starter 冒烟用 `spring-boot-starter-test` + `junit-vintage-engine`；admin 用 `assertj-core` |
| 构建 | Maven（`revision` + flatten `oss`），发布走 `central` profile（sources / javadoc / gpg / central-publishing） |

> ⚠ `z-agent-kernel` 这一格本仓用 4 条**直接** `dependencyManagement` 钉在 `0.1.0`，而 repo1 上的
> `z-boot-fleet:1.0.1` 已把 `<z-agent-kernel.version>` 抬到 `0.2.1`。这是根 POM 注释里登记的刻意分歧
> （import 进来的 BOM 顶不过直接条目）。合并进程里 kernel 的实际字节码由依赖仲裁决定，
> 消费方若靠 fleet 抬 kernel 版本，需要自行跑一遍本仓协议测试再上生产。

---

## 🚀 快速开始

### 编译

```bash
mvn clean install -DskipTests
```

构建要求 parent 可解析：`io.github.yuku123:z-boot-parent:1.2.6`（repo1 实测 pom 200）。
第三方版本一律走父链（地板 + fleet），模块 POM 里不该再出现字面版本钉。

### 消费入口：直引 `z-llm-gateway-starter`，还是走聚合 starter

POM 实测到的两条路，本仓不替你选：

| 入口 | POM 里实际写了什么 | 结论 |
|------|--------------------|------|
| `io.github.yuku123:z-llm-gateway-starter` | 由本仓发布，版本随 `<revision>` / fleet 表 | 精确控版的直连口。`z-boot-starter-web` 之类容器**不会**被它带进来，宿主自备 |
| `io.github.yuku123:z-boot-llm-starter` | 位于 `z-boot/z-boot-integration-starters/`，`<dependencies>` 只有 `z-llm-gateway-starter` 一支且不带 version，版本吃 `z-boot-parent` 自身的 `<z-llm.version>`（现读 **0.1.7**，仍落后本仓 `0.1.15` 一格） | 一行 import 的聚合口，等价于上面，但版本要等 parent 抬格才跟上 |

真实消费方是怎么选的（读它们的 POM）：`z-opc/bootstraps/z-opc-main-starter/pom.xml` 在 2026-09-24
起**绕开** `z-boot-llm-starter`、直引 `z-llm-gateway-starter`，注释写的原因是"聚合那版锁的 z-llm 落后"；
`z-opc/z-agent/z-agent-center/z-agent-center-core` 则直接引 `z-llm-gateway-api` + `z-llm-gateway-core` + `z-llm-gateway-starter`。
⇒ 需要对齐到具体某一版时直引 `z-llm-gateway-starter`；只要"有一个能用的 L3 网关"时用聚合 starter 更省事。

### 打开开关 + 注入凭据

引入 starter 后必须显式打开：`z.llm.enabled=true`。默认不开 —— 它要与 z-opc 内遗留的
`z-agent-llm-gateway`（走 `z-agent.llm-gateway.enabled`）共存，两者互不接管。

```yaml
z:
  llm:
    enabled: true
    credentials:                       # 上游 vendor 凭据；同 vendor 可配多条做 failover，
                                       # 但同 vendor 挂不同上游时必须写 allowed-models 区分，见「同 vendor 挂多个上游」
      - alias: openai-primary
        vendor: openai
        api-key: ${OPENAI_API_KEY}     # 只写环境变量名；值禁止入库/入 jar/入镜像层
        base-url: https://api.openai.com/v1   # 指向"版本化根"，网关在其后拼资源路径
        priority: 100
      - alias: claude-primary
        vendor: anthropic
        api-key: ${ANTHROPIC_API_KEY}
        # Anthropic 的 base 不带版本段（https://api.anthropic.com），与 kernel provider 一致
        extra-headers: {}              # 会原样并入出站请求头（UpstreamEndpoints#headers）
    api-keys:                          # 网关签发给调用方的凭证
      - id: team-a
        key: ${GATEWAY_KEY_TEAM_A}
        status: active                 # ApiKey 的 status 必须显式写 active
        requests-per-minute: 600
        tokens-per-minute: 200000
        allowed-vendors: [openai, anthropic]
    pricing:
      openai/gpt-4o-mini:
        prompt-per-million: 0.15
        completion-per-million: 0.60
```

两个 `status` 口径不对称，是踩点位（代码实测）：`ApiKeyService#reload` 用
`!"active".equalsIgnoreCase(status)` 直接跳过 —— **ApiKey 留空 status 等于不装载**；
而 `LlmCredentialStore` 是 `status == null || "active".equalsIgnoreCase(status)` ——
**上游凭据留空 status 按 active 处理**。

---

## 🔌 API 一览

数据面（`z-llm-gateway-core`，前缀由宿主决定；下表路径即 controller 上的 `@RequestMapping("/v1")`）：

| 方法 | 路径 | Controller | 说明 |
| --- | --- | --- | --- |
| POST | `/v1/chat/completions` | `OpenAIController` | OpenAI 兼容；线格式为蛇形（`max_tokens`、`stop`、`tool_calls`…），非流式与 SSE 流式（`stream` 由 **body** 决定，`?stream=true` 仍兼容） |
| POST | `/v1/embeddings` | `OpenAIController` | 按各家真实协议直连上游，见 [embeddings](#embeddings) |
| POST | `/v1/rerank` | `OpenAIController` | Cohere/Jina 形状重排序，直连 DashScope 原生端点，见 [rerank](#rerank) |
| GET | `/v1/models` | `OpenAIController` | 可路由模型卡（`id`/`owned_by`/`capabilities`/`context_window`/`max_output_tokens`） |
| GET | `/v1/models/**` | `OpenAIController` | 单个模型查询。用 `**` 而非 `{id}`：OpenAI 的模型 id 本身含斜杠 |
| POST | `/v1/messages` | `AnthropicController` | Anthropic Messages，含原生事件帧序的流式 |
| POST | `/v1/messages/count_tokens` | `AnthropicController` | **估算**：按字符形态分档（CJK 约 1 字 1 token、其它非 ASCII 约 2 字符 1 token、ASCII 约 4 字符 1 token），响应带 `estimate: true`（网关这层没有各家 tokenizer） |

`model` 字段两种写法都接受：裸名（`claude-3-5-sonnet-latest`）或带命名空间
（`anthropic/claude-3-5-sonnet-latest`）；`/v1/messages` 上裸名会补 `anthropic/` 前缀。回显同理 ——
上游只给裸名时由 `ModelNames#external` 补回调用方使用的 vendor 前缀，kernel 主链路与多模态直连共用
同一份规则，避免同一模型经两条路得到两种 id。

控制面（`z-llm-gateway-admin`）**默认不注册**，打开需要两个条件同时成立：

```yaml
z.llm:
  enabled: true          # 提供 LlmCredentialStore / ApiKeyService / RateLimiter 等 bean
  expose-admin: true     # 注册 /z-llm/admin/*
```

只开 `expose-admin` 会在启动时缺 bean 直接失败（按设计：没有网关就没有网关的控制面）。开关同时写在
`ZLlmAdminAutoConfiguration` 与两个控制器各自的 `@ConditionalOnProperty` 上，防止宿主自己
`@ComponentScan("com.zifang.z.llm")` 绕过自动装配。

| 路径 | 内容 |
| --- | --- |
| `GET /z-llm/admin/overview` | vendor / 凭据数 / 活跃 key 概览 |
| `GET /z-llm/admin/vendors` | 各 vendor 凭据数与模型数 |
| `GET /z-llm/admin/vendors/{vendor}/models` | 列模型 |
| `GET /z-llm/admin/credentials` | 凭据总数与分布（不含 key 原文） |
| `GET /z-llm/admin/api-keys` | key 清单，**只回显掩码**（头尾各 4 位，≤8 位整串打星）；含 `quota` / `used` / `remaining` / `usageRatio` / `warning` / `dailyTokenLimit` / `dailyTokensUsed` |
| `POST /z-llm/admin/api-keys` | **签发新 key**：生成 `sk-zopc-***` 并即时注册（下一请求即可调用），明文**仅本次响应返回**；支持 `name` / `ownerId` / `quota` / `allowedModels` / `allowedVendors` / `tokensPerMinute` / `requestsPerMinute` / `dailyTokenLimit` / `expiresInDays` |
| `POST /z-llm/admin/api-keys/{id}/quota` | 调额/充值：body `{quota:绝对值}` 或 `{delta:增量}`，立即对该 key 生效（改运行中实例） |
| `POST /z-llm/admin/api-keys/{id}/disable` | 停用 key：从生效表移除，之后鉴权失败 |
| `GET /z-llm/admin/rate-limit` | 限流桶快照（含各 key 当日已用 token） |
| `GET /z-llm/admin/records` | 调用明细查询（内存环形缓冲，重启清零）：`keyId` / `status` / `limit`（默认 100、封顶 1000）过滤，回 `bufferSize` / `dropped` |
| `GET /z-llm/admin/usage` | 用量/成本台账（按 ApiKey 与 ApiKey+model 两级，`UsageLedger.snapshot()`） |
| `GET /z-llm/admin/usage/ledger` | 持久化成本账本：查 `z_llm_gateway_usage_record` 按时间窗口聚合。参数 `from`/`to`（epoch ms / ISO / `yyyy-MM-dd`，日期型 `to` 次日 00:00，区间两端含）、`groupBy`（day/key/model/tenant/vendor/protocol/none，默认 day，东八区分桶）、`tenant`/`keyId`/`model`/`status`/`vendor`/`protocol`；默认最近 30 天，无 config 数据源时降级返回空 totals/buckets + `note` |
| `GET /z-llm/admin/health` | `status` / `providers` / `credentials` |
| `POST /z-llm/admin/credentials` | **运维覆盖层**：新增/改写一条上游凭据（`alias`/`vendor`/`apiKey`/`baseUrl`/`priority`/`allowedModels`），改完立即生效、不必重启；优先级高于静态配置与 DB 配置面，响应不回显 apiKey |
| `DELETE /z-llm/admin/credentials/{alias}` | 撤掉一条覆盖层凭据，该 alias 回到静态配置/DB 配置面的版本 |
| `POST /z-llm/admin/credentials/reload` | 从落盘文件重载覆盖层（运维直接改文件后用） |
| `GET /z-llm/admin/ui`、`/ui/`、`/ui/index` | Thymeleaf 最小概览页 |

> ⚠ 控制面鉴权：配了 `z.llm.admin-token` 时，`/z-llm/admin/**` 必须带 `X-Admin-Token`（或 `Authorization: Bearer`）且与之相等，否则 401；未配置时这些端点只靠 `expose-admin` 的"默认关"保底。公网或内网共享环境打开务必配 admin-token 或在前置网关加认证。

**没有的端点也如实说**：`GatewayException` 定义了 413 工厂方法但**没有任何 controller 调用点** —— 目前不会返回 413。
`/usage` 曾在 0.1.7 也是"有 `snapshot()` 无端点"，2026-11-08 已补上 `GET /z-llm/admin/usage` 挂到台账。

---

## ⚙️ 行为口径

### 模型路由

`ModelRouter.resolve()` 按四步判定，全部失败才 404：

1. `z.llm.model-aliases` 显式映射（请求 model → 内部 `vendor/model`）
2. `vendor/` 前缀命中 vendor
3. 前缀不是任何 vendor（`meta-llama/Llama-3.1-70B` 这类）→ 按 provider 声明的 `supportsModel` 能力判定
4. 裸名同样走能力判定

### 同 vendor 挂多个上游（`allowedModels`）

`vendor=openai` 既可以是 OpenAI 官方，也可以是任何 OpenAI 兼容端点（本地 Ollama 代理、智谱等）。
`vendor` 相同就无法靠它区分，因此**用每条凭据的 `allowed-models` 白名单声明它服务哪些 model**：

```yaml
z.llm.credentials:
  - alias: openai-official
    vendor: openai
    priority: 1
    allowed-models: [gpt-4o, o3-mini]
  - alias: openai-local
    vendor: openai
    priority: 2
    base-url: http://127.0.0.1:11434/v1
    allowed-models: ["qwen3:30b-a3b"]
```

口径：

- 白名单为空（含 `["*"]`）＝ 不限制，行为与从前一致
- 命中的凭据里取 `priority` 最低的那条；**低优先级的凭据不会抢走别的上游的 model**
- 所有凭据都没覆盖该 model ⇒ 404，错因里写明是白名单不覆盖（而不是笼统的 "model not found"）
- **一旦有凭据声明过白名单，本次请求就锁死在那一条**：`ProviderInvoker` 的 failover 池收窄到它，
  因为同 vendor 的另一条凭据可能是另一个后端，换过去等于把请求发给了没被请求的上游
- 全部未声明白名单时**不锁**，多把 AK 照旧参与 failover 与冷却轮换

### 流式

- OpenAI 面：`data:` 帧 + `[DONE]` 结束哨兵；`stream_options.include_usage` 由 `z.llm.inject-stream-usage`
  决定是否替客户端补上（默认 `false`：部分自建兼容端点会对未知的 `stream_options` 直接报 400）
- Anthropic 面：`message_start` → `content_block_start` → `content_block_delta` → `content_block_stop` →
  `message_delta`(stop_reason, usage) → `message_stop`，`content_block` 只开一次
- 转发的 Anthropic 流里出现 `error` 帧按失败处理，不会静默当成普通增量
- **响应一旦提交就无法改状态码**：流式中途出错时异常抛给容器，客户端看到的是已完成的 SSE 连接里插入错误帧

### 多模态（图片）转发

kernel 的 provider 只把 `Msg.content` 当纯文本下发，**经主链路转发的图片会被静默丢掉** —— 上游"看不见图"
却给出一个像样的回答。因此带 image part 的请求由 `MultimodalChatRelay` 绕过 provider 直连上游，
凭据选择 / 冷却 / failover 仍复用 `ProviderInvoker`，resilience 只有一份实现。

| vendor | 端点 | 鉴权头 | 图片形状 |
| --- | --- | --- | --- |
| `openai` / `deepseek` / `qwen` | `{base}/chat/completions` | `Authorization: Bearer` | `image_url` |
| `anthropic` | `{base}/v1/messages` | `x-api-key` + `anthropic-version` | `{type:"image", source:{type:"base64" 或 "url"}}`，`data:` URL 自动拆出 `media_type`/`data` |
| `dashscope` / `gemini` | — | — | 不转发，请求被拒 |

行为边界（默认即"诚实优先"）：

- 转发面开着但 vendor 不被支持 → **400**，错误信息点明哪几家可转发
- `z.llm.allow-multimodal-downgrade=true` 才允许把多模态摊平成纯文本继续服务
- `z.llm.relay-multimodal=false` 整体关闭直连面，回到"按降级开关决定 400 或摊平"

Anthropic 面另有两条原生约定：`system` 上提为顶层字段，`tool_result` 必须落在 `user` 消息里；
调用方没传 `max_tokens` 时补 `8192`（`MultimodalChatRelay` 与 kernel `AnthropicProvider` 各写了一份字面量，
kernel 没公开常量 —— 是已知重复，不是同一个源）。

### embeddings

`POST /v1/embeddings` 是网关直连面（kernel 的 `LlmProvider` SPI 没有 embedding 方法），各家形状不同：

| vendor | 端点 | 请求 | 响应 |
| --- | --- | --- | --- |
| `openai` / `deepseek` / `qwen` | `{base}/embeddings` | `input: [...]` | `data[].embedding` |
| `dashscope` | `{base}/services/embeddings/text-embedding/text-embedding` | 纯文本 `input.texts`；带图 `input.contents`（`{text}` / `{image}` 混列） | `output.embeddings[].text_index` |
| `gemini` | `{base}/v1beta/models/{model}:batchEmbedContents` | `requests[].content.parts[].text` | `embedding[].values`（模型名在路径里） |
| `anthropic` | — | — | 无向量端点，400 |

多模态向量：`input` 数组里可以混 `{image: "https://…"}` 项（与 `{text: "…"}` 或裸字符串混列），
只有 `dashscope` 能接（走 `input.contents` 形状）；其它 vendor 遇到带图输入显式 400
（`no multimodal embeddings endpoint`），认不出的 input 形状也显式 400 —— 任何静默丢弃都会让
下游把向量按错位的内容存进索引。

三条约束（与代码逐条对齐）：

- **条数不齐即失败**：某条输入没拿到向量会报 502（消息形如 `… 1 vectors for 2 inputs`），而不是静默返回短列表
- 裸 embedding 模型名（`text-embedding-3-small`）需要显式归属：`z.llm.embedding-vendor`；
  未配置时，只有"支持 embeddings 且当前有凭据的 vendor 恰好剩一家"（判定是 `vendor != anthropic`，
  不限 OpenAI 兼容三家）才自动选中，否则 404 并在提示里指向该配置项
- 单次输入条数受 `z.llm.max-embedding-batch`（默认 2048）约束，**超出报 400 `invalid_request`**，
  且挡在出网之前（`GatewayHttpProtocolTest.embeddingsRejectsEmptyAndOversizedInputWithoutCallingUpstream`
  把"上游 0 次调用"一起钉住了）。此前文档写的 413 是 `GatewayException` 里有但没人调的分支

记账只落 prompt 侧（`usage.{prompt_tokens,total_tokens}`），与 OpenAI 形状一致。

### rerank

`POST /v1/rerank` 是网关直连面（kernel 的 `LlmProvider` SPI 同样没有重排序方法），采用
Cohere/Jina 的行业形状：请求 `{model, query, documents[], top_n, return_documents}`，
响应 `{results: [{index, relevance_score, document?}], model}`，`results` 按相关度**降序**排列
（上游乱序回也按分排回），`document` 由网关按 `index` 从请求原文回填、不依赖上游回传。

| vendor | 端点 | 说明 |
| --- | --- | --- |
| `dashscope` | `{base}/services/rerank/text-rerank/text-rerank` | 原生 `input.{query,documents}` + `parameters.{top_n,return_documents}` |
| 其余 vendor | — | 无 rerank 端点，400 `no rerank endpoint`（挡在出网之前） |

路由与 embeddings 同一套补路：裸 rerank 模型名（`gte-rerank`）靠 `z.llm.rerank-vendor` 显式归属，
未配置时"可 rerank 且有凭据的 vendor 恰好剩一家"自动选中；单次文档条数受
`z.llm.max-rerank-batch`（默认 0 = 不限）约束。`top_n` 截断在网关侧兜底执行（上游截了也不重复算）。
这同样只说明代码能为这些 vendor 构造请求，不构成连通性证据。

### 弹性与状态码

`ProviderInvoker` 在同一 vendor 的凭据池内做 failover：某个凭据被打爆（429）、上游 5xx 或网络故障时
进入冷却窗口，请求自动改投下一个凭据，而不是把 429 直接抛给调用方。

`retryable()` 实测口径：429 / 401 / 403 / 5xx 换凭据重试；其余 4xx（如 400 参数错）直接透出；
无 HTTP 状态的连接 / 超时 / 解析故障也换凭据。

**换凭据有次数上限，也有总时长预算**。次数是 `min(retry.max-attempts, 凭据池大小)`，
但真正挂住请求线程的是**这个次数乘以单次上游超时**：按本仓默认
（3 次 × `upstream-read-timeout-sec=300` + 连接 10s）最坏约 **930 秒**，
整条链路占着一个 servlet 请求线程，而没有任何配置项能看见这个乘积——
改 `max-attempts` 会把它线性放大。`retry.max-elapsed-ms`（默认 `0` = 不限）就是补这个缺口的：
设成 `>0` 之后它成为硬上限，预算用尽即停止换凭据、**并且不再退避**
（调用方注定要收到池耗尽错误，让它在请求线程上多睡一轮没有意义）。

取值要**大于单次上游超时**，否则第一次尝试结束时预算就已用尽、failover 等于关闭——
流式长回答本来就靠那个读超时兜着。流式场景的换凭据安全性是另一回事，已经单独处理：
**只能在还没吐出任何 chunk 时安全换凭据**，一旦向客户端吐过内容再切就会让客户端收到
两段互相矛盾的回复（`ChatGatewayService#streamChat`）。

状态码语义（`GlobalExceptionHandler`）：

| 情况 | 结果 |
| --- | --- |
| 网关本端问题 | 401 鉴权 / 403 越权 / 404 模型未找到 / 400 请求不合法 / 429 限流 / 500 内部错误 |
| 上游返回 4xx（除 429） | 原样透出该状态码 —— 是调用方或配置问题 |
| 上游 429 | 429 |
| 上游 5xx 或未知 | 502 |
| **body 在读进 controller 之前就坏掉**（截断 / 全空 / 不是 JSON） | 400 `invalid_request`（0.1.6 起；此前是 500） |
| **整个凭据池都被限流** | 429，不是笼统的 502 —— 客户端的正确动作是退避，把它压成 502 会诱导立刻重试 |

错误响应体：`{"error":{"message","type","code","param"}}`。对外 `message` 只放给人看的短句，
异常原文（Spring 会把 controller 的方法签名、Jackson 的内部类名整段带出来）只进 log。

### 与宿主应用同 JVM 时（0.1.5 起的两条契约）

上表那套状态码只在异常真的落到本类头上时成立。合并进程里有两个坑，0.1.5 各钉了一条：

- **bean 名带 `zLlm` 前缀**（`@Component("zLlmGlobalExceptionHandler")` + `ZLlmAutoConfiguration` 里 23 个
  `@Bean` 同名前缀）。Spring 默认按简单类名首字母小写注册，宿主或另一支 L3 库里只要有同名类，扫描期就
  `ConflictingBeanDefinitionException` 直接起不来，且 `allow-bean-definition-overriding` 救不了。
- **advice 限定 `basePackages` + `@Order(HIGHEST_PRECEDENCE)`**。Spring 解析异常时按 advice 顺序逐个问
  "你有没有这个异常的 handler"，**第一个命中的赢，不是全进程挑最具体的那个**。宿主常见的
  `@RestControllerAdvice(basePackages = "com.zifang")` + `Exception` 兑底只要排在前面，就会把网关的
  429/400/502 压成 500 + 宿主自己的信封。限定包名让本类只管 `com.zifang.z.llm.gateway.core.controller` /
  `com.zifang.z.llm.gateway.admin.controller` 两个包（不反向吃掉宿主语义），抬 order 让网关自己的 controller
  必定先命中本类。

两条都由永久闸盯着：`MergedProcessAdvicePrecedenceTest`（真 `AnnotationConfigWebApplicationContext`，
宿主替身 advice 先注册且不带 `@Order`）。`standaloneSetup` 那层结构上测不到这两个机制。

### 限流与记账

按 ApiKey 维度同时限制四个口径：RPM（`requests-per-minute`）、TPM（`tokens-per-minute`）、
并发数（`z.llm.max-concurrent-requests`）、每日 token（ApiKey 的 `dailyTokenLimit`）。并发是后加的维度：
流式请求长时间占住 servlet 线程，只限 RPM 挡不住少量慢请求把线程池打满；每日额度按
Asia/Shanghai 自然日滚动（`yyyyMMdd` 桶翻转，无定时任务），沿用"实际值记账"口径——
把日额度顶穿的最后一笔放行，后续请求拒绝，`Retry-After` 指到次日。

- 上游返回多少 token 就扣多少，不做预估扣费
- 被拒时响应带 `Retry-After`
- `UsageLedger` 按 `(key, model)` 在进程内累计 token 与成本，单价取自 `z.llm.pricing`（每百万 token）。
  查不到单价的那笔按 0 成本计并计入 `unpricedRequests`；`Record.estimated()` 为真表示的是
  **"这台模型没配价"**，不是"上游没回 usage"（旧版文档在此处写反了）。上游确实没回 usage 时，
  这条记录按 prompt/completion 各 0 计
- 价格体系（P1）：三价 = 输入 / 输出 / 图片输入（可选，缺省按输入价），售价折扣作用于三价
  （实收 = 标价 × 折扣）；标价来源两路 —— 静态 `z.llm.pricing` 与 DB 管理价
  （`z-llm-gateway-config` 的 `LlmPriceService`，表 `z_llm_gateway_price` 版本化，调价即插新版本行、
  旧行留作调价记录），管理价优先，调价后立即推运行时生效（多实例其它节点经 `/price/sync` 重载）。
  计费命中的标价版本记进调用明细 `price_version` 供调价对账
- 缓存 token 计价：`promptTokens` 统一为**含缓存总口径**（OpenAI `prompt_tokens` 本就含缓存命中；
  Anthropic 侧网关折算为 input+cacheRead+cacheWrite；缓存命中/写回是 promptTokens 的子集）。
  输入价拆两段：未缓存部分走输入价，缓存命中走 `cache-read-per-million`（**未配价 = 免费语义**，
  不回落输入价——回落会让缓存优化反而更贵），缓存写回走 `cache-write-per-million`
  （**未配价回落输入价**，写回绝不按 0 计）。明细带 `cache_read_tokens` / `cache_write_tokens`
- 忙闲分档计价：标价可另配忙时四价（`peak-input/peak-output/peak-cache-read/peak-cache-write`，
  每百万 token），窗口 `z.llm.peak-window-start` / `peak-window-end`（东八区左闭右开，默认 08:00–22:00）。
  档位按**落账时刻**（响应结束）解析；全部忙时字段为空 = 该模型不分档；部分为空 = **逐字段回落**
  实时价（忙时价缺哪档就落回基础价）。明细带 `price_tier`（PEAK / OFF_PEAK）
- 缺价拒绝（`z.llm.reject-unpriced=true`）：没配价的模型在 prepare 阶段 403（`price_not_configured`），
  不再按 0 成本放行
- 资源计量（实时 ASR）：WebSocket 会话结束（正常/失败/异常关闭均只结算一次）按会话时长（ms）与每分钟单价结算，
  写 `UsageLedger.recordResource` 的 `resourceMillis` 桶与 `CallRecord`（`resourceType=audio`、`resourceUnit=ms`）；
  单价来源：静态 `z.llm.realtime-asr.price-per-minute` 或 DB 模型 `extConfig` 的 `pricePerMinute` / `price_per_minute`，
  未配价时 `unpriced=true`、成本 0
- 持久化成本账本：`GET /z-llm/admin/usage/ledger` 基于 `DbCostLedgerService` 按时间窗口从 `z_llm_gateway_usage_record`
  聚合（`UsageLedger` 仍是进程内快照；本端点回答"过去某段时间花了多少"），`groupBy` 支持 day/key/model/tenant/vendor/protocol/none，
  返回 `totals` 与 `buckets`（requests/successRequests/failedRequests/tokens/cache tokens/unpricedRequests/peakRequests/cost/
  avgDurationMs/avgTtftMs/firstStartedAtMs/lastStartedAtMs），东八区按天分桶；Embedding/Rerank 成功明细同步补齐
  `priceVersion`/`priceTier`/cache 字段，失败路径（含 chat 非流式与流式、多模态、embedding、rerank）记入 `UsageLedger` 失败计数
- 逐次调用明细（协议 / 凭据 / 用量 / TTFT / 状态 / 尝试次数 / 标价版本）进 `CallRecord`：环形缓冲
  （`z.llm.call-record-buffer-size`）供 `GET /z-llm/admin/records` 查询；引了 `z-llm-gateway-config`
  且数据源可用时，`DbUsageRecordSink` 守护线程异步批量落 `z_llm_gateway_usage_record`
  （DDL 在 z-opc `_doc/004_sql/z-opc-schema.sql`），队列满 / 写库失败只丢明细不拖调用链
- 桶与台账都是**单实例内存态**，重启即清零（明细另有 DB 落库可回看）；分布式部署下每日计数器
  可由宿主提供 `DailyTokenStore` bean（接 z-cache / redis）替换默认内存实现

---

## 🛠 配置项

前缀 `z.llm`（`GatewayProperties`），下表与代码逐格实测；未列出的键不生效。

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `enabled` | 未设即不装配 | `@ConditionalOnProperty` 总开关（**不是** `GatewayProperties` 的字段），与遗留网关共存的必要设计 |
| `credentials` | `[]` | 上游凭据列表 |
| `api-keys` | `[]` | 调用方凭证列表 |
| `admin-token` | 未设 | 控制面管理令牌：非空时 `/z-llm/admin/**` 必须带 `X-Admin-Token`（或 `Bearer`）且相等，否则 401 |
| `api-key-store-path` | 未设 | **运行期 key 状态持久化文件路径**：非空时已签发 key / 额度调整 / 停用会落到该 JSON 文件并在重启后自动恢复（等同密钥库，须放到受管控位置）；空 = 仅内存 |
| `expose-admin` | `false` | 是否注册控制面 |
| `max-tokens-limit` | `32768` | 调用方传的 `max_tokens` 超限直接拒；未传则不主动限制 |
| `rate-limit-enabled` | `true` | 限流总开关 |
| `max-concurrent-requests` | `0`（不限） | 单 key 并发上限 |
| `inject-stream-usage` | `false` | 是否替客户端补 `stream_options.include_usage=true` |
| `enforce-key-restrictions` | `true` | 是否强制 `allowed-models` / `allowed-vendors` 白名单（`false` 只告警，用于灰度） |
| `retry.enabled` | `true` | 跨凭据 failover |
| `retry.max-attempts` | `3` | 单次请求最多尝试几个凭据（含首个） |
| `retry.max-elapsed-ms` | `0`（不限） | 跨凭据重试的**总时长预算**。`>0` 即硬上限：预算用尽就停止换凭据、不再退避，直接返回失败 |
| `retry.backoff-ms` | `200` | 每次重试前基准退避，按尝试次数线性放大 |
| `retry.cooldown-ms` | `30000` | 凭据冷却时长 |
| `model-aliases` | `{}` | 请求 model → 内部 `vendor/model` |
| `pricing` | `{}` | `"vendor/model"` → 单价（每百万 token）：`promptPerMillion` / `completionPerMillion`，可选 `imageInputPerMillion`（图片输入价，缺省按输入价）、`cacheReadPerMillion`（缓存命中价，缺省 = 缓存命中免费）、`cacheWritePerMillion`（缓存写回价，缺省按输入价）、`peakInputPerMillion` / `peakOutputPerMillion` / `peakCacheReadPerMillion` / `peakCacheWritePerMillion`（忙时价，缺哪档回落基础价）与 `discount`（售价折扣 (0-1]）；查找顺序为精确 → 裸 model → vendor 前缀 → 后缀匹配。引了 `z-llm-gateway-config` 时 DB 标价（`PriceResolver`）优先于本表 |
| `peak-window-start` / `peak-window-end` | `08:00` / `22:00` | 忙时窗口（东八区，左闭右开）；某模型配了忙时价时，落账时刻在窗口内按忙时价计，窗口外按闲时价 |
| `currency` | `USD` | 只进 `UsageLedger.snapshot()` 的 `currency` 字段；由 `GET /z-llm/admin/usage` 回显 |
| `relay-multimodal` | `true` | 带图请求是否绕过 provider 直连上游 |
| `allow-multimodal-downgrade` | `false` | 不允许转发时是否容忍摊平成文本 |
| `upstream-connect-timeout-sec` | `10` | 直连上游连接超时 |
| `upstream-read-timeout-sec` | `300` | 读超时，流式长回答要留足 |
| `upstream-write-timeout-sec` | `60` | 写超时 |
| `max-embedding-batch` | `2048` | 单次 `/v1/embeddings` 输入条数上限，超出 400 |
| `embedding-vendor` | 未设 | 裸 embedding 模型名归属的 vendor |
| `rerank-vendor` | 未设 | 裸 rerank 模型名归属的 vendor（目前只有 `dashscope` 可 rerank） |
| `max-rerank-batch` | `0`（不限） | 单次 `/v1/rerank` 文档条数上限，超出 400 |
| `realtime-asr.price-per-minute` | 未设 | 实时 ASR 每分钟单价（币种同 `z.llm.currency`）；未配价按未计价结算（`unpriced=true`、成本 0）。DB 模型 `extConfig` 可用 `pricePerMinute` / `price_per_minute` 覆盖 |
| `call-record-buffer-size` | `1000` | 内存环形缓冲容量（调用明细，每条约 400B 堆）；admin `/records` 的数据源 |
| `reject-unpriced` | `false` | 缺价拒绝：`true` 时未配价模型直接 403（`price_not_configured`），chat / stream / embeddings / rerank / 多模态全部前置拦截 |
| `image-token-estimate-per-image` | `0`（不拆分） | 每张图片输入的 token 估算值；上游 usage 不单列图片 token，只能按张数折算走图片输入价，0 = 图片 token 随 prompt 价 |
| `api-key-store-path` | 未设 | 运行期 API Key 状态落盘路径（已签发 key / 额度调整 / 停用），重启后自动恢复；未设则纯内存态 |
| `credential-store-path` | 未设 | 运维覆盖层凭据（`POST /z-llm/admin/credentials` 改的那些）落盘路径；文件含上游 apiKey 明文，须放在受管控位置；未设则重启后覆盖丢失 |
| `config.reconcile-interval-seconds` | `60` | 运行时周期对账间隔：定时把 DB 里的供应商/模型同步进网关运行时（绕过 UI 直接改库也能生效）；`0` 关闭。属 `z-llm-config` 模块的配置项 |
| `zcache.enabled` | `false` | 是否启用 z-cache 分布式限流/日计数（多实例部署时口径全集群一致）。**需 classpath 上有 `z-cache-client`**（本仓当 provided/optional 依赖，不传递，由部署方显式引入）；客户端不在时这段自动配置不装配，网关退回进程内限流 |
| `zcache.host` / `zcache.port` | `127.0.0.1` / `6379` | z-cache 地址 |
| `zcache.key-prefix` | `zllm:` | 计数键前缀（多套网关共用一个缓存时区分） |
| `zcache.daily-ttl-seconds` | `172800` | 每日 token 计数的键过期秒数（跨天由缓存回收） |

凭据与 key 的值只允许经环境变量注入（`${OPENAI_API_KEY}` / `${ANTHROPIC_API_KEY}` /
`${GATEWAY_KEY_TEAM_A}` 这类占位），**禁止写进 yml / jar / 镜像层 / 本 README**。

---

## 🧪 测试

```bash
mvn -o -pl z-llm-gateway-core -am test       # 必须带 -am
mvn -B test                          # 全 reactor
```

`-am` 不是可省的：不带它时 `z-llm-gateway-api` 会从本地 m2 解析到已发布的旧 jar，新增的 DTO 直接
`NoClassDefFoundError`。改过 `z-llm-gateway-api` 后要让消费方看到，需要 `mvn install`。

静态计数（`grep @Test` 实测，**不含**本仓 README 自守卫 `ReadmeClaimsTest`；2026-12-02 P0 计量与限额 + P1 价格体系落地后 core 由 191 → 229、admin 由 8 → 13，P2 协议扩展落地后 core 229 → 240，凭据白名单语义/显式清空/运维覆盖层/运行时对账/分布式限流/中文感知 token 估算/假上游端到端补齐后 core 240 → 275，DB 模型目录驱动（CatalogAwareLlmProvider + 目录型路由）落地后 core 275 → 282，缓存 token 计价 + 忙闲分档落地后 core 282 → 307，持久化成本账本 + 实时 ASR 计量 + 失败台账补齐后 core 307 → 312）：`z-llm-gateway-core` 312 个测试方法、`z-llm-gateway-starter` 8、`z-llm-gateway-admin` 17、`z-llm-gateway-config` 31。
下表是同日全 reactor 跑通的 surefire 读数——两个数一个是静态计数、一个是运行汇总，
口径不同，不要互相校正（`ProviderInvokerBudgetTest` 的 6 个方法与静态计数一致，
差额来自 `@ParameterizedTest` 一类不由 `@Test` 计数的用法）：

| 模块 | Tests | Failures | Errors | Skipped |
| --- | --- | --- | --- | --- |
| `z-llm-gateway-core` | 162 | 0 | 0 | 5 |
| `z-llm-gateway-starter` | 2 | 0 | 0 | 0 |
| `z-llm-gateway-admin` | 2 | 0 | 0 | 0 |

覆盖层面：双协议 HTTP 线格式（MockMvc，含 embeddings 与 Anthropic 转发）、请求映射、参数下沉、
模型路由、凭据池 failover 与状态码、**跨凭据重试的总时长预算**、限流三口径、记账、
starter 装配 smoke、控制面注册开关与 key 掩码。

### 真实上游 E2E

`z-llm-gateway-core/src/test/java/com/zifang/z/llm/core/e2e/RealUpstreamE2ETest` 走真网络、真 provider
（不经测试替身），由环境变量门控：

```bash
Z_LLM_E2E_OPENAI_API_KEY='<注入，勿写入文件>' \
Z_LLM_E2E_ANTHROPIC_API_KEY='<注入，勿写入文件>' \
mvn -o -pl z-llm-gateway-core -am test -Dtest=RealUpstreamE2ETest
```

模型名可用 `Z_LLM_E2E_OPENAI_MODEL`（默认 `gpt-4o-mini`）、`Z_LLM_E2E_OPENAI_EMBED_MODEL`
（默认 `text-embedding-3-small`）、`Z_LLM_E2E_ANTHROPIC_MODEL`（默认 `claude-3-5-haiku-latest`）覆盖。

**没配 key 时这 5 个用例是 skipped 而不是 passed** —— 上面表格里的 `Skipped: 5` 就是它们，
不能计入"已验证"。测试图片在运行时用 `BufferedImage` 画一张 240×240 PNG，不往仓库塞 base64 字面量；
两个转发用例断言 `prompt_tokens > 40`，作为"图没被静默丢掉"的探针。

---

## 📦 发布与运行形态

```bash
mvn -B -P central clean deploy
```

`central` profile 补上中央仓要求的四件事：`maven-source-plugin` 的 sources jar、`maven-javadoc-plugin`
的 javadoc jar（绑 `verify`）、`maven-gpg-plugin` 的 `.asc` 签名（也绑 `verify`），再由
`org.sonatype.central:central-publishing-maven-plugin` 打成 `target/central-publishing/central-bundle.zip`
上传。凭证取 `~/.m2/settings.xml` 中 id 为 `central` 的 server（token 认证），**不进任何文档或仓库文件**。

⚠ **`BUILD SUCCESS` 不等于已发布**：profile 里 `waitUntil=uploaded`，Maven 只等到"上传成功"就返回，
之后还有服务端校验与同步。判发布只认 repo1 回读，且用 ranged GET（repo1 对 HEAD 不给 200）：

```bash
curl -s -o /dev/null -w '%{http_code}\n' \
  https://repo1.maven.org/maven2/io/github/yuku123/z-llm-gateway-core/<版>/z-llm-gateway-core-<版>.pom
```

更硬的验收是从干净本地仓拉一次：

```bash
mvn -B -Dmaven.repo.local=/tmp/m2-central-check dependency:get \
  -Dtransitive=false -DremoteRepositories=https://repo1.maven.org/maven2 \
  -Dartifact=io.github.yuku123:z-llm-gateway-starter:<版>
```

聚合 pom 是 `packaging=pom`，`dependency:get` 必须显式带类型 `-Dartifact=io.github.yuku123:z-llm:<版>:pom`。
历史发布节奏实测（0.1.4）：`uploaded` → repo1 五个构件**同时** 200 约 21 分钟，中途 404 不能当失败证据。

发布形状（本轮再次实测）：`flatten-maven-plugin` 是常开（不挂 profile）、`flattenMode=oss`，
repo1 上 `z-llm`/`z-llm-gateway-starter`/`z-llm-gateway-core` 的 `0.1.7` POM 里 `<parent>` 计数为 0、版本落成字面量 ——
消费方**不需要**能解析 `z-boot-parent` 就能拉本仓。

运行形态：本仓无容器/编排资产（无 Dockerfile、compose、k8s、Makefile），产物就是 4 支 jar；
部署方式 = 宿主应用引 starter、带自己的 web 容器与 `z.llm.*` 配置，或把 `z-llm-gateway-admin` 挂进同一个应用。

---

## ⚠️ 已知边界

- 真实上游 E2E 只在配了 key 的环境能跑；本仓默认状态是 5 skipped，其余 4 家 vendor 完全没有真实上游证据
  （协议形状由 `FakeUpstreamE2ETest` 用本地假上游覆盖：真实 HTTP、真实鉴权头、真实响应解析与 SSE 分帧，
  但假上游不等于真实 vendor 的连通性证据）
- `count_tokens` 是估算值（CJK 约 1 字 1 token、其它非 ASCII 约 2 字符 1 token、ASCII 约 4 字符 1 token），
  不是各家 tokenizer 的精确值
- ApiKey 与凭据的**静态配置**（yml/环境变量）改了仍要重启才能生效；运行期改动走的是另外两条路：
  控制面覆盖层（`POST /z-llm/admin/credentials`，可落盘）与 DB 配置面下发（CRUD 后立即生效 + 周期对账）。
  容器里环境变量是启动时注入的，改 yml 不换手段就是重启
- 用量台账（`UsageLedger` 的累计口径）仍是单实例内存态，进程重启即清零；历史窗口成本核算走持久化成本账本
  `GET /z-llm/admin/usage/ledger`（读 `z_llm_gateway_usage_record`，无数据源时降级带 `note`）。`CallRecord` 的
  `resourceType/resourceUnits/resourceUnit` 当前仅在内存明细返回，未落 DB 列；实时 ASR 的资源时长落在 `duration_ms`；限流的 RPM/TPM/并发与每日 token 计数已可放到 z-cache（`zcache.enabled=true`），
  未开时是进程内桶，单实例语义完整、多实例各记各的
- 配置面受管凭据推送仍有"从有变全空"防呆闸：非显式来源（定时对账、手动同步）推空集会被拒绝并保持旧快照；
  用户在控制面显式删光供应商时走的是显式清空路径，不受此闸约束
- `dashscope` / `gemini` 的图片不在转发面内（明确报 400，不静默降级）；`anthropic` 无 embeddings 端点
- 未鉴权 + 坏 body 是 400 而不是 401：body 解析发生在 controller 方法体之前，鉴权在方法体里，
  顺序改不动（要挪得先加 filter/interceptor）
- **网关路径上 mapping 阶段的 415/405/404 不归本库管**（结构性，不是漏改）：0.1.5 把 advice 收窄成只管
  `com.zifang.z.llm.gateway.core.controller` / `com.zifang.z.llm.gateway.admin.controller` 两个包，而这几类异常由
  `HandlerMapping` 抛出、那时 handler 还没定下来 ⇒ 带限定的 advice 一律不参与。0.1.6 把机制量成四腿对照
  （永久闸 `GatewayHttpProtocolTest.mappingPhaseErrorsEvadePackageScopedAdvice`）：裸 advice 接得到
  415/405（阳性腿），限定成本库包名接不到，限定成 `com.zifang` 也接不到。合并进程里能接住 405 的只有
  **裸** advice（z-config-web 那份正是这个形状，给的是 `Result` 信封而不是 `{"error":{...}}`）。
  注意那四腿量的是 MockMvc 层的**可达性**，没有跑合并进程拍过 405 的实际响应体。
  要收 405/415 只有一条路：宿主或 z-config 侧给那份裸 advice 限定包名 / 抬 order，不在本库范围内。

---

## 📄 License

MIT，见仓库根 [`LICENSE`](LICENSE)（版权行 `Copyright (c) 2026 z-opc-foundation`）；根 POM 的
`<licenses>` 同样声明 MIT License。

---

## 文档目录

本项目文档统一收口在 `_doc/` 下（八类固定编号表，桶按需存在）:

- [`_doc/001_arch/`](_doc/001_arch/) — 架构、接口、DB schema、协议、路线图
  - [`00-overview.md`](_doc/001_arch/00-overview.md) — 项目总览：模块架构、核心功能、对外集成与上下游、
    技术特点、目录结构

_Maintained by the z-opc-foundation organization._

---

<!-- z-opc-foundation-sibling-registry:v1 -->
- [`_doc/003_script/`](_doc/003_script/) — 脚本与工具

## 🔗 兄弟仓全景（z-opc-foundation 组织）

本仓隶属于 [z-opc-foundation](https://github.com/orgs/z-opc-foundation/repositories) 组织——一人公司基座的全部自研件（现存 93 仓，含私有仓；口径 2026-12-30 实读 lead 兄弟仓清单）。
> 产品成线后迁出本组织的仓（z-biz-erp / z-biz-rpa 迁入 [z-biz](https://github.com/orgs/z-biz) 组织）不在本清单内；已退役仓（z-agent-proxy / z-kb / z-ontology）迁至 [z-trash](https://github.com/z-trash) 组织 archived 只读。总清单权威持有处在 [z-opc-foundation-lead](https://github.com/z-opc-foundation/z-opc-foundation-lead) `008_组织规范/005_兄弟仓清单.md`。

| 仓 | 一句话说明 |
|---|---|
| [z-agent](https://github.com/z-opc-foundation/z-agent) | 云端 Agent 平台的库与 starter——ReAct/Plan 实现 + 注册中心 + REST 网关 + 只读控制面 |
| [z-agent-kernel](https://github.com/z-opc-foundation/z-agent-kernel) | Agent 框架基座——消息/工具/记忆/provider/会话 SPI + 轻量默认实现（纯 POJO 无 Spring） |
| [z-arthas](https://github.com/z-opc-foundation/z-arthas) | 纯 z-util 生态的 Java 在线诊断工具（对标 Arthas；原名 arthas，2026-12-24 正名）——attach 运行中 JVM，watch/trace/stack/monitor/tt/jad/dump/redefine/mc/ext；1.5.0 纯反射接入 z-jvm guest VM |
| [z-asset](https://github.com/z-opc-foundation/z-asset) | 企业资产台账——实物设备全生命周期 + 域名/证书/许可到期提醒 |
| [z-beat](https://github.com/z-opc-foundation/z-beat) | 轻量服务端日志采集代理（Z-BEAT）——按 z-observer 帧协议采集上报，配 z-observer / z-olap 消费 |
| [z-biz](https://github.com/z-opc-foundation/z-biz) | 商务外壳域——客户/合同/票据/对账四聚合 |
| [z-boot](https://github.com/z-opc-foundation/z-boot) | Spring Boot Starter 聚合仓 + 版本权威（火车制）——唯一消费入口 z-boot-parent |
| [z-bot](https://github.com/z-opc-foundation/z-bot) | 本地 agent 应用——终端 CLI + HTTP/SSE web 控制台 + 多通道 gateway（飞书/钉钉/webhook） |
| [z-cache](https://github.com/z-opc-foundation/z-cache) | RESP2 协议兼容的分布式内存缓存——Java 8 + Netty，Redis 客户端零修改直连 |
| [z-camuda](https://github.com/z-opc-foundation/z-camuda) | 【已退役·归档】基于 Camunda 的工作流封装层（原 z-wf 改名，与现行 z-wf 无共同历史） |
| [z-chaos](https://github.com/z-opc-foundation/z-chaos) | 纯 z-util 生态的 Java 混沌工程/故障注入工具（对标 ChaosBlade 的 JVM 方法级注入面）——attach 运行中 JVM，不改代码不重启，对指定类/方法注入延迟/异常/返回空值/比例抽样故障，destroy/reset 秒级回滚字节码 |
| [z-cognition](https://github.com/z-opc-foundation/z-cognition) | 业务认知域/认知舱——术语/概念/证据链 + memory/kb/ontology 渐进式模块 |
| [z-community](https://github.com/z-opc-foundation/z-community) | 社区线——技术社区/学习专栏/市场资源（自 z-team-org-community 独立成仓） |
| [z-config](https://github.com/z-opc-foundation/z-config) | 分布式配置中心 + 服务注册中心（类 Nacos）——Netty 长连接推送 + React 控制台 |
| [z-coord](https://github.com/z-opc-foundation/z-coord) | 分布式协调基础层（Raft 共识 + MVCC KV + Lease + Watch + Txn + 选主/锁/服务注册 recipe）——对标 etcd/ZooKeeper 内核，z-opcs/z-rpc 已依赖 |
| [z-crm](https://github.com/z-opc-foundation/z-crm) | 客户关系管理（CRM）——客户/联系人/商机/跟进/线索/合同/回款/任务/工单 9 表 + 总览统计，一个依赖拿到全套 `/api/crm/**` 与 `/z-crm/*` 前端面 |
| [z-ctc](https://github.com/z-opc-foundation/z-ctc) | 4A 中心——认证/授权/账户/审计，多租户 JWT + SSO 跨子域 |
| [z-db](https://github.com/z-opc-foundation/z-db) | 自研 Java 17 嵌入式关系型数据库——SQL/索引/事务/WAL+快照持久化 + JDBC 驱动 |
| [z-depot](https://github.com/z-opc-foundation/z-depot) | 自研制品仓库——Maven/npm/OCI 镜像与通用制品托管，替代外部 Nexus（2026-12-30 建仓并推送骨架） |
| [z-dms](https://github.com/z-opc-foundation/z-dms) | 数据源管控底座——统一登记、统一建池、统一探活、变更统一推送 |
| [z-docdb](https://github.com/z-opc-foundation/z-docdb) | 轻量嵌入式文档数据库（JSON 文档 + 过滤器 + 更新算子 + 二级索引 + 聚合）——存储引擎复用 z-util-kv，零第三方运行时依赖 |
| [z-env](https://github.com/z-opc-foundation/z-env) | 本地中间件与基础设施环境——31 个 docker-compose 场景 + make 一键运维 |
| [z-erp](https://github.com/z-opc-foundation/z-erp) | 进销存（ERP）全栈独立仓——物料/供应商/仓库/库存/采购/销售/退货/调拨/盘点 17 表 + 总览，出入库校验库存走事务回滚（⚠ 2026-11-18 旧 z-erp 迁入 z-biz 更名 z-biz-erp；本仓为 2026-12-19 同名重建新仓，与旧仓无共同历史） |
| [z-etl](https://github.com/z-opc-foundation/z-etl) | ETL 引擎——DataX 式线性作业 + Flink 式 DAG 流管道（键控状态/水位/窗口） |
| [z-ext](https://github.com/z-opc-foundation/z-ext) | Java 扩展点框架——@ExtPoint/@ExtImpl 运行期选实现，五档侵入方式 |
| [z-fms](https://github.com/z-opc-foundation/z-fms) | 新制造财务管理系统（FMS）——总账/凭证/科目/账簿/结账/应收应付/往来/资金/费用/成本/固定资产/工资/预算/发票税务/报表/分析/驾驶舱 16 域 + z-meta 元数据仓，`/api/fms/**` 与 `/z-fms/*` |
| [z-frontend-chart](https://github.com/z-opc-foundation/z-frontend-chart) | 平台共享图表包 @yuku123/z-frontend-chart——自研零依赖 Canvas 2D 引擎（16 类图型）+ ECharts 适配层 + ChartOption 契约（2026-12-19 自 z-frontend-render 隔离；0.3.0 图型大扩展） |
| [z-frontend-common](https://github.com/z-opc-foundation/z-frontend-common) | 全仓共享前端基座——AppLayout/LoginPage 等前端规范的唯一承载 |
| [z-frontend-markdown](https://github.com/z-opc-foundation/z-frontend-markdown) | Markdown 通用共享组件包（npm）——MarkdownLiveEditor/NoteMarkdown/MermaidBlock 单一真源 |
| [z-frontend-render](https://github.com/z-opc-foundation/z-frontend-render) | 平台共享前端渲染引擎——后端 schema 是唯一事实源，报表与低代码共用 |
| [z-graph](https://github.com/z-opc-foundation/z-graph) | 独立图数据库——MVCC 版本链存储 + OpenCypher 子集 + Bolt 风格协议 + React 控制台 |
| [z-gw](https://github.com/z-opc-foundation/z-gw) | 自研高性能 API 网关——Netty 手写运行时，Route/Predicate/Filter 模型可嵌 Spring Boot |
| [z-indexer](https://github.com/z-opc-foundation/z-indexer) | 【已抛弃·不克隆】代码索引服务——仓库注册表 + 定时重建索引 + 符号/调用链查询（CEO 2026-12-16 口径已抛弃，能力归 z-cognition 承接） |
| [z-introduce](https://github.com/z-opc-foundation/z-introduce) | 组织仓库展示站——全仓实测元数据汇总成可搜索静态站点 |
| [z-jvm](https://github.com/z-opc-foundation/z-jvm) | 用 Java 写的迷你 JVM——自研类加载 + 字节码解释器 + 宿主互操作；1.1.0 带 guest 诊断桥（可被 z-arthas attach 观测与热替换） |
| [z-kv](https://github.com/z-opc-foundation/z-kv) | 自研 Java 17 嵌入式有序 KV 引擎——LSM-Tree/WAL/SSTable/Bloom 过滤/快照/写批/分级压缩，零第三方运行时依赖（2026-12-30 建仓并推送；此前本地无 .git） |
| [z-laya](https://github.com/z-opc-foundation/z-laya) | 本地决策模型服务与语料/训练管理台——Jev 兼容的结构化判定（choice/score/noul 带概率），自养语料与模型（2026-12-30 建仓并推送；此前本地无 .git） |
| [z-lc](https://github.com/z-opc-foundation/z-lc) | 低代码平台——DB 驱动通用 CRUD 引擎 + 报表/模型设计框架 |
| [z-llm-agent](https://github.com/z-opc-foundation/z-llm-agent) | CLI Agent 服务化——把本机 CLI agent（CC/Hermes/Qoder 等）暴露成 OpenAI 兼容对话 API |
| [z-llm-gateway](https://github.com/z-opc-foundation/z-llm-gateway) | LLM 网关——OpenAI/Anthropic 双协议面 + 多 vendor 凭据池、限流与 token 记账 **（本仓）** |
| [z-llm-msghub](https://github.com/z-opc-foundation/z-llm-msghub) | msgHub 中心消息路由——WebSocket 中心枢纽 + Agent 侧客户端 SDK |
| [z-mcp](https://github.com/z-opc-foundation/z-mcp) | MCP 服务端 + 上游聚合网关——Java 8 手写协议层，Spring Boot 自动装配 |
| [z-meta](https://github.com/z-opc-foundation/z-meta) | 元数据管理平台——租户/应用/接口清单登记 + @BizModel 业务模型采集 |
| [z-mill](https://github.com/z-opc-foundation/z-mill) | 资料磨坊——全格式文档转 Markdown/JSON/纯文本/HTML（对标 MinerU） |
| [z-mist](https://github.com/z-opc-foundation/z-mist) | KMS 分布式密钥/秘密管理平台——集中加密存储 + Netty 协议 + starter 嵌入 |
| [z-mq](https://github.com/z-opc-foundation/z-mq) | 自研分布式消息队列——NameServer+Broker+Store，形状对标 RocketMQ、自有 Netty 协议 |
| [z-msg](https://github.com/z-opc-foundation/z-msg) | 多通道消息 + WebSocket 实时下发基础设施——短信/邮件/站内信/Webhook/IM 平台 |
| [z-observer](https://github.com/z-opc-foundation/z-observer) | 可观测性域——指标/日志/链路 + 告警引擎 |
| [z-olap](https://github.com/z-opc-foundation/z-olap) | 自研 Java 17 嵌入式列式分析与日志数仓——时间分区/WAL/列式压缩段 + SQL 分析查询 + 保留与压缩 |
| [z-opc](https://github.com/z-opc-foundation/z-opc) | 一人公司统一后端+统一前端——单 JVM all-in-one 承载协作/Agent/RPA/交易/资产等业务域与自研中间件 |
| [z-opc-foundation-lead](https://github.com/z-opc-foundation/z-opc-foundation-lead) | 组织治理大脑——事实表、强制规范、跨仓工具集、新机器恢复钥匙（本清单权威持有处） |
| [z-opcs](https://github.com/z-opc-foundation/z-opcs) | 任务撮合/服务市场——用户付费发布诉求，持有者接单完成，金额自动瓜分 |
| [z-ops](https://github.com/z-opc-foundation/z-ops) | 个人公司运维平台——部署单元/镜像构建/WebShell/K8s 巡检 + Ops Agent 执行器 |
| [z-oss](https://github.com/z-opc-foundation/z-oss) | 对象存储服务——自持 local 后端 + aliyun/s3 对接层，starter 注入 OssTemplate |
| [z-product](https://github.com/z-opc-foundation/z-product) | 产品设计信息汇总仓（开发域 PM 工件） |
| [z-qa](https://github.com/z-opc-foundation/z-qa) | 步骤式 API 链路测试平台——用例/计划/执行/报告/质量看板（对标 TestRail·MeterSphere） |
| [z-rpc](https://github.com/z-opc-foundation/z-rpc) | Java 8 + Netty RPC 框架——微内核 + SPI 插件化，形状参照 Dubbo/gRPC |
| [z-rtc](https://github.com/z-opc-foundation/z-rtc) | 生产级实时音视频基础层（WebRTC 信令 + SDP/ICE 协商 + SFU 房间转发 + 媒体轨道模型）——对标 LiveKit/Janus 传输面，JDK 17 + Netty，与 z-voice-demo（ASR/TTS 对话）分工不重叠 |
| [z-schedule](https://github.com/z-opc-foundation/z-schedule) | 分布式任务调度中枢（对标 XXL-Job）——选主 + 时间环排期，starter 嵌入宿主 |
| [z-script](https://github.com/z-opc-foundation/z-script) | 多 DSL 脚本平台 + Mock 平台——沙箱执行/版本灰度/可注册 MCP Tool，starter 内嵌 |
| [z-search](https://github.com/z-opc-foundation/z-search) | 自研 Java 17 全文检索与分析引擎——ES 风格 REST API + 控制台 |
| [z-security](https://github.com/z-opc-foundation/z-security) | 安全线缝合层（原名 z-biz-security，2026-12-15 正名）——场景化策略注册 + 四段流水线缝合与拦截判定 |
| [z-security-audit](https://github.com/z-opc-foundation/z-security-audit) | 审计与合规留痕（数据安全线留痕段）——事件模型 + 哈希链 + 事件出口 SPI + 留存期策略（原 z-audit，2026-12-21 核实 org 内已更名） |
| [z-security-baseline](https://github.com/z-opc-foundation/z-security-baseline) | 终端基线合规引擎（终端安全线预防面）——规则库 + 只读探针 + 判定 + 评分 + 报告 + CLI |
| [z-security-cloud](https://github.com/z-opc-foundation/z-security-cloud) | 云安全态势与权限治理工作台（安全线云原生面）——CSPM 配置检查 + CIEM 权限治理 + 暴露路径 |
| [z-security-compliance](https://github.com/z-opc-foundation/z-security-compliance) | 安全合规与治理工作台（安全线编排系统）——等保2.0/ISO27001 控制项 → 跨仓证据 → 四态评估 + 差距分析 |
| [z-security-detect](https://github.com/z-opc-foundation/z-security-detect) | 端点检测引擎（终端安全线判别面）——规则库 + 条件求值 + 窗口阈值 + 告警抑制 |
| [z-security-forensics](https://github.com/z-opc-foundation/z-security-forensics) | 终端取证引擎（终端安全线复盘面）——证据链 + 时间线 + 可核验取证包 |
| [z-security-llm](https://github.com/z-opc-foundation/z-security-llm) | LLM 应用安全守卫与评测工作台（安全线 AI 攻击面）——四点位护栏 + 工具分级策略 + 红队评测 |
| [z-security-mask](https://github.com/z-opc-foundation/z-security-mask) | 脱敏与遮蔽引擎（数据安全线脱敏段）——按敏感命中位置遮蔽，策略即数据（原 z-mask，2026-12-21 核实已更名） |
| [z-security-network](https://github.com/z-opc-foundation/z-security-network) | 网络安全策略审计台（安全线网络面）——规则表审计 + 遮蔽/冗余 + 推断暴露面 + 分段合规 |
| [z-security-redteam](https://github.com/z-opc-foundation/z-security-redteam) | 紫队与检测覆盖度工作台（安全线红队侧）——威胁画像 + 假设 + 覆盖度 + 检测工程待办 |
| [z-security-response](https://github.com/z-opc-foundation/z-security-response) | 响应处置引擎（终端安全线动手面）——剧本 + 审批闸 + 执行器 + 回滚 |
| [z-security-secret](https://github.com/z-opc-foundation/z-security-secret) | 凭据泄露检测台（安全线 secret 扫描面）——规则 + 掩码指纹 + 白名单 + 准入闸（不存原文不验活） |
| [z-security-sense](https://github.com/z-opc-foundation/z-security-sense) | 敏感识别与分类分级引擎（数据安全线底座）——规则目录 + 可插拔识别器 + 分类分级（原 z-sense，2026-12-21 核实已更名） |
| [z-security-supplychain](https://github.com/z-opc-foundation/z-security-supplychain) | 软件供应链安全与准入工作台（安全线供应链面）——SBOM + 依赖漏洞 + 许可证 + 制品验签 + 准入闸 |
| [z-security-telemetry](https://github.com/z-opc-foundation/z-security-telemetry) | 终端采集与遥测引擎（终端安全线事实来源）——事件模型 + 5 类探测器 + 编排 + 去重 + NDJSON 导出 |
| [z-security-threatintel](https://github.com/z-opc-foundation/z-security-threatintel) | 威胁情报与狩猎工作台（终端安全线情报面）——IOC 库 + 导入校验 + 指标比对 + 狩猎 |
| [z-security-threatmodel](https://github.com/z-opc-foundation/z-security-threatmodel) | 威胁建模与风险评估工作台（安全线设计期）——DFD + STRIDE + 攻击树 + DREAD + 覆盖矩阵 |
| [z-security-vuln](https://github.com/z-opc-foundation/z-security-vuln) | 脆弱性管理工作台（安全线处置闭环）——漏洞/资产目录 + 状态机 + SLA + 例外到期 + 逾期复测 |
| [z-security-watermark](https://github.com/z-opc-foundation/z-security-watermark) | 水印引擎（数据安全线水印段）——显式文字/图片隐写/盲水印，三种技术成对「打+验」（原 z-watermark，2026-12-21 核实已更名） |
| [z-skill](https://github.com/z-opc-foundation/z-skill) | Skill 平台聚合器——归一化各家 Skill 形状，再按各家 API 形状发回 |
| [z-surl](https://github.com/z-opc-foundation/z-surl) | 短网址服务——短码生成/解析/命中统计，starter 一行集成 |
| [z-task](https://github.com/z-opc-foundation/z-task) | 任务协作平台——项目空间/看板/任务卡片（看板范式，对标 Trello·Teambition） |
| [z-team](https://github.com/z-opc-foundation/z-team) | 数字员工协同域——全栈独立仓，自 z-opc 毕业 |
| [z-trade](https://github.com/z-opc-foundation/z-trade) | 交易域独立仓——自 z-opc reactor 迁出 |
| [z-training](https://github.com/z-opc-foundation/z-training) | 培训线——课程/路径/考试/素材/视频/积分（自 z-team-org-learning 独立成仓并更名 training） |
| [z-tsdb](https://github.com/z-opc-foundation/z-tsdb) | 自研 Java 17 嵌入式时序数据库——标签索引/时间分区/WAL/列式压缩段 + 降采样聚合 |
| [z-util](https://github.com/z-opc-foundation/z-util) | 底层 Java 工具库——89 个模块 POM，Java 8/17 口径，按需引用按需升级 |
| [z-vector](https://github.com/z-opc-foundation/z-vector) | 自研 Java 向量数据库——嵌入式+可独立部署，ANN+Payload 过滤，兼容 Qdrant REST |
| [z-voice-demo](https://github.com/z-opc-foundation/z-voice-demo) | 语音链路 demo——流式识别→kernel LLM→流式 TTS→可打断 的契约验证实现 |
| [z-webide](https://github.com/z-opc-foundation/z-webide) | 企业级 WebIDE 后端——Git 仓/共享目录秒变 code-server 实例，全生命周期管理 |
| [z-wf](https://github.com/z-opc-foundation/z-wf) | 自研流程引擎——不依赖 Camunda/Flowable，定义层与运行时全自研 |
