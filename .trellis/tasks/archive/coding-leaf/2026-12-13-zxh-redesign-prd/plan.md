# Plan: zxh-redesign-prd

## 目标与改动
将历史迁移的 `ZXH-Study` 设计文档（`docs/design/00~03`）按本次 5 轮过招对齐后的全部架构决策重写为 **v1.0 权威 PRD、领域模型与 PostgreSQL 逻辑建模基线**，并落盘后续开发的渐进式协作规范。本任务**只产出并校准权威设计文档，不编写业务代码**。

### 核心重构设计变化（相对历史 ZXH 基线）
```mermaid
flowchart LR
    D1["域1 知识体系 (5表)<br/>B-C两层瘦身 + C_Ext单层挂载<br/>统一非空 (target_node_type, target_node_id)"] --> D2["域2 材料与切片 (4表)<br/>三态分类门禁 + MaterialItem/MaterialChunk拆表<br/>pgvector(1024) + 全文 + 乱码拦截"]
    D2 --> D3["域3 证据与掌握 (4表)<br/>纯Append-Only冲正防分叉 + 悲观锁先锁后算<br/>归一化加权衰减 + 超时落Attempt.PENDING_REGRADE"]
    D3 --> D4["域4 推荐/练习/资源 (5表)<br/>补PracticeSession + PG双部分唯一索引<br/>资源一期收敛EXPLANATION_DOC原子翻转"]
    Infra["基础设施底座 (users + async_jobs)<br/>2C2G: PG16全栈 + Redis7(64MB) + StoragePort<br/>FOR UPDATE SKIP LOCKED 租约自愈"] -.-> D2
    Infra -.-> D3
    Infra -.-> D4
```

### 计划交付文档
1. **新建 `docs/design/00-总体PRD与技术架构基线.md`（v1.0）**（同时将旧版 `00-总体规划与架构基线(历史参考).md` 移入 `docs/design/archive/` 归档留存）：
   - 纯后端核心引擎重建定位（标准 RESTful API + OpenAPI 文档/极简演示台，解耦历史小程序契约）。
   - 2C2G 部署内存预算与技术栈定案：`Java 21 + Spring Boot 4.2.0 + Spring AI Alibaba 2.1.0.0（仅轻量 ChatClient/EmbeddingModel，禁用 Nacos 等重微服务组件）+ 原生 MyBatis 4.0+（手写核心 SQL 与自定义 pgvector TypeHandler，不使用框架黑盒 VectorStore）+ Flyway + PostgreSQL 16（pgvector / pg_trgm / 全文 / FOR UPDATE SKIP LOCKED）+ Redis 7（--maxmemory 64mb）+ Resilience4j + ArchUnit + Testcontainers + StoragePort（本地磁盘/云存储抽象）+ 统一 AI Port 与故障注入/零成本压测 Mock 开关`。
   - 纵向切片里程碑规划（M0 工程底座与 BOM/依赖实测 → M1 域 1+域 2 异步解析与检索 → M2 域 3 证据账本与异步批改 → M3 域 4 推荐与练习闭环 → M4 链路 07 资源多实例原子翻转 + 压测可观测收官）。
2. **重写 `docs/design/01-需求拆解与业务流程.md`（v1.0）**：
   - 更新为 B-C 两层流程；补齐扫描版 PDF 乱码/空文本前置拦截、异步解析租约自愈、客观题交卷秒判 + 主观题仅空白秒判其余异步 Rubric 批改、`PracticeSession` 全卷落定推进建议 `COMPLETED`、`EXPLANATION_DOC` 一期收敛流程。
3. **重写 `docs/design/02-领域建模与业务对象边界.md`（v1.0）**：
   - 固化 B-C 两层边界、`C_Ext` 单层挂载禁嵌套、下游 6 表统一非空 `(target_node_type, target_node_id)` + 软归档不物理删 + 应用层领域校验；固化四重对象解耦（`MaterialItem ≠ MaterialChunk ≠ Question ≠ LearningEvidence`）；固化归一化加权平均掌握度公式 `sum(w_i * score_i) / sum(w_i)` 与主客观绝对零污染铁律。
