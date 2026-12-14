# 00 - ZXH-Study 总体 PRD 与技术架构基线（v1.0 定稿）

> **文档状态**：v1.0 审定定稿（Single Source of Truth）  
> **适用范围**：`ZXH-Study` 纯后端核心引擎重建工程（Java 21 + PostgreSQL 16 + Redis 7）

---

## 一、产品定位与核心价值

### 1.1 项目定位
- **项目名称**：ZXH-Study · 证据驱动自主学习与个性化资源生成引擎
- **系统形态**：**纯后端核心引擎重建**。彻底解耦历史前端旧契约，按现代 Java 工程规范提供标准 RESTful API（配套 OpenAPI / Swagger 交互文档与极简状态/压测演示台）。
- **核心问题与闭环**：解决通用题库与个人/课程资料错配、AI 出题缺乏依据、主观题判分污染学情、以及“单次高分掩盖长期掌握度真相”的痛点，将学习过程收口为**「资料接收分类 → 异步解析与知识挂载 → 证据采集与 Append-Only 账本 → 掌握度重算 → 双分支干预建议 → 测验/个性化讲解资源生成」**的完整数据闭环。

### 1.2 目标群体与空间隔离
系统通过统一的**课程实例（B 层）**承接两类学习场景，个人资产与学情全部落在**个人视图（C 层）**：

| 场景分类 | 空间类型 | 核心诉求 | 数据隔离边界 |
| :--- | :--- | :--- | :--- |
| **社会自学者 / 考证与职业提升** | 平台默认公开课（$B_0$，`PLATFORM_PUBLIC`） | 上传自有教材/讲义/错题，按考点诊断薄弱项并获取定制讲解 | 个人材料、拓展节点、证据与资源严格限定在 `student_id + enrollment_id` |
| **高校 / 培训机构课程学习** | 机构课程实例（$B_x$，`INSTITUTION`） | 基于 $B_0$ 派生本校教学大纲，支持机构独立课程树与共享题库 | 不同机构 $B_1$、$B_2$ 绝对隔离；学生超纲内容仅落在 C 层个人拓展，绝不污染 B 层 |

---

## 二、核心架构哲学（四大基石）

1. **B-C 两层知识体系与零树复制视图**：
   - 取消独立公共标准层，平台默认公开课 $B_0$ 本身作为标准课程模板，机构课程 $B_x$ 通过 `template_course_id` 派生并独立演进。
   - 学生选课后不复制整棵课程树，个人知识视图由 **所选 B 课程树 + 单层个人拓展节点（`C_Ext`）+ 节点掌握投影（`MasteryState`）** 实时合成。
   - 下游引用知识节点的全部表统一收敛为非空 `(target_node_type, target_node_id)`，配合节点软归档（禁物理删除）与应用层统一领域校验，彻底消除双列可空外键带来的 NULL 索引陷阱与 SQL 分叉。
2. **四重核心业务对象严格解耦**：
   - `MaterialItem`（原文定位与业务收纳单元）≠ `MaterialChunk`（1024 维 `pgvector` 与全文检索切片）≠ `Question`（可组卷评测的标准题库实体）≠ `LearningEvidence`（知识点掌握评测证据）。
3. **金融级纯 Append-Only 证据账本与主客观零污染**：
   - 遵循 `Attempt → Assessment → LearningEvidence → MasteryState`。
   - `LearningEvidence` 严禁原地 `UPDATE`，纠错只能追加 `REVOKE / SUPERSEDE` 冲正记录并通过部分唯一索引防分叉；LLM 超时仅落 `Attempt.PENDING_REGRADE` 状态，绝不写入伪证据；学生主观自评严格隔离在投影表字段内，永不污染客观评测账本。
4. **2C2G 约束下的单库一体化与端口抽象**：
   - 针对 `2C2G` 真实部署环境做严格内存预算，以 PostgreSQL 16 原生能力与插件一库承担关系数据、向量检索、全文召回与持久化异步队列；对外设与 AI 能力统一抽象 Port 端口层，保留向独立 MQ / 对象存储平滑演进的边界。

---

## 三、2C2G 生产部署预算与技术栈定案

