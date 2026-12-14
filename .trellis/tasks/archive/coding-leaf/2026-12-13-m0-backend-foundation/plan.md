# Plan: m0-backend-foundation (M0.1 — 最小底座骨架、BOM 验真、错误/TraceId 与 ArchUnit)

## 目标与改动
将原庞大 M0 拆分为 4 个独立微切片（`M0.1` → `M0.2` → `M0.3` → `M0.4`）。本任务**严格收口为 `M0.1` 极小切片**，只做 4 件互相紧耦合的起步验证（预计新增 ~12 个核心文件，100% 可亲手跑通与打崩复盘）：

1. **工程脚手架与 BOM 依赖树验真（排雷第一步）**：
   - 创建 `deploy/docker-compose.yml`（2C2G 极简栈：`pgvector/pgvector:pg16` + `redis:7-alpine --maxmemory 64mb --appendonly yes`）、`.gitignore`（严防 `.env` / 密钥入库）与 `.env.example`。
   - 创建 `backend/pom.xml`：锁定 `Java 21` + `Spring Boot 4.2.0` + `Spring AI 2.1.0` + `Spring AI Alibaba 2.1.0.0`（core/extensions 双 BOM）+ **在 `<dependencies>` 中显式引入实际要用的轻量模型 starter（如 `spring-ai-alibaba-starter-dashscope`，严禁引入 Nacos 等微服务重组件；无真实 API Key 时通过 `application.yml` 占位符/关闭自动探测确保启动零报错）** + `mybatis-spring-boot-starter 4.0.1` + `Flyway` + `PostgreSQL` + `Redis` + `ArchUnit` + `Testcontainers` + `springdoc-openapi-starter-webmvc-ui 3.2.1`（若与 Boot 4.2 存在运行时不兼容则当场移除并保留 `backend/http/m0-health.http` 兜底）。
   - 创建 `V1__init_extensions.sql`：仅初始化 `vector` 与 `pg_trgm` 扩展（不提前建业务表）。
2. **流派 C 错误管理与内外信息隔离**：
   - `domain/common/`：`NodeType`（`enum`）、`NodeRef`（`record`）、`ErrorCode`（`enum`，含 `code / httpStatus / userMessage / retryable`）、`BizException`（区分对外 `userMessage` 与对内 `detailMessage`）。
   - `interfaces/common/`：`ApiResponse<T>`（`record(code, message, data, traceId)`）与 `GlobalExceptionHandler`（真实 HTTP `200/4xx/5xx`，响应体严禁泄露 `detailMessage` 与堆栈）。
3. **HTTP 链路追踪（`traceId` / MDC）与严格四层探活链路（零 ArchUnit 豁免后门）**：
   - `interfaces/common/TraceIdFilter`：读取/生成 `X-Trace-Id` 写入 SLF4J `MDC`、回写响应头与 `ApiResponse.traceId`，`finally` 必清 `MDC`。
   - **严格四层探活**：`interfaces/health/HealthController` → `application/health/HealthCheckService` → `domain/port/InfraHealthProbePort` ← `infrastructure/health/PgAndRedisHealthProbeAdapter`（`interfaces` 层绝不直接引入 `DataSource` / `JdbcTemplate` / `RedisConnectionFactory`），实测校验 PostgreSQL + `pgvector` 扩展 + Redis 连通性。
   - `logback-spring.xml`：控制台/日志格式显式带 `[%X{traceId}]`。
4. **ArchUnit 四层架构门禁（`LayerArchitectureTest`）**：
   - 在 `mvn test` 期强制守护 `interfaces → application → domain`、`infrastructure → domain`、`domain` 零 Spring/MyBatis/JDBC/HTTP 依赖、全工程禁用字段 `@Autowired`。

### 本微切片文件清单（精简可控）
```text
.gitignore
.env.example
deploy/docker-compose.yml
backend/
├── pom.xml
├── http/m0-health.http
├── src/main/resources/
│   ├── application.yml
│   ├── logback-spring.xml
│   └── db/migration/V1__init_extensions.sql
├── src/main/java/com/zxh/
│   ├── ZxhStudyApplication.java
│   ├── domain/
│   │   ├── common/{NodeType,NodeRef,ErrorCode,BizException}.java
│   │   └── port/InfraHealthProbePort.java
│   ├── application/
│   │   └── health/HealthCheckService.java
│   ├── infrastructure/
│   │   └── health/PgAndRedisHealthProbeAdapter.java
│   └── interfaces/
│       ├── common/{ApiResponse,TraceIdFilter,GlobalExceptionHandler}.java
│       └── health/HealthController.java
└── src/test/java/com/zxh/
    ├── architecture/LayerArchitectureTest.java
    ├── interfaces/ErrorHandlingAndTraceTest.java
    └── infrastructure/M01ContainersSmokeTest.java
```