4. **重写 `docs/design/03-逻辑数据建模与约束设计.md`（v1.0）**：
   - 重构为 **18 张核心业务表 + `async_jobs` + `users`（共 20 张精炼表）**，显式锁定全部已敲定的 PostgreSQL 唯一索引、部分唯一索引、行锁/事务顺序与 2C2G 资源边界。
5. **落盘 `.trellis/spec/collaboration-and-coaching-guide.md`**：
   - 继承原 ZXH 的 6 条人机过招、高价值核心编码（10–30 行核心方法/SQL，不提前剧透伪代码）与答辩级 2–3 问验收规范。

## 不动区与风险
- **不动区**：
  - 不修改 `D:\code\Workspace\zhilian` 与 `D:\code\Workspace\Study\ZXH` 任何外部仓库文件。
  - 本任务不创建 Java 源码、`pom.xml` 或 Flyway SQL（留待下一任务 `M0` 落地，并在 `M0` 实测校验 `Spring Boot 4.2.0` + `Spring AI Alibaba 2.1.0.0` + `mybatis-spring-boot-starter 4.0+` 在 Maven Central 的真实精确坐标与兼容矩阵）。
  - 保留 `docs/design/八大基础流程.png`、`知识库核心设计.png` 与 `docs/赛题/content-3-1286-1.html` 作为原始灵感参考，不删除。
- **已知风险与提前登记**：
  - `Spring Boot 4.2.0` 与 `Spring AI Alibaba 2.1.0.0`、Resilience4j/ArchUnit/Testcontainers 的精确传递依赖兼容性需在下一任务 `M0` 建工程时以实际 `mvn test` 编译运行为准（若个别周边生态版本与 Boot 4.2 存在冲突，在 `M0` 阶段按实证决策处理）。

## 验证方式
1. 核对 4 份重写后的设计文档（`docs/design/00~03`）与 `.trellis/spec/collaboration-and-coaching-guide.md` 均已落盘且无历史遗留的 A 层（`StandardCourse`/`StandardNode`/`CourseNodeMapping`）、双可空外键（`course_node_id`/`ext_node_id`）、`LearnerPreference` 独立表、MySQL 8.0 或 Nacos 等已废止口径残留：
   - `rg -n "StandardCourse|StandardNode|CourseNodeMapping|parent_ext_node_id|LearnerPreference|MySQL" docs/design/00-总体PRD与技术架构基线.md docs/design/01-需求拆解与业务流程.md docs/design/02-领域建模与业务对象边界.md docs/design/03-逻辑数据建模与约束设计.md` 预期仅在“变更说明/对比”处出现或返回 0 命中。
2. 逐条对照本 `plan.md` 中的 11 条已锁定架构铁律做一致性核查清单校验，确保四份文档术语、表名、状态枚举、索引与公式 100% 一致无矛盾。

## 关键文件与接力
- **关键文件**：
  - `docs/design/00-总体PRD与技术架构基线.md`（新建）
  - `docs/design/01-需求拆解与业务流程.md`（重写 v1.0）
  - `docs/design/02-领域建模与业务对象边界.md`（重写 v1.0）
  - `docs/design/03-逻辑数据建模与约束设计.md`（重写 v1.0）
  - `.trellis/spec/collaboration-and-coaching-guide.md`（新建）