### 3.1 2C2G 内存预算与选型权衡
在 `2C2G`（实际可用物理内存约 `1.85 GB`）条件下，显式摒弃重量级中间件（如独立 RabbitMQ ~400 MB、MinIO ~300 MB、独立向量库/ES ~500 MB+、独立 Python Agent 进程），采用极简高密度拓扑：

| 运行组件 | 内存预算 | 承担职责 | 工程取舍说明 |
| :--- | :--- | :--- | :--- |
| **Java 21 应用服务** | ~450–550 MB（`-Xms256m -Xmx512m`） | REST API、领域服务、PG Worker 异步消费者、AI 编排 | 开启虚拟线程，HikariCP 收紧至 `maximum-pool-size=10`，Worker 并发度 `<= 2` |
| **PostgreSQL 16** | ~250–350 MB | 20 张核心业务/基础表 + `pgvector(1024)` HNSW + `pg_trgm`/全文检索 + `async_jobs` (`FOR UPDATE SKIP LOCKED`) | 一库四用，省去 MQ 与独立向量库 ~900 MB 内存，且天然具备本地事务一致性 |
| **Redis 7** | ~60–80 MB（`--maxmemory 64mb`） | 短时防连点（`SET NX EX`）、滑动窗口限流 / Owner Token 解锁（Lua）、热点视图缓存 | 极小内存换取高并发防护与分布式缓存能力 |
| **OS + 容器开销** | ~250–300 MB | Linux 内核、文件系统页缓存、容器运行时 | 合计常驻约 `1.05–1.25 GB`，保留 `600+ MB` 安全余量防 OOM |
| **文件存储 (`StoragePort`)** | 0 MB 额外容器 | 原始上传材料二进制存储 | 线上 2C2G 直落本地持久化卷或按量云 OSS，通过 `StoragePort` 屏蔽差异 |

### 3.2 核心技术栈与硬性边界约束

| 维度 | 锁定选型 | 强制边界与避坑约束 |
| :--- | :--- | :--- |
| **语言与主框架** | `Java 21` + `Spring Boot 4.2.0` | **注**：精确 Maven Central BOM 与周边生态传递依赖兼容性在 `M0` 建工程时以实际 `mvn test` 为准实测核验 |
| **AI 调用层** | `Spring AI Alibaba 2.1.0.0`（严格对齐官方 BOM） | **仅引入轻量模型调用层（`ChatClient` 结构化输出 + `EmbeddingModel`）**；严禁引入 Nacos、Dubbo、微服务注册发现等重型组件；外层必须封装统一 **`AI Port` 接口**，内置**故障注入与零成本压测 Mock 开关** |
| **数据访问与迁移** | 原生 `MyBatis`（`mybatis-spring-boot-starter 4.0+`）+ `Flyway` | 显式手写核心 SQL（行锁、部分唯一冲突、冲正有效集、混合检索）与自定义 `pgvector TypeHandler`；**禁止使用框架黑盒 `VectorStore`**，向量落库与混合检索统一由自定义 MyBatis 操作 `material_chunks` 表 |
| **文档解析** | 纯 Java（`Markdown / TXT` + `Apache PDFBox` + `Apache POI`） | 单文件限制 `<= 10MB`；PDFBox 必须启用**临时文件缓冲**防 JVM 堆 OOM；前置**扫描版 PDF 空文本/乱码拦截**；预留 `ParserPort` 扩展口，一期不做图片 OCR/VLM |
| **并发与韧性** | `Resilience4j` + PG `FOR UPDATE SKIP LOCKED` + `Redis 7` | 外部 LLM/Embedding 调用必须配置超时、熔断与舱壁隔离，**严禁在持有 DB 事务期间发起外部网络 IO**；上传防重用 PG `(enrollment_id, file_sha256)` 唯一索引兜底 + Redis `SET NX EX` 短时防连点；**仅在真正需要多步原子读写（如滑动窗口限流、带 owner token 比对解锁）时使用 Lua 脚本，拒绝伪 Lua 炫技** |
| **质量与架构门禁** | `ArchUnit` + `Testcontainers`（PG+pgvector / Redis）+ `Micrometer / Prometheus` | `domain` 纯算法核零框架/零 IO 依赖；集成测试直连真实 PG+pgvector 与 Redis 容器，**严禁用 H2/内存假实现掩盖真实索引、锁与方言行为** |

