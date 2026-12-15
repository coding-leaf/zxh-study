# Plan: v1c-2-study-orchestrator (V1c-2 — 学习总控 Agent 编排与 V1 里程碑收官)

> **所处垂直路线位置**：`M0（已完成） → V1a（已完成） → V1b（已完成） → V1c-1（已完成） → V1c-2（本片：单体内独立模块学习总控 Agent + Agentic RAG + 短期记忆与四道安全闸门，V1 收官） → V2（蓝图出题质检环 + 批改/证据账本/双分支建议）`

---

## 本片目标与改动（仅 1 个可独立验证的最小闭环）

把 `V1a ~ V1c-1` 已落地的散装能力（个人知识树、资料状态、超纲候选概念、双路混合检索、分类确认续跑、概念采纳/忽略）收口为单体内独立模块**「学习总控 Agent」（`com.zxh.application.agent`）**，通过统一对话入口 `POST /api/v1/enrollments/{enrollmentId}/agent/chat` 完成「自然语言感知 + 按需 Agentic RAG + 受控写动作 + 代码实录动作回执与原笔记出处」三合一闭环。

```mermaid
flowchart LR
    Req["POST /enrollments/{id}/agent/chat<br/>(message, sessionId?)"] --> Gate["闸门1: 0-Token 入站门禁<br/>1. 核验选课归属当前 studentId<br/>2. 校验字数 <=1000 & sessionId 格式<br/>3. Redis 会话互斥锁 (60s + Lua ownerToken 解锁)<br/>4. 加载最近 10 轮轻量对话记忆"]
    Gate --> Think["StateGraph 节点1: llm_reason<br/>经 AiPort 单轮保护壳调用模型<br/>(Bulkhead=4 -> CB -> TimeLimiter=28s)<br/>返回后立即释放舱壁名额"]
    Think -->|"无工具请求 / 已达 4 轮或时间预算"| Done["出站交账 & 记忆更新<br/>1. 写入本轮纯问答至 Redis (TTL=30min)<br/>2. 返回 replyMarkdown +<br/>   代码实录 executedActions + citations"]
    Think -->|"请求调用工具"| Exec["StateGraph 节点2: guard_and_execute_tools<br/>闸门2/3: 白名单 & Schema 校验 | 跨课防串改<br/>单轮总调 <=6 / 写动作 <=3 / 禁同参复读<br/>串行调既有业务 Service (含混合 RAG)<br/>业务 4xx 软化喂回模型 (零污染熔断器)"]
    Exec -->|"回填截断后的工具结果 (<=4000字)"| Think
```

### 核心设计要点
1. **单轮进保护壳、循环归阿里 `StateGraph`**：
   - 在 `AiPort` / `ResilientAiPortAdapter` / `SpringAiModelInvoker` 扩展单轮带工具定义的对话方法 `chatTurn(...)`（默认实现兼容既有测试桩），底层单次调用 `ChatModel`，**每轮 HTTP 往返独立进出 `Resilience4j` 保护壳并立即释放舱壁**——彻底消除总控在工具节点内调混合 RAG `embedBatch` 时的舱壁重入自锁，同时避免多轮总耗时误触发单次 `28s` 超时与熔断。
2. **7 项受控业务工具（`StudyWorkspaceTools`，4 查 + 3 改，预留分组与 MCP 三元组兼容）**：
   - **只读工具（`READ_ONLY`）**：`get_personal_knowledge_tree`、`list_enrollment_materials`（支持按状态筛选）、`list_pending_concept_candidates`、`search_personal_notes`（按需触发 `V1b` 双路混合 RAG，命中切片自动旁路记入本轮 `citations`）；
   - **受控写工具（`WRITE_MUTATION`）**：`confirm_material_classification`（强制二次核验目标 `material.enrollmentId == 当前路径 enrollmentId` 防跨课串改）、`adopt_concept_candidate`、`ignore_concept_candidate`；
   - **零信任身份隔离**：`AuthenticatedUser` 与 `enrollmentId` 仅由服务端上下文注入，**绝不进入暴露给大模型的参数 Schema**。
3. **四道确定性审查闸门与 Redis 轻量短期记忆**：
   - **入站 0-Token 门禁**：选课归属校验、`message` 非空且 `<= 1000` 字、`sessionId` 匹配 `^[a-zA-Z0-9_-]{1,64}$`（未传自动生成）、同会话 Redis `SET NX EX 60s` 并发互斥锁（冲突返 `409 CONFLICT`，`finally` 用 `ownerToken` Lua 脚本原子解锁）；
   - **循环与配额闸门**：`maxToolRounds = 4`（达上限后尾轮剥离工具强制模型文本收尾）、`maxTotalToolCalls = 6`、`maxWriteToolCalls = 3`、同轮同参重复调用直接阻断、整轮墙钟预算 `55s`、`StateGraph` `recursionLimit = 12`；
   - **异常隔离与体积裁剪**：业务 `BizException(400/403/404/409)` 在壳外捕获并转为结构化失败回执喂回模型解释（`executedActions` 记 `REJECTED`，0% 计入 AI 熔断器）；单次喂回模型的工具输出截断 `<= 4000` 字（单条 RAG 片段 `<= 400` 字）；
   - **短期记忆与代码实录账本**：Redis Key `zxh:agent:mem:{studentId}:{enrollmentId}:{sessionId}`（滑动 `TTL = 1800s`，仅保留最近 `10` 轮纯问答摘要，不存大段 RAG 原始 JSON 防撑爆 `2C2G` 与上下文）；响应中的 `executedActions` 与 `citations` 100% 由 Java 执行器实录组装，绝不采信模型自报；
   - **编译期架构红线**：扩充 `LayerArchitectureTest`，强制约束 `com.zxh.application.agent..` 严禁依赖任何 `*RepositoryPort`、`com.zxh.infrastructure..`、MyBatis/JDBC/Redis（业务读写 100% 走各域 `Application Service`）。