### 后续 M0 微切片拆解路线（不在本任务实现）
- **`M0.2`**：`V2__init_users.sql` + 极简 JWT 认证过滤器 + Redis `token_version` 即时吊销 + 防水平越权验真（~10 文件）。
- **`M0.3`**：`V3__init_async_jobs.sql` + `AsyncJobMapper.xml`（**保留为你亲手编写的核心 SQL 练习：`FOR UPDATE SKIP LOCKED` + 租约自愈 CAS**）+ 跨异步 `traceId`/MDC 恢复 + 并发抢占与假死自愈测试（~8 文件）。
- **`M0.4`**：`AI Port`（Spring AI Alibaba 2.1 轻量调用 + 未配 Key 默认零成本 Mock + 故障注入 + 编程式 Resilience4j 熔断/超时）+ `PgVectorTypeHandler` + `StoragePort` 本地盘实现（~10 文件）。

## 不动区与风险
- **不动区**：
  - 本任务**不写**用户表/JWT（留 `M0.2`）、**不写** `async_jobs` 队列（留 `M0.3`）、**不写** `AI Port` / Resilience4j / `PgVectorTypeHandler` / `StoragePort`（留 `M0.4`），**不写**四大业务域任何代码。
  - 不引入 H2 内存数据库、不引入 Nacos/Dubbo/Spring AI VectorStore、不触碰外部仓库。
- **已知风险与排查顺序**：
  1. `Spring Boot 4.2.0` + `Spring AI Alibaba 2.1.0.0` BOM + `MyBatis 4.0.1` + `SpringDoc 3.2.1` 可能在 Jackson 3（`tools.jackson.*`）或自动装配处出现传递冲突：第一步先以 `mvn clean test-compile` 暴露并解决，绝不带病往后堆代码；若 SpringDoc 3.2.1 不兼容则直接按规范移除，用 `backend/http/m0-health.http` 兜底。
  2. `M0.1` 涉及本机首次拉取 Maven 依赖与 `pgvector/pgvector:pg16` / `redis:7-alpine` 镜像，若网络慢需先核查本地缓存与镜像源。

## 验证方式
1. **依赖树与编译门禁**：`cd backend && mvn clean test-compile` 退出码 `0`；核查 `mvn dependency:tree` 确认无 `nacos` / `h2` 污染。
2. **自动化测试（ArchUnit + WebMVC + Testcontainers 真容器）**：`cd backend && mvn test` 全绿，覆盖：
   - `LayerArchitectureTest`：四层单向依赖、`domain` 零框架污染、禁用字段 `@Autowired`；
   - `ErrorHandlingAndTraceTest`：分别触发 4xx 业务异常与 5xx 系统异常，断言真实 HTTP 状态码、`ApiResponse` 四字段完整、`detailMessage` 绝不出现在响应 JSON 中、`X-Trace-Id` 透传一致；
   - `M01ContainersSmokeTest`：Testcontainers 拉起真实 `pgvector/pgvector:pg16` + `redis:7-alpine`，验证 Flyway `V1` 成功安装 `vector` / `pg_trgm` 扩展，且 `/api/v1/health` 返回 200。
3. **亲手打崩复盘项（验收时演示）**：
   - 故意停掉 Redis 容器再调 `/api/v1/health`，验证返回真实 503 + 安全 `userMessage`（无堆栈泄露）+ `traceId`；
   - 故意在 `domain` 放一个非法依赖验证 ArchUnit 当场报红（验完还原）。

## 关键文件与接力
- **关键文件**：`deploy/docker-compose.yml`、`backend/pom.xml`、`backend/src/main/resources/db/migration/V1__init_extensions.sql`、`backend/src/main/java/com/zxh/domain/common/*`、`backend/src/main/java/com/zxh/interfaces/common/*`、`backend/src/test/java/com/zxh/architecture/LayerArchitectureTest.java`。
- **已确认决策**：严格遵循 [`.trellis/spec/backend-standards.md`](../../../../.trellis/spec/backend-standards.md) 全部 6 项横切设计；`M0.1` 仅作极小可运行骨架与 BOM 验真，首次核心手写练习留至 `M0.3`（`AsyncJobMapper.xml`）。
- **下一步**：用户审阅确认本瘦身版 `M0.1` `plan.md` 后，执行 `node .trellis/bin/cli.js task start m0-backend-foundation` 开始实施。