- **已确认决策（11 条锁定铁律）**：
  1. **定位与底座**：纯后端核心引擎重建；2C2G 部署：`PostgreSQL 16 (pgvector + 全文 + FOR UPDATE SKIP LOCKED)` + `Redis 7 (64MB)` + `StoragePort`（本地/云存储抽象）。
  2. **技术栈边界**：`Java 21 + Spring Boot 4.2.0 + Spring AI Alibaba 2.1.0.0（仅 ChatClient/EmbeddingModel，禁用 Nacos 等重组件）+ 原生 MyBatis 4.0+（手写核心 SQL + 自定义 pgvector TypeHandler，不用框架黑盒 VectorStore）+ Flyway + Resilience4j + ArchUnit + Testcontainers + 统一 AI Port 与故障注入 Mock 开关`。
  3. **域 1（5 表）**：B-C 两层瘦身（砍 A 层 3 表）；`C_Ext` 单层挂载禁嵌套（无 `parent_ext_node_id`）；下游统一非空 `(target_node_type, target_node_id)` + 软归档不物理删 + Java 领域层统一校验。
  4. **域 2（4 表）**：保留 `Material` 三态分类门禁；`MaterialItem` 与 `MaterialChunk` 严格拆表；纯 Java 文档解析（MD/TXT/PDFBox/POI-DOCX）+ 预留 `ParserPort`（一期不做图片 OCR/VLM）。
  5. **2C2G 解析防爆与防重**：单文件 `<= 10MB`、Worker 并发 `<= 2`、PDFBox 启临时文件缓冲、扫描 PDF 空文本/乱码前置拦截；上传防重用 PG `(enrollment_id, file_sha256)` 唯一索引兜底 + Redis `SET NX EX` 短时防连点（拒绝伪 Lua，仅多步原子操作用 Lua）。
  6. **异步任务机制**：PG 持久化 `async_jobs` 表（`FOR UPDATE SKIP LOCKED` + 租约超时自动回队自愈 + 状态机 CAS）。
  7. **域 3 表与并发铁律（4 表）**：`LearnerPreference` 合入 `student_enrollments.preference_jsonb`；`LearningEvidence` 纯 Append-Only + `target_evidence_id WHERE NOT NULL` 部分唯一索引防分叉；有效证据限定 `entry_type IN ('INITIAL','SUPERSEDE')` 且未被指向（排 `REVOKE` 墓碑），窗口最近 100 条；`MasteryState` 重算严格按「`INSERT ON CONFLICT DO NOTHING` → `SELECT FOR UPDATE` → 拿锁后再查证据重算并 `UPDATE`（递增 `state_version`）」。
  8. **评测与掌握度铁律**：客观题交卷秒判；主观题仅空白卷秒判 0 分，其余走 PG 异步队列调 LLM 按 Rubric 批改与多知识点归因；高可信证据充分度门禁（`>= 2` 条才触发 `WEAK`）；掌握度用**归一化加权平均** `sum(w_i * score_i) / sum(w_i)`（`w_i = 2^(-Δdays/30) * 置信权重 * 归因权重`，禁裸乘衰减）；LLM 超时落 `Attempt.PENDING_REGRADE`（绝不写伪 Assessment/Evidence，严禁学生自评污染客观账本）。
  9. **域 4（5 表）**：补齐 `PracticeSession`（活跃 `recommendation_id` 开卷幂等、`Attempt` 绑定 `(practice_session_id, source_question_id)` 唯一、全卷主观题落定后推进 `COMPLETED`）；PG 双部分唯一索引硬锁「推荐活跃去重」与「资源系列唯一 `LATEST_ACTIVE`」。
  10. **链路 07 收敛与原子翻转**：一期仅落地 `EXPLANATION_DOC` Markdown 讲解文档；同系列版本发布在同事务内严格「先旧版降级 `HISTORICAL` → 再新版升级 `LATEST_ACTIVE`（或单条 `CASE WHEN` 原子翻转）」。
  11. **协作规范**：延续 ZXH 渐进式过招、高价值核心编码训练与答辩级验收机制。
- **下一步**：用户审阅并确认本 `plan.md` 后，执行 `node .trellis/bin/cli.js task start zxh-redesign-prd` 正式落盘全部 v1.0 重设计文档。
