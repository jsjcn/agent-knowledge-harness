# Knowledge Agent Harness 技术架构

系统服务于多项目团队的知识问答、规则确认和知识更新。以 Java 21、Spring Boot 和 Spring AI Alibaba StateGraph 作为应用及编排基础。PostgreSQL 管理授权、业务有效期、任务状态与事件，pgvector 与全文检索共用已授权知识范围，MinIO 保留原件，Vue 通过 REST 和 SSE 提供工作台。

跨项目资料实测后的检索与编排改进见 [多项目知识问答改进方案](RAG_HARNESS_DESIGN.md)。

从当前实现走向企业内多项目试点的部署框图、浏览器断线恢复、文档权限同步、质量基线和分阶段验收见 [团队版整体架构](ENTERPRISE_HARNESS.md)。

## 1. 部署

```mermaid
flowchart LR
    WEB[Vue 工作台] --> API[Spring Boot 单应用]
    API --> RUN[问答 Harness]
    API --> GOV[知识治理]
    GOV --> EVAL[发布回归]
    RUN --> PG[(PostgreSQL / pgvector)]
    GOV --> PG
    GOV --> S3[(MinIO 原件)]
    EVAL --> RUN
    RUN --> AI[Spring AI Chat / Embedding]
    GOV --> AI
```

应用进程内运行索引、接入、回归和过期执行回收。用户问答的 SSE 使用有界线程池。模型请求和文件解析在数据库事务之外运行，正式发布、回归入队及待办状态在 PostgreSQL 提交。Redis 可选。

## 2. 模块和责任

| 模块 | 实际工作 |
| --- | --- |
| agent-app | 认证、REST、SSE、配置、评测与业务入口装配。 |
| agent-runtime | 请求计划、Graph 条件边、受控工具调用、证据选择和校验、人工交互及任务恢复。 |
| agent-knowledge | 文档接入、来源归属、预处理和索引协作，定义知识与文件存储契约。 |
| agent-retrieval | 授权快照、关键词与向量检索、排名融合、正式规则读取及证据复核。 |
| agent-task、agent-evaluation | 用户反馈与发布回归。登记期望状态、来源版本、数值或自然语言事实。 |
| agent-infrastructure | JDBC、Flyway、S3、文件解析和 Spring AI 适配。 |

模型通过 AnswerModel 端口提出结构化建议。Runtime 控制执行状态，通过 KnowledgeSearch、AgentRunLog 与 AgentCheckpoints 调用领域能力。Controller 取得认证身份，工具在应用及 SQL 边界复核授权和版本。业务层不依赖 Vue、OpenAI 兼容传输或 JDBC 实现。

## 3. 真实问答入口

| 接口 | 责任 |
| --- | --- |
| POST /api/agent/ask、POST /api/agent/ask/stream | 发起问题。可选传入已知项目、有效时间或登记规则键。SSE 先报告任务 ID。 |
| GET /api/agent/tasks/{taskId}、GET /api/agent/tasks/{taskId}/events | 按当前授权读取任务和已提交事件，校验项目及引用。 |
| POST /api/agent/tasks/{taskId}/clarify、…/decision | 原提问人补充信息，或项目负责人决定采用依据、驳回、请求补充。 |
| POST /api/intakes、POST /api/documents | 资料接入和版本草稿。待归属文件先保存私有原件并给出建议，再由授权人员确认投放范围。 |
| POST /api/agent/tasks/{taskId}/feedback、GET /api/evaluation/regressions | 关联单项目回答、证据和反馈，查看发布触发的回归结果。 |

## 4. 取证和时态

请求计划给出意图、可信项目范围、时点和规则候选。授权后的关键词与向量候选用 RRF 合并，正式规则从独立登记表读取。应用区分知识发布修订、业务有效期和来源中记录的事件日期。每个产出陈述保留实际证据 ID；引用回看仍需当前权限。 [问答图与工具契约](AGENT_WORKFLOW.md#当前问答路径)

## 5. 接入、版本和反馈

待归属文件按可信账号与来源映射、正文线索提出建议。确认进入项目或共享草稿。审批发布更新有效区间，在同一事务写入受影响的回归作业。回退通过重新发布历史已批准版本，保留旧修订及证据。资料 OCR、Markdown、原件锚点与校对规则见 [知识治理](../knowledge-control-plane.md#资料接入与治理)。

## 6. 验收与测试

项目包含 Growth 官方语料、三组对照历史报告、运行轨迹、跨领域验证和自然语言回归。自动回归在固定知识修订和业务时点调用同一个 Graph。发布后的回归可检查陈述是否覆盖预登记事实，并同时保留确定性状态、引用版本与数值断言。 [参赛交付与复现](../SUBMISSION.md) · [历史对照](../evaluation/FINAL-ACCEPTANCE.md)

## 7. 从原型到团队工具

| 阶段 | 目标与责任 |
| --- | --- |
| 比赛原型 | 维护者保存真实闭环及复测记录，核对出处、授权和有效期。 |
| 团队试点 | 项目负责人维护规则和确认队列，知识管理员维护共享资料与反馈，平台主管接入 SSO、来源同步并演练数据库与对象存储联合恢复。 |
| 扩大使用 | 先测过滤后检索召回与并发容量，再决定近似索引和独立执行 worker。以过期或待审积压、越权阻断、引用失效、P95、模型用量和回归失败为巡检信号。 |

试点优先完成来源 ACL 与增量同步、过期巡检、单任务调用预算和模型用量观测。工程演进按业务故障数据决定。 [技术栈](TECH_STACK.md) · [架构决策](DECISIONS.md)
