# Plan: m0-4-ai-port (M0.4 — 基于 Spring AI 2.1 官方 Starter 的统一 `AiPort` 与 Resilience4j 保护壳)

## 本片目标与改动（仅 1 个可独立验证的最小闭环）
在零手写 HTTP 客户端、零双套适配器维护的前提下，直接复用 `pom.xml` 已引入的 `spring-ai-bom:2.1.0`，增量引入官方 `org.springframework.ai:spring-ai-starter-model-openai`，通过 Spring AI 原生 **`ChatClient` + `EmbeddingModel`** 实现**唯一一套 `AiPort` 适配器**，外层包裹纯编程式 `Resilience4j` 保护壳（`Bulkhead → CircuitBreaker → TimeLimiter`）与 1024 维硬校验；既能用原生配置直连 DeepSeek（Chat）+ 硅基流动 `BAAI/bge-m3`（1024 维 Embedding）做真实 Live 实测，也能通过配置开关无缝切回阿里百炼 DashScope。

```mermaid
flowchart LR
    Biz["业务用例 (M1/M2/M3)<br/>仅依赖纯 Java AiPort"] --> BH["1. Bulkhead (最外层)<br/>并发上限 <= 4<br/>满载快拒, 不误触上游熔断"]
    BH --> CB["2. CircuitBreaker (中层)<br/>仅记录上游故障(超时/429/5xx/网络/脏JSON/错维度)<br/>本地 4xx 参数错前置校验, 绝不进熔断"]
    CB --> TL["3. TimeLimiter (内层)<br/>28s 强掐 (严格 < async_jobs 60s 租约)<br/>超时抛给 CB 计入失败率"]
    TL --> Adapter["唯一实现: SpringAiClientAdapter<br/>Spring AI 原生 ChatClient + EmbeddingModel<br/>出口硬校验: 非空 / 批量数匹配 / 维度 == 1024"]
    Adapter -->|"默认 openai starter"| OAI["spring-ai-starter-model-openai<br/>chat.* -> DeepSeek / embedding.* -> SiliconFlow bge-m3<br/>timeout=25s, max-retries=0"]
    Adapter -.->|"配置切换 dashscope"| DS["spring-ai-alibaba-starter-dashscope<br/>RestClientCustomizer connect=5s / read=25s"]
```

### 核心设计（单一实现 + 源码核验的 Spring AI 2.1 防坑配置）
1. **依赖增量（`backend/pom.xml`）**：
   - 新增官方 `org.springframework.ai:spring-ai-starter-model-openai`（由已有 `spring-ai-bom:2.1.0` 管理版本）；
   - 新增纯 Java `Resilience4j 2.4.0` 核心库（`resilience4j-bom` + `resilience4j-circuitbreaker` / `resilience4j-timelimiter` / `resilience4j-bulkhead`），**不引入 Spring Boot 3 AOP Starter**，零 Boot 4.2 兼容风险。
2. **领域层纯 Java 插座与错误码（`com.zxh.domain`）**：
   - `domain/port/AiPort.java`（纯 Java 零框架依赖，ArchUnit 强守）：
     - `<T> T chatForObject(String systemPrompt, String userPrompt, Class<T> responseType);`
     - `List<float[]> embedBatch(List<String> texts);`
     - `default float[] embed(String text)`（单条便捷重载，委托 `embedBatch(List.of(text)).getFirst()`）
   - `domain/common/ErrorCode.java` 增补 3 个可重试路由错误码：
     - `AI_UPSTREAM_RATE_LIMITED("AI_UPSTREAM_RATE_LIMITED", 429, "智能服务当前请求过多，请稍后重试", true)`
     - `AI_UPSTREAM_ERROR("AI_UPSTREAM_ERROR", 502, "智能服务暂时异常，请稍后重试", true)`
     - `AI_CIRCUIT_OPEN("AI_CIRCUIT_OPEN", 503, "智能服务暂不可用，请稍后重试", true)`