- **留待后续切片**：
  - **`V2`**：题库与蓝图自适应出题质检环 `QuestionOrchestrationGraph`、练习批改、Append-Only 证据账本与双分支学习建议（届时按新分组热插拔挂载组卷与建议 Tool）；
  - **`V3` / `V4`**：定制 Markdown 讲解原子翻转 Tool、多机构隔离与 `2C2G` 压测收官。

---

## 不动区与风险
- **不动区**：零新增 Maven 依赖（不引夹带 `fastjson 1.2` 的 `spring-ai-alibaba-agent-framework`）；不修改任何已执行 Flyway SQL 与 MyBatis Mapper；不改动 `MaterialIngestionGraph` 四阶段离线流水线；`src/main/java` 零生产 Mock 类。
- **关键风险与缓解**：
  1. **并发对话下的舱壁重入死锁**：单轮 `chatTurn` 返回即释放 `Bulkhead(4)`，工具节点在壳外调 `MaterialSearchService.search -> aiPort.embedBatch`，并在集成测试中用 4 并发含 RAG 调用实测零自锁；
  2. **Boot 4.2（Jackson 3）与 `graph-core`（Jackson 2）状态序列化兼容**：沿用 `V1a` 已验证规范，`OverAllState` 仅存轻量标量路由键（`turnId / round / route`），消息历史与实录账本保存在请求级上下文中；
  3. **会话锁超时误删他人新锁**：Redis 会话锁采用随机 `ownerToken` + 3 行 Lua 比对解锁脚本，杜绝误删。

---

## 验证方式
1. `cd backend && mvn test` 全绿（既有测试零回归 + `LayerArchitectureTest` 新增 Agent 隔离断言 + 新增真 PG16/Redis7 集成测试 `V1c2StudyOrchestratorIntegrationTest`）：
   - **安全与配额闸门实测**：跨用户选课 `403`（0-Token 拦截）、同 `sessionId` 并发请求 `409`、跨选课 `materialId` 确认分类被拒（记 `REJECTED` 不串改）、业务 `409` 软化回传且 `CircuitBreaker` 失败计数为 `0`、同参重复工具调用阻断、超过 `maxToolRounds=4` 自动收尾不死循环；
   - **高并发防自锁与多轮记忆实测**：`Bulkhead=4` 满载并发触发 `search_personal_notes`（内部调 `embedBatch`）100% 成功无 `BulkheadFullException`；连续两轮同 `sessionId` 对话正确衔接 Redis 上下文且跨学生隔离；
   - **真实双模型端到端 Live 冒烟测试**（配真实 DeepSeek + 硅基流动 Key 时真跑）：自然语言连续完成“查待办资料与超纲概念 → 下令确认资料分类并采纳超纲概念转 `C_Ext` → 追问概念要点触发 Agentic RAG 检索”，断言 DB 真实落库、`executedActions` 与 `citations` 精确非空。
2. `node .trellis/bin/cli.js spec check` 与 `node .trellis/bin/cli.js diff-tests` 绿灯，并启动独立只读子代理执行 `tlx-verify` 验收。

---

## 关键文件与接力
- **关键文件**：
  - `backend/src/main/java/com/zxh/domain/port/AiPort.java`
  - `backend/src/main/java/com/zxh/domain/port/AgentMemoryPort.java`
  - `backend/src/main/java/com/zxh/infrastructure/ai/SpringAiInvocation.java`
  - `backend/src/main/java/com/zxh/infrastructure/ai/SpringAiModelInvoker.java`
  - `backend/src/main/java/com/zxh/infrastructure/ai/ResilientAiPortAdapter.java`
  - `backend/src/main/java/com/zxh/infrastructure/ai/AiPortConfiguration.java`
  - `backend/src/main/java/com/zxh/infrastructure/cache/RedisAgentMemoryAdapter.java`
  - `backend/src/main/java/com/zxh/application/agent/StudyWorkspaceTools.java`
  - `backend/src/main/java/com/zxh/application/agent/StudyOrchestratorGraph.java`
  - `backend/src/main/java/com/zxh/interfaces/agent/StudyAgentController.java`
  - `backend/src/test/java/com/zxh/architecture/LayerArchitectureTest.java`
  - `backend/src/test/java/com/zxh/infrastructure/V1c2StudyOrchestratorIntegrationTest.java`
- **决策与理由**：
  - **选路线 A（阿里 `graph-core` `StateGraph` + Spring AI 原生工具定义 + `AiPort` 单轮保护壳 + `V1b` 双路混合 RAG 工具化），弃外层 `agent-framework` `ReactAgent` 与框架黑盒 `VectorStore`**：避开 `fastjson 1.2` 依赖污染与保护壳绕过风险，守住知识树节点精准过滤、双路检索精度、`2C2G` 内存预算及确定性溯源账本；若后续阿里新版剥离旧依赖并支持自定义模型网关拦截，可重评。
  - **执行编排决策（单写手 + 独立只读验收，不开多写手 Swarm）**：本片零 DDL/Mapper 变更，仅 12 个文件沿单一调用链紧密咬合，拆多写手并行协调接口成本高于收益；采用主代理按小步串行实现 + 独立只读子代理 `tlx-verify` 挑刺验收，把多写手 Swarm 留给子域正交的 `V2`。
- **下一步**：待负责人确认本计划与默认假设后，执行 `node .trellis/bin/cli.js task start v1c-2-study-orchestrator` 解锁编码并完成实测与只读验收。