---

## 四、包分层与架构依赖红线（由 ArchUnit 强制门禁）

```text
com.zxh
├── interfaces/        # REST Controller、请求/响应 DTO、全局异常处理、OpenAPI 注解（只做参数校验与协议转换）
├── application/       # 用例编排、显式短事务边界（TransactionTemplate）、异步任务 Worker 调度
├── domain/            # 领域模型、状态机规则、纯函数算法核（切分/乱码检测/归一化掌握度/归因/推荐防抖）、Port 接口定义
│                      # 【红线】domain.algorithm 零 Spring/MyBatis/网络/DB 依赖
└── infrastructure/    # MyBatis Mapper & XML、pgvector TypeHandler、Redis/Storage/AI/Parser Port 适配器、Resilience4j 配置
```

**ArchUnit 核心契约**：
1. 单向依赖：`interfaces → application → domain`，`infrastructure → domain`（实现 Port），禁止 `domain` 反向依赖任何外层或框架。
2. 事务收口：仅 `application` 层允许声明或编排事务边界，严禁 `interfaces` 直接调用 Mapper 或在 `@Transactional` 内调用 `AI Port` / `StoragePort` 网络 IO。
3. 租户安全：业务数据访问必须显式携带 `student_id` / `enrollment_id` 或 `course_instance_id` 作用域过滤条件。

---

## 五、全系统 11 条冻结工程与领域铁律（总索引）

1. **定位与 2C2G 底座**：纯后端核心引擎重建；PG 16 全家桶 + Redis 7 (`64MB`) + `StoragePort` 抽象。
2. **技术栈与 AI 边界**：Java 21 + Spring Boot 4.2.0 + Spring AI Alibaba 2.1.0.0（仅 `ChatClient`/`EmbeddingModel`，禁重微服务组件）+ 原生 MyBatis 4.0+（自定义 `pgvector TypeHandler`，禁黑盒 `VectorStore`）+ 统一 `AI Port` 含故障注入/压测 Mock 开关。
3. **域 1 瘦身与统一引用**：B-C 两层（5 表）；`C_Ext` 单层挂载禁嵌套；下游 6 表统一非空 `(target_node_type, target_node_id)` + 节点软归档不物理删 + Java 领域层统一校验。
4. **域 2 分类门禁与切片拆表**：保留 `Material` 三态分类门禁；`MaterialItem` 与 `MaterialChunk` 严格拆表；纯 Java 解析（MD/TXT/PDFBox/POI-DOCX）+ 预留 `ParserPort`。
5. **2C2G 解析防爆与防重**：单文件 `<= 10MB`、Worker 并发 `<= 2`、PDFBox 临时文件缓冲、扫描 PDF 空文本/乱码前置拦截；上传防重走 PG `(enrollment_id, file_sha256)` 唯一索引 + Redis `SET NX EX` 短时防连点，拒绝伪 Lua。
6. **PG 持久化异步任务**：`async_jobs` 表承载 `FOR UPDATE SKIP LOCKED` 并发抢占 + `lease_until` 租约超时自动回队自愈 + 状态机 CAS。
7. **域 3 账本与并发重算铁律**：`LearnerPreference` 合入 `student_enrollments.preference_jsonb`；`LearningEvidence` 纯 Append-Only + `target_evidence_id` 部分唯一索引防分叉 + 排除 `REVOKE` 墓碑 + 窗口最近 100 条；`MasteryState` 严格按 **`INSERT ON CONFLICT DO NOTHING → SELECT FOR UPDATE → 拿锁后查证据重算并 UPDATE`** 顺序执行。
8. **评测与归一化掌握度铁律**：客观题交卷秒判；主观题仅空白卷秒判 0 分，其余统一异步调 LLM 按 Rubric 批改与多知识点归因；高可信证据充分度门禁（`>= 2` 条触发 `WEAK`）；掌握度采用**归一化加权平均** `sum(w_i * score_i) / sum(w_i)`（禁裸乘衰减）；LLM 超时落 `Attempt.PENDING_REGRADE`（不写伪证据，严禁学生自评污染客观账本）。
9. **域 4 练习会话与双部分唯一索引**：补齐 `PracticeSession`（活跃 `recommendation_id` 开卷幂等、`Attempt` 绑定 `(practice_session_id, source_question_id)` 唯一、全卷异步批改落定后推进 `COMPLETED`）；PG 双部分唯一索引硬锁推荐活跃去重与资源系列唯一 `LATEST_ACTIVE`。
10. **链路 07 收敛与原子翻转**：一期仅落地 `EXPLANATION_DOC` Markdown 讲解文档；同系列版本切换在同事务内严格先将旧版降级 `HISTORICAL` 再将新版升级 `LATEST_ACTIVE`（或单条 `CASE WHEN` 原子翻转）。
11. **渐进式协作与验收**：遵循 [`.trellis/spec/collaboration-and-coaching-guide.md`](../../.trellis/spec/collaboration-and-coaching-guide.md) 过招探讨、高价值核心编码训练与答辩级验收。