3. **Spring AI 2.1 双 Starter 共存与底层超时对齐（已核验官方源码与字节码）**：
   - **防双 Bean 冲突**：`application.yml` 显式配置：
     - `spring.ai.model.chat=${AI_CHAT_PROVIDER:openai}`、`spring.ai.model.embedding=${AI_EMBEDDING_PROVIDER:openai}`；
     - `spring.ai.dashscope.enabled=${AI_DASHSCOPE_ENABLED:false}`（已核验 `ConditionalOnDashScopeEnabled` 默认 `matchIfMissing=true`，显式关闭防 `NoUniqueBeanDefinitionException`）。
   - **原生独立端点配置**：
     - `spring.ai.openai.chat.base-url` / `api-key` / `options.model`（接 DeepSeek）；
     - `spring.ai.openai.embedding.base-url` / `api-key` / `options.model`（接硅基流动 `BAAI/bge-m3`）。
   - **超时与重试防坑（关键）**：
     - 查 Spring AI 2.1 源码确认 `spring-ai-starter-model-openai` 底层使用官方 `openai-java` SDK（OkHttp，而非 `RestClient`），默认 `timeout=60s`、`max-retries=3`；
     - 必须显式配置 **`spring.ai.openai.timeout=25s`** 且 **`spring.ai.openai.max-retries=0`**（关闭 SDK 暗中重试，防止 3 次重试叠加冲破 28s `TimeLimiter` 与 60s `async_jobs` 租约，且确保每次失败都真实计入熔断器）；
     - 同时配置 `RestClientCustomizer`（`JdkClientHttpRequestFactory`：`connectTimeout=5s`、`readTimeout=25s`），保障未来切到 `dashscope`（底层用 `RestClient`）时同样具备真实 TCP 超时。
4. **唯一实现 + 编程式保护壳（`com.zxh.infrastructure.ai`，生产代码零 Mock/Stub）**：
   - `AiProperties`（`@ConfigurationProperties(prefix = "zxh.ai")`）：绑定 `expectedEmbeddingDimension=1024`、`timeLimiterSeconds=28`（`< 60s` 租约）、`httpConnectSeconds=5`、`httpReadSeconds=25`、`bulkheadMaxConcurrent=4`、`cbFailureRate=50`、`cbMinimumCalls=5`、`cbSlidingWindowSize=10`、`cbWaitOpenSeconds=30`。
   - `SpringAiInvocation`（包级内部委托接口，仅封装最薄一层 Spring AI `ChatClient` + `EmbeddingModel` 调用，供单测注入故障演练；**生产环境只有唯一实现 `SpringAiModelInvoker`**）：
     - `chatForObject`：使用 Spring AI 原生 `ChatClient.prompt().system(...).user(...).call().entity(responseType)` 完成强类型结构化输出；
     - `embedBatch`：使用 Spring AI 原生 `EmbeddingModel.embed(List<String>)`。
   - `ResilientAiPortAdapter implements AiPort`：
     - 前置参数校验（空 prompt / null `responseType` / 空批量列表或含空白项）直接抛本地 `BizException(ErrorCode.BAD_REQUEST)`，**不进入保护壳、绝不计入熔断**；
     - 编程式严格按 **`Bulkhead`（外）→ `CircuitBreaker`（中）→ `TimeLimiter`（内，28s，虚拟线程执行）** 包装调用；
     - `CircuitBreakerConfig.recordException(...)` 白名单仅记录上游故障（`TimeoutException`、`AI_UPSTREAM_TIMEOUT`、`AI_UPSTREAM_RATE_LIMITED`、`AI_UPSTREAM_ERROR`、上游 HTTP/网络/解析异常），严禁把本地 4xx 计入熔断；
     - 出口硬校验：`chatForObject` 非空；`embedBatch` 返回条数 `== texts.size()` 且**每条向量长度严格 `== 1024`**，异常统一转译为带准确 `ErrorCode` 与 `retryable=true` 的 `BizException`。
   - `AiPortConfiguration`：装配唯一 `SpringAiModelInvoker` + `ResilientAiPortAdapter` + `RestClientCustomizer`。

- **留待后续切片**：
  - `PgVectorTypeHandler` 与 `StoragePort`：顺延至 M1（`materials` / `material_chunks`）用到时再落地。
  - Token 用量统计与 Prometheus 监控面板：顺延至 M4 收官。

## 不动区与风险
- **不动区**：
  - 不手写 `OpenAiCompatibleAiClient`、不维护双套 AI 客户端、不在 `src/main/java` 中放置 `StubAiClient`；
  - 不修改 `V1~V3` Flyway 迁移与 M0.1~M0.3 已验收代码；不新增对外 HTTP 接口；`LayerArchitectureTest` 零豁免新增。
