---
covers:
  - backend/src/main/java/com/zxh/infrastructure/ai/**
  - backend/src/main/resources/application*.yml
  - backend/pom.xml
watch: []
---
# Spring AI 2.1 + Resilience4j 接入暗坑（ZXH-Study）

1. **官方 Starter 优先，单一适配器**：优先使用 `spring-ai-bom` 官方 Starter（如 `spring-ai-starter-model-openai`），`AiPort` 在生产代码仅维护唯一一套基于 `ChatClient + EmbeddingModel` 的实现，通过原生 `spring.ai.openai.chat.*` / `embedding.*` 分别指向不同 OpenAI 兼容端点，严禁手写并行 HTTP 客户端维护两套代码。
2. **OpenAI Starter 底层超时与重试暗坑**：Spring AI 2.x 的 `spring-ai-starter-model-openai` 底层使用 `openai-java` SDK（OkHttp，非 `RestClient`），默认 `timeout=60s`、`max-retries=3`。必须显式配置 `spring.ai.openai.timeout=25s`（严格小于 `async_jobs` 60s 租约）且 `max-retries=0`（禁止 SDK 暗中重试击穿租约或隐藏上游故障）。
3. **与 DashScope Starter 共存防冲突**：`spring-ai-alibaba-starter-dashscope:2.1.0.0` 的 `@ConditionalOnDashScopeEnabled` 默认 `matchIfMissing=true`。启用 OpenAI Starter 时必须显式设 `spring.ai.dashscope.enabled=false` + `spring.ai.model.{chat,embedding}=openai` 防双 `ChatModel`/`EmbeddingModel` 冲突；切回 DashScope 时其底层走 `RestClient`，需保留 `RestClientCustomizer(connect=5s / read=25s)`。
4. **Resilience4j 编程式保护壳顺序与校验**：仅引入 `resilience4j` 纯核心库（不引 Boot 3 AOP Starter），严格按 `Bulkhead(外) → CircuitBreaker(中) → TimeLimiter(内, 28s)` 嵌套；仅上游故障（超时/429/5xx/网络/非法 JSON/错误维度）计入熔断，本地 4xx 参数校验前置拦截、绝不进熔断；`embedBatch` 出口硬校验返回数量匹配且每条向量严格为 `1024` 维。
