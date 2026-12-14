# ZXH-Study

证据驱动的自主学习与个性化资源生成后端核心引擎（**Java 21 + Spring Boot 4.2 + PostgreSQL 16 (`pgvector`) + Redis 7**）。

> **设计基线**：面向 `2C2G` 真实资源预算的纯后端高密度单体架构——以 PostgreSQL 16 一库承载关系数据、1024 维 `pgvector` HNSW 检索、`pg_trgm`/全文召回与持久化异步任务队列（`async_jobs`），辅以 `Redis 7 (64MB)` 承担令牌版本缓存与高并发防护，外设与 AI 能力通过领域 Port 解耦。

## 核心架构亮点

- **四层清晰依赖（ArchUnit 强门禁）**：`interfaces → application → domain`，`infrastructure → domain`；`domain` 保持纯 Java 零框架/零 IO 依赖，强制构造器注入。
- **B-C 两层知识体系与统一节点引用**：平台公开课 $B_0$ + 机构派生课 $B_x$ + 单层个人拓展节点 `C_Ext` 逻辑合成个人视图；下游全表统一非空 `(target_node_type, target_node_id)`，消除双可空外键陷阱。
- **金融级纯 Append-Only 证据账本**：`Attempt → Assessment → LearningEvidence → MasteryState`，严禁原地 `UPDATE`，通过部分唯一索引防并发冲正分叉，悲观行锁先锁后算与归一化加权衰减避免误判。
- **2C2G 持久化异步队列（`async_jobs`）**：基于 PostgreSQL `FOR UPDATE SKIP LOCKED` CTE 原子抢占 + `lease_until` 租约超时自愈 + Fencing CAS 防僵尸覆写 + 跨异步 MDC `traceId` 透传 + JDK 21 虚拟线程 & `Semaphore(<=2)` 并发硬限。

## 技术栈

| 维度 | 选型 |
| :--- | :--- |
| 语言与框架 | Java 21（开启虚拟线程）、Spring Boot `4.2.0` |
| 数据与迁移 | PostgreSQL 16（`pgvector` + `pg_trgm`）、原生 MyBatis `4.0.1`、Flyway |
| 缓存与防护 | Redis 7（`--maxmemory 64mb`）、HS256 JWT（`nimbus-jose-jwt`）+ `token_version` 即时吊销 |
| AI 调用层 | Spring AI Alibaba `2.1.0.0`（轻量 `ChatClient`/`EmbeddingModel`，外层封装 `AI Port` + 零成本 Mock/故障注入） |
| 质量门禁 | ArchUnit `1.5.1`、Testcontainers（真实 PG16+pgvector 与 Redis 7 容器）、SpringDoc OpenAPI `3.2.1` |

## 仓库结构

```text
.
├── backend/                  # Spring Boot 4.2 后端工程（含 Flyway DDL、MyBatis XML、真容器与 ArchUnit 测试）
│   └── http/                 # REST 联调脚本（m0-health.http / m0-2-auth.http）
├── deploy/                   # 2C2G 本地 Docker Compose（PG16 pgvector + Redis7 64MB）
├── docs/design/              # v1.0 审定设计文档（00 总体架构 ~ 03 逻辑数据建模与约束）
└── .trellis/                 # 工程规范与切片演进记录
```

## 快速开始

### 1. 启动本地基础设施（PG16 + Redis7）
```bash
cp .env.example .env
docker compose -f deploy/docker-compose.yml up -d
```

### 2. 运行全量测试（Testcontainers 自动拉起真实 PG16 & Redis7）
```bash
cd backend
mvn test
```

### 3. 启动后端服务
```bash
cd backend
mvn spring-boot:run
```
启动后可访问：
- 健康检查：`GET http://localhost:8080/api/v1/health`
- Swagger UI：`http://localhost:8080/swagger-ui.html`

## 里程碑进度

- [x] **M0.1 工程底座与 BOM 核验**：Spring Boot 4.2 + MyBatis 4 + Flyway + ArchUnit + Testcontainers + 统一错误码与 `traceId` 链路追踪
- [x] **M0.2 极简 JWT 身份上下文与即时吊销**：`users` 表、BCrypt 哈希、HS256 JWT、Redis `token_version` 缓存与防水平越权上下文
- [x] **M0.3 PG 持久化异步队列 `async_jobs`**：部分唯一防重、`FOR UPDATE SKIP LOCKED` 原子抢占、租约超时自愈、Fencing CAS、跨异步 MDC `traceId`、虚拟线程 + `Semaphore(<=2)` 调度
- [x] **M0.4 `AI Port` 与 Resilience4j 韧性基线**：官方 `spring-ai-starter-model-openai` 统一 `ChatClient + EmbeddingModel`、编程式 `Bulkhead → CircuitBreaker → TimeLimiter` 保护壳、1024 维硬校验与真实 DeepSeek / 硅基流动 Live 实测（M0 底座全线收官）
- [x] **V1a 资料接入与 `MaterialIngestionGraph` 前置门禁**：$B_0$ 默认公开课与选课、`StoragePort` 单遍流式 SHA-256 防重与独立 `UUID` 孤儿补偿、PDFBox 3.0 / POI 纯 Java 解析与 0-Token 乱码/损坏拦截、`.parsed.json` Jackson 3 旁路草稿、`spring-ai-alibaba-graph-core` 三态分类与人机确认断点、M0.3 `onDeadLetter` 死信回写闭环（48/48 真容器 + 真 DeepSeek 实测全绿）
- [ ] **V1b AI 语义拆解挂载 + `PgVectorTypeHandler` 1024 维混合 RAG**（下一切片）
- [ ] **V1c 单体内独立模块「学习总控 Agent」骨架 + 首批标准 Tool**
- [ ] **V2 蓝图自适应出题 `StateGraph` 质检环 + 批改/证据账本与双分支建议**
- [ ] **V3 定制 Markdown 讲解资源生成与原子版本翻转**
- [ ] **V4 多机构 $B_x$ 隔离 + 2C2G 压测可观测收官**

## 设计文档索引

- [`docs/design/00-总体PRD与技术架构基线.md`](./docs/design/00-总体PRD与技术架构基线.md)
- [`docs/design/01-需求拆解与业务流程.md`](./docs/design/01-需求拆解与业务流程.md)
- [`docs/design/02-领域建模与业务对象边界.md`](./docs/design/02-领域建模与业务对象边界.md)
- [`docs/design/03-逻辑数据建模与约束设计.md`](./docs/design/03-逻辑数据建模与约束设计.md)
- [`.trellis/spec/backend-standards.md`](./.trellis/spec/backend-standards.md)