- **已知风险与缓解**：
  - **DeepSeek 模型名与 OpenAI SDK 兼容性**：`zhilian\backend\.env` 中记录的 `deepseek-flash` 与标准 `deepseek-chat` 差异、以及硅基流动 `BAAI/bge-m3` 对 OpenAI `/embeddings` 响应字段的兼容性，将在 M0.4 真实 `M04AiLiveSmokeTest` 中直接真机实测核验（若需 `base-url` 末尾 `/v1` 处理，现场实测校准）；
  - **Spring AI `openai-java` 异常类型识别**：在 `ResilientAiPortAdapter` 中统一解析 HTTP 状态码 / 异常链（识别 429 限流、5xx、超时、网络异常、结构化 JSON 反序列化异常），保证错误码精准转译且对外不泄露密钥或内部堆栈。

## 验证方式
1. **自动化回归 + 故障演练测试（零 Key 可跑）**：`cd backend && mvn test` 全绿（既有 26 个测试 + 新增 `M04AiResilienceTest`）：
   - 保护壳嵌套顺序：连续超时触发 `CircuitBreaker` 跳闸打开，后续请求直接快拒 `AI_CIRCUIT_OPEN`；
   - 熔断范围隔离：连续触发本地 4xx（空 prompt / 空批量列表）绝不打开熔断器；
   - `Bulkhead` 隔离：并发超上限时快拒 `AI_CIRCUIT_OPEN`，不误触上游熔断器；
   - 故障转译与硬校验：模拟 429 → `AI_UPSTREAM_RATE_LIMITED(retryable=true)`、500/脏 JSON/错误维度（如 512 维）→ `AI_UPSTREAM_ERROR(retryable=true)`、超时 → `AI_UPSTREAM_TIMEOUT(retryable=true)`；
   - `embedBatch` + `embed` 单条便捷重载与 `1024` 维硬校验；
   - `LayerArchitectureTest`（ArchUnit）零新增豁免全绿。
2. **真实大模型 Live 冒烟测试（配置本地 `.env`/环境变量后直接真调）**：`M04AiLiveSmokeTest`：
   - 启动真实 Spring Boot 上下文，通过真实 `AiPort`（`spring-ai-starter-model-openai`）真调 DeepSeek Chat 结构化输出（强类型 Java `record`）；
   - 真调硅基流动 `BAAI/bge-m3` `embedBatch` 批量向量化，硬断言返回精确 2 条非全零 `float[1024]` 向量。
3. `node .trellis/bin/cli.js spec check` 与 `node .trellis/bin/cli.js diff-tests` 绿灯。

## 关键文件与接力
- **关键文件**：
  - `backend/pom.xml`
  - `backend/src/main/java/com/zxh/domain/common/ErrorCode.java`
  - `backend/src/main/java/com/zxh/domain/port/AiPort.java`
  - `backend/src/main/java/com/zxh/infrastructure/ai/{AiProperties,SpringAiInvocation,SpringAiModelInvoker,ResilientAiPortAdapter,AiPortConfiguration}.java`
  - `backend/src/main/resources/application.yml` & `.env.example`
  - `backend/src/test/java/com/zxh/infrastructure/{M04AiResilienceTest,M04AiLiveSmokeTest}.java`
- **已确认决策**：引入官方 `spring-ai-starter-model-openai`，统一经 Spring AI `ChatClient` + `EmbeddingModel` 实现唯一一套 `AiPort`（不手写 HTTP 客户端、不维护双套实现）；`spring.ai.openai.timeout=25s` + `max-retries=0` + `RestClientCustomizer(5s/25s)` + `TimeLimiter=28s`（`< 60s` 租约）；`Bulkhead → CircuitBreaker → TimeLimiter`；`embedBatch` + 1024 维硬校验；`PgVectorTypeHandler` 与 `StoragePort` 顺延 M1。
- **下一步**：待用户确认更新后的 `plan.md` 后，执行 `node .trellis/bin/cli.js task start m0-4-ai-port` 启动实施，并用真实 DeepSeek + 硅基流动 Key 跑通 Live 实测。
