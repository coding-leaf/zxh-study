# V1c-2 备忘：Spring AI Alibaba 2.1 官方网页速读指南与路线 A 参数清单

> **当前状态**：已拍板走 **路线 A（已引入的阿里 `spring-ai-alibaba-graph-core` `StateGraph` + Spring AI 2.1 原生 `@Tool` / `@ToolParam` / `ToolContext` + 现有 `AiPort` Resilience4j 保护壳）**；暂不启动编码，待项目负责人先学习熟悉后再对齐开跑。

---

## 一、官方网页定制速读路线（全部已实测核验为 `2.1.x` 最新有效链接，约 25 分钟读完）

> **先建立全局地图（为什么你刚打开的 `/docs/quick-start` 跟我们写的略有不同）**：  
> `java2ai.com` 的 `2.1.x` 文档分成两套并列入口：
> - **上层 `Agent Framework`（`/docs/frameworks/agent-framework/...`）**：默认 QuickStart 教的 `ReactAgent`。因该 Maven 包编译期强绑了 `fastjson 1.2.83`、`httpclient5`、`a2a-sdk` 且直连 `ChatModel` 会绕过我们的 `AiPort` 熔断舱壁壳，**我们不引这个包，只看它里面讲「工具调用」和「Hook/Skill 思想」的章节**。
> - **底层 `Graph Core`（`/docs/frameworks/graph-core/...`）**：讲 `StateGraph` 状态图——**这是我们已经引在 `pom.xml` 里，且接下来 `V1c-2`（总控 ReAct 图）和 `V2`（出题独立解题质检循环图）100% 直接用来写代码的包**。

### 第 1 站（5 分钟，必读）：Graph 工作流编排快速开始
- **网页**：https://java2ai.com/docs/frameworks/graph-core/quick-start
- **核心概要**：
  - 只引 `spring-ai-alibaba-graph-core`，演示 `new StateGraph(...)` → `.addNode("name", node_async(state -> Map.of(...)))` → `.addConditionalEdges(..., edge_async(...), Map.of(...))` → `.compile()` 得到可复用 `CompiledGraph` → `.invoke(Map.of(...))` 执行。
  - 可直接对照本项目已落地的 `MaterialIngestionGraph.java` 看，结构完全一致。

### 第 2 站（6 分钟，必读）：Graph Core 核心概念
- **网页**：https://java2ai.com/docs/frameworks/graph-core/core/core-library
- **核心概要**：
  1. **状态合并策略 `KeyStrategy`**：节点不直接修改 `OverAllState`，而是返回增量 `Map`；`ReplaceStrategy` 覆盖最新值（如当前轮次 `round`、路由键 `route`），`AppendStrategy` 追加到列表（如步骤轨迹）。
  2. **防死循环硬保险 `CompileConfig`**：`.compile(CompileConfig.builder().recursionLimit(12).build())` 限制图最大步数，外加 `GraphLifecycleListener`（`before / after / onError`）做节点耗时与异常监控。
  3. **状态序列化铁律（官网重点提示）**：Graph 运行中会复制/序列化 `OverAllState`；模型客户端、连接池等依赖只能放节点构造参数，不能塞进 `OverAllState`。结合我们 Boot 4.2（Jackson 3）与 `graph-core`（Jackson 2）共存背景，**`OverAllState` 只放标量（`Long / Integer / String / Boolean`）最稳**。

### 第 3 站（5 分钟，必读·一鱼两吃）：条件循环与迭代修订（Review Loop）
- **网页**：https://java2ai.com/docs/frameworks/graph-core/examples/review-loop
- **核心概要**：
  - 演示 **`draft → review → AsyncCommandAction 条件边`** 循环模式：达标则走 `finish -> END`；未达标且 `version < reviewBudget` 则走 `revise -> draft` 跳回重跑；预算耗尽则强制降级退出 `END`。
  - **直接对应接下来两个核心模块**：
    1. **`V1c-2` 学习总控 Agent 图**：`llm_reason`（模型单轮推理）↔ `guard_and_execute_tools`（审查+调业务 Service），无工具调用或达到 `maxToolRounds=4` 即退出；
    2. **`V2` 蓝图出题质检图（`QuestionOrchestrationGraph`）**：`出题 → AI 独立解题质检 → 不通过且重写 < 2 轮则跳回重写`，和这页官方例子几乎 1:1 对应。