---

## 六、纵向切片里程碑路线图

遵循`单域物理建模(Flyway DDL) → Java 核心实现(含高价值手写练习) → Testcontainers 实测与故障演练 → 答辩级验收 → 下一里程碑`的渐进节奏：

| 里程碑 | 核心范围 | 标志性验收成果 |
| :--- | :--- | :--- |
| **M0：工程底座与 BOM 核验** | Spring Boot 4.2 + Spring AI Alibaba 2.1 + MyBatis 4 + Flyway + PG16/Redis7 Docker Compose + ArchUnit + `AI Port`（含 Mock/故障注入）+ `users` 与 `async_jobs` 底座 | `mvn test` 全绿（含 Testcontainers 连通 PG `pgvector` 与 Redis），证明 2C2G 参数下可稳态启动 |
| **M1：域 1 + 域 2 闭环** | B-C 知识树与单层 `C_Ext` 逻辑视图合成；材料上传防重、三态分类门禁、PDFBox/POI 解析+乱码拦截、`async_jobs` 租约自愈、`material_chunks` 混合检索（HNSW + 全文 RRF） | 实测并发重复上传防重、扫描 PDF 拦截、强制 Kill Worker 后租约到期自动恢复 |
| **M2：域 3 证据账本与异步批改** | 四阶模型（`Attempt`/`Assessment`/`LearningEvidence`/`MasteryState`）、纯 Append-Only 冲正与防分叉、先锁后算投影重算、客观秒判 + 主观异步 Rubric 批改 + 超时 `PENDING_REGRADE` 重试 | 多线程并发回写同一节点零丢更新测试通过、并发重复冲正被部分唯一索引拦截、模拟 LLM 超时不污染账本 |
| **M3：域 4 推荐与练习闭环** | 链路 06 双分支推荐（活跃去重部分唯一 + `IN_PROGRESS` 保护）+ 链路 08 分级题库、`PracticeSession` 组卷幂等与全卷落定流转 | 实测证据不足发诊断测验 vs 证据充分发强化建议、并发重算不终止 `IN_PROGRESS` 练习 |
| **M4：资源多实例 + 压测可观测收官** | 链路 07 `EXPLANATION_DOC` 资源系列并存与同事务原子翻转；Micrometer/Prometheus 指标、k6/JMeter 压测与 2C2G 内存/P99 实测报告 | 并发发布不触发双 `LATEST_ACTIVE` 冲突；沉淀完整压测数据与面试防御手册 |

---

## 七、权威文档索引

- [`docs/design/01-需求拆解与业务流程.md`](./01-需求拆解与业务流程.md) — 8 条核心业务链路与端到端状态流转（v1.0）
- [`docs/design/02-领域建模与业务对象边界.md`](./02-领域建模与业务对象边界.md) — 四大业务域对象职责、算法规则与不变量（v1.0）
- [`docs/design/03-逻辑数据建模与约束设计.md`](./03-逻辑数据建模与约束设计.md) — 20 张逻辑表清单、PostgreSQL 索引与并发事务约束（v1.0）
- [`.trellis/spec/collaboration-and-coaching-guide.md`](../../.trellis/spec/collaboration-and-coaching-guide.md) — 渐进式协作、高价值编码训练与答辩验收规范