### 第 4 站（8 分钟，必读·直接对应写代码 API）：工具与工具调用（阿里中文页 + Spring AI 底层循环页）
- **阿里 2.1 中文精讲页（写得极紧凑，强烈推荐通读）**：https://java2ai.com/docs/frameworks/agent-framework/tutorials/tools
- **Spring AI 官方 `ChatModel` 手动驱动循环原版页**：https://docs.spring.io/spring-ai/reference/api/tools/chatmodel-tool-calling.html
- **核心概要（只抓 4 个关键点）**：
  1. **注解定义 + 一键转回调**：方法加 `@Tool(description = "...")`、参数加 `@ToolParam(description = "...", required = false)`，用 `ToolCallbacks.from(studyWorkspaceTools)` 自动生成带 JSON Schema 的 `ToolCallback[]`（零手搓 JSON Schema）。
  2. **`ToolContext` 服务端隐式传参（防越权核心）**：调用时在 Options 里塞 `.toolContext(Map.of("studentId", ..., "enrollmentId", ...))`，工具方法签名加 `ToolContext context` 读取；**该 Map 绝不会暴露进发给大模型的 JSON Schema**。
  3. **为什么走 `ChatModel` 单轮调用（对应页内「直接调用 ChatModel / Driving the Loop Manually」小节）**：
     - `ChatClient` 默认带 `ToolCallingAdvisor` 黑盒跑完整个多轮循环；
     - 而 **`chatModel.call(prompt)` 绝不自动执行工具，只发 1 次 HTTP 请求就返回 `ChatResponse`**！由我们的 `StateGraph` 节点先释放 `AiPort` 舱壁，再检查 `reply.hasToolCalls()` → 跑自定义审查管道 → 调 `toolCallingManager.executeToolCalls(prompt, reply)`（或逐个受控调用）→ 用 `executed.conversationHistory()` 进入下一轮 `chatModel.call`。
     - **官方细节提醒（Override Semantics）**：在 `ChatModel` 层，每次请求 `ToolCallingChatOptions` 传的 `toolCallbacks` 是**整体替换**；到达最大轮次想逼模型只总结不调工具时，最后一轮不传 `toolCallbacks` 即可。
  4. **调用限额与异常处理器**：`DefaultToolCallingManager` 默认单工具 40 次 / 单轮总计 150 次（需收紧！）；`ToolCallLimitBehavior.RETURN_ERROR_RESPONSE` 与 `ToolExecutionExceptionProcessor` 可把超限或业务报错转成文本交回模型优雅解释，而非直接抛 HTTP 500。

### 第 5 站（5 分钟，选读·只看设计思想，不背 API）：Agents / Hooks / Skills 概念扫盲
- **`ReactAgent` 教程**：https://java2ai.com/docs/frameworks/agent-framework/tutorials/agents
- **`Hooks 和 Interceptors`**：https://java2ai.com/docs/frameworks/agent-framework/tutorials/hooks
- **`Skills 技能（渐进式披露）`**：https://java2ai.com/docs/frameworks/agent-framework/tutorials/skills
- **核心概要**：
  - 看一眼就能印证：`ReactAgent` 底层就是 `StateGraph` + 模型/工具双节点；`Hooks/Interceptors` 就是在「模型调用前后」和「工具调用前后」切入限流、上下文裁剪和权限审查（对应我们设计的四道审查关卡）；`Skills` 就是工具/规范多了以后按需渐进式披露 `SKILL.md` 和工具组，避免撑爆系统提示词。

### 可直接跳过不看的章节（省下 70% 翻页时间）
- **跳过** `/docs/frameworks/agent-framework/advanced/a2a`（分布式 A2A + Nacos，2C2G 单体不用）
- **跳过** `/docs/frameworks/studio/quick-start`（Studio UI 调试台）
- **跳过** 百炼 RAG / `VectorStore` 章节（我们已用原生 MyBatis + `pgvector(1024)` + RRF 全文混合检索实现，禁用黑盒 `VectorStore`）
- **跳过** `/docs/frameworks/multimodality`（多模态音视频）及所有带 `/docs/1.x/`、`/docs/2.0.x/` 前缀的旧版页面。

---

## 二、路线 A 核心参数备忘（学完回来直接对照拍板）

1. **V1c-2 首批 7 个 `@Tool`（分组：`KNOWLEDGE_AND_MATERIAL`）**：
   - `READ_ONLY`：`get_personal_knowledge_tree`、`list_enrollment_materials`、`list_pending_concept_candidates`、`search_personal_notes`（自动采集真实 `citations`）；
   - `WRITE_MUTATION`：`confirm_material_classification`（强制二次校验 `material.enrollmentId == 当前 enrollmentId`）、`adopt_concept_candidate`、`ignore_concept_candidate`。
2. **四道审查与配额默认水位（`zxh.agent.*`）**：
   - 入站 0-Token 门禁：选课归属校验、`maxUserMessageChars = 1000`、`sessionId` 正则校验、同会话 Redis `SET NX` 并发锁 `60s`；
   - 循环与防刷：`maxToolRounds = 4`、`maxTotalToolCallsPerTurn = 6`、`maxWriteToolCallsPerTurn = 3`、`blockDuplicateToolCallInTurn = true`、整轮总预算 `55s`、`StateGraph` `recursionLimit = 12`；
   - 单轮模型与裁剪：`temperature = 0.1`、`maxTokens = 1024`、`maxToolOutputChars = 4000`、`ragSnippetMaxChars = 400`；业务 `4xx BizException` 软化为工具失败回执回传模型（0% 计入 AI 熔断器）；
   - 短期记忆与架构铁律：Redis Key `zxh:agent:mem:{studentId}:{enrollmentId}:{sessionId}`（`TTL = 1800s`，保留最近 `10` 轮纯问答文本）；`executedActions` 与 `citations` 100% 由 Java 旁路实录；ArchUnit 严禁 `com.zxh.application.agent..` 直连仓储/DB。
