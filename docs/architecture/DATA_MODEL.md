# 数据模型与一致性

[架构总览](ARCHITECTURE.md) · [Agent 工作流](AGENT_WORKFLOW.md)

## 1. 存储边界与实体

PostgreSQL 是业务事实源。MinIO 保存不可覆盖的原始对象，数据库存版本、哈希、解析定位和索引。全部业务时刻用 `timestamptz` 存储，区间统一为左闭右开 `[from,to)`，空上界表示未指定结束。只输入日期时，按团队业务时区 `Asia/Shanghai` 的当日零点换算。运行时间从可注入的 `Clock` 取得。

```mermaid
erDiagram
    APP_USER ||--o{ PROJECT_MEMBER : joins
    KNOWLEDGE_SPACE ||--o{ PROJECT_MEMBER : grants
    KNOWLEDGE_SPACE ||--o{ DOCUMENT : owns
    KNOWLEDGE_SPACE ||--o{ RULE_DEFINITION : owns
    DOCUMENT ||--o{ DOCUMENT_VERSION : versions
    DOCUMENT_VERSION ||--o{ CHUNK : splits
    DOCUMENT_VERSION ||--o{ DOCUMENT_RELEASE : publishes
    RULE_DEFINITION ||--o{ RULE_VERSION : versions
    RULE_VERSION ||--o{ RULE_EVIDENCE : cites
    CHUNK ||--o{ RULE_EVIDENCE : anchors
    RULE_VERSION ||--o{ RULE_RELEASE : publishes
    CONVERSATION ||--o{ AGENT_TASK : groups
    AGENT_TASK ||--o{ AGENT_CHECKPOINT : snapshots
    AGENT_TASK ||--o{ AGENT_EVENT : emits
    AGENT_TASK ||--o{ WAIT_REQUEST : pauses
    WAIT_REQUEST ||--o{ WAIT_DECISION : receives
    AGENT_TASK ||--o{ TASK_EVIDENCE : records
    CHUNK ||--o{ TASK_EVIDENCE : anchors
    AGENT_TASK ||--o| ANSWER : completes
    ANSWER ||--o{ FEEDBACK : receives
```

逻辑表名用于指导迁移。主键默认 UUID，发布修订和任务内事件序号使用 bigint。V1–V4 已落地知识、权限和发布模型，V5 持久化问答任务和节点事件，V6 增加业务检查点、待办和输入回执，V7 增加来源元数据、反馈及回归作业。每条规则版本用组合外键绑定一个同空间、同文档版本的主证据片段。

| 表 | 关键字段和约束 |
| --- | --- |
| `app_user`、`knowledge_space`、`project_member` | MVP 单团队。启用的 `app_user` 可读唯一 GLOBAL 空间。PROJECT 空间带唯一项目键。成员主键为 `(space_id,user_id)`，带角色、启用状态。项目角色 `VIEWER / EDITOR / OWNER`，团队角色 `KNOWLEDGE_ADMIN` 负责 GLOBAL 发布。 |
| `document`、`document_version` | 文档属于一个不可变空间。版本带 `version_no`、`sha256`、`object_key`、`mime_type`、`title`、`created_at`、`updated_at`、`source_type`、`authority`、`ingest_status`、`review_status`、拟生效窗口和前序版本 ID。版本号按文档唯一，去重在同文档内容修订内完成。原文键只由服务分配。 |
| `chunk` | `id`、`version_id`、`space_id`、`ordinal`、`content`、`embedding_model_key`、`embedding vector(1024)`、`search_vector tsvector`。定位使用独立的页码、章节、行范围及段落序号列。逻辑索引输出由 join 提供文档、项目、作用域、来源、状态、有效时间及权威等级。 |
| `rule_definition`、`rule_version` | 唯一 `(space_id,rule_key)`。Phase 2 保存数值、单位、审批状态、原文片段和 GLOBAL 回退授权。生效窗口由 `rule_release` 管理。API 返回结构化数值，例如 `{"amount":7,"unit":"DAY"}`。 |
| `rule_evidence` | 规则版本关联原始片段及具体定位。发布至少需要一个同空间主来源，且规则适用窗须有主来源正式版本完整覆盖。项目规则可辅助引用 GLOBAL 来源，禁止跨项目绑定主来源。 |
| `knowledge_head`、`knowledge_publication` | 单行版本指针及不可变发布记录。记录 `revision`、审批人、来源决策、原因、触及范围和变更前修订。 |
| `document_release`、`rule_release` | 每行包含逻辑对象、精确内容版本、`effective_range tstzrange`、`introduced_revision`、`retired_revision`、可选替代关系。内容版本不变，发布记录保留历史可见性。 |
| `agent_task`、`agent_event` | Phase 3 保存提问人、原问题、项目、查询时间、发布修订及结果状态。事件按任务内序号追加。终态和最后一个事件在同一 SQL 语句中提交。读取事件要求提问人身份及对应项目的当前权限。 |
| `agent_task.checkpoint`、`agent_followup`、`agent_input_receipt` | Phase 4 保存已确认字段、争议证据 ID、状态版本和待办。输入回执按任务、操作者和幂等键唯一，记录决定及理由。恢复时锁定任务行并核验版本。 |
| `knowledge_feedback` | V7 记录已完成回答的状态版本、原提问人、项目、类别与可选证据 ID。关联发布修订后可追查处理它的更正。 |
| `regression_case`、`regression_job` | V7 保存用例问题、对应来源版本的期望，以及发布修订固定的前后作业。未登记新版期望时沿用之前的预期值，检查新版来源和规则值。记录实际状态、引用版本、可选规则值和模型标识。 |

文件版本、片段、规则版本和发布片段之间使用带空间的组合外键或同事务约束，禁止误关联其他空间。落地时优先用组合外键，发布服务验证跨表条件，例如主来源时间窗的完整覆盖。

## 2. 发布、时态与查询语义

| 条件 | 对外状态 / 处理 |
| --- | --- |
| 内容仅编辑 | `DRAFT`。解析状态独立为 `UPLOADED / PROCESSING / READY / FAILED`。 |
| 已提交审阅，或已批准但生效时间未到 | `PENDING`。以 `review_status` 和 `releasePhase` 区分待审、批准未发布、已发布待生效。待审提议信息进冲突调查，已批准未来规则进未来提示。 |
| 已审批发布且覆盖当前业务时刻 | `ACTIVE`。只有这类证据可直接支持当前正式结论。 |
| 当前已由同一逻辑对象的后继版本取代 | `SUPERSEDED`。历史问题仍可命中其当时有效的发布区间。 |
| 归档或有效窗已结束且未被替代 | `ARCHIVED`，额外保留归档/自然到期原因。显式历史问题可查授权历史。 |

`review_status` 独立记录 `DRAFT / PENDING / APPROVED / REJECTED`；驳回候选保留审阅记录，知识投影为 `ARCHIVED` 并从冲突候选中移除。知识状态由版本、审批、发布区间和时钟投影，正式检索直接匹配时间线。返回 Evidence 时同时保存当时使用的有效窗、匹配角色和发布修订。创建、编辑、审批、发布和业务生效各有时刻。

对修订 `r`、业务时刻 `t`，正式发布行必须满足以下条件，并同时通过用户及空间权限过滤。

```sql
introduced_revision <= :revision
AND (retired_revision IS NULL OR retired_revision > :revision)
AND effective_range @> CAST(:as_of AS timestamptz)
```

发布者提交预期修订。事务锁定 `knowledge_head`，复核审批状态、索引完整性、主来源与权限，分配新修订，退休受影响的旧发布行，保留变更窗口之外的有效片段。替换或归档规则主来源时，同事务收缩引用它的规则时间线。旧内容、历史发布快照及证据锚点保留。启用 `btree_gist`，用同一逻辑对象 ID 与时间段的 `EXCLUDE USING gist (... WITH =, effective_range WITH &&) WHERE (retired_revision IS NULL)` 防止当前修订时间线重叠。回退选择旧内容、指定新适用窗并形成新修订。Phase 5 在发布事务中接入回归作业。

示例中，R1 的 A 退款 7 天在 `[11-01,+∞)`。R2 于 11-28 批准发布 14 天在 `[12-01,+∞)`。R2 时间线包含 7 天的 `[11-01,12-01)` 和 14 天的 `[12-01,+∞)`。R1 仍可复放。按 R2 查询 11-30，可回答 7 天并带 12-01 的批准未来提示，12-01 零点开始回答 14 天。查询时钟直接决定生效版本。

常规问答固定本次执行段的 `revision + asOf`。恢复后的当前问题取新的时刻和修订，显式历史查询保留用户指定的 `asOf` 并重读当前发布修订。回归模式由可信内部入口冻结两者；候选冲突样例使用与数据集版本绑定的隔离夹具固定待审状态。任何模式均以当前身份校验访问。

## 3. 检索与证据

- 每个 SQL 检索入口接收服务端解析的主体和范围，以启用成员关系与 `space_id` 过滤。在正式通道加入发布窗谓词，再做 FTS 或向量评分。会话、任务或证据历史也校验最新授权。
- 普通读者的冲突候选只取与当前规则键直接相关、已完成索引且标为团队可读提案的 `PENDING` 资料。审阅版、草稿和敏感讨论默认只给有权审核的人。用户回复使用通用冲突说明，审核任务仅向有权限的负责人呈现材料。
- `authority` 按类型赋值并由审核人复核，起步设为 `OFFICIAL_POLICY / APPROVED_REFERENCE / MEETING_NOTE / CHAT_LOG`。正式规则主来源使用 `OFFICIAL_POLICY`。等级帮助选择同用途、同范围的证据，候选的生效资格仍由审批与发布区间决定。
- 规则发布查询独立于向量。绑定允许 GLOBAL 默认值的规则，只有找不到适用项目规则时才回退，并标明级别。明确比较两个项目时，各项目独立计算证据和结论。
- 片段、来源与引文使用关联版本服务端解析。PDF 用实页码，Word 用标题和段落，Markdown/TXT 用标题和行号。无可靠页码时字段为 null，前端显示真实定位。来源地址由服务端返回内部受控链接。
- 索引为成员 `(user_id,space_id)`、版本 `(space_id,document_id,version_no)`、规则键 `(space_id,rule_key)`、发布区间 GiST、FTS GIN、Chunk 版本与模型键 B-tree。MVP 在过滤后精确向量排序。向量规模扩大后用 EXPLAIN、授权过滤后的召回率测试评估 HNSW。

每条 Evidence 带 `evidenceId, projectId, documentId, versionId, content, source, pageNumber, status, authority, effectiveFrom, effectiveTo`，并补充 `spaceId, chunkId, section, anchor, lane, ruleVersionId?, releaseId?, publicationRevision`。证据可能仅用于展示未来安排或审核冲突，正式结论的引用验证据此区分。

## 4. 执行状态、反馈与评测

| 表 | 关键字段和约束 |
| --- | --- |
| `conversation`、`agent_task` | 对话归用户。任务含原始问题、当前状态、显式槽位及 JSONB 状态投影、`state_version`、`wait_generation`、`lease_token`、`lease_until`、`graph_version`。创建去重按用户、操作和幂等键。 |
| `agent_checkpoint` | 按 `(task_id,state_version)` 记录最近已提交的业务恢复点，包含 `next_step`、`graph_version`、序列化版本、输入引用和证据 ID。当前任务指针和检查点原子更新。原生 Graph saver 使用独立表和执行段线程。 |
| `agent_event` | `event_id`、`task_id`、`seq`、`event_type`、`payload jsonb`、`created_at`。唯一 `(task_id,seq)`，每任务递增追加，SSE 以此排序重放。事件面向用户的负载采用字段白名单。 |
| `wait_request`、`wait_decision` | `wait_request` 唯一 `(task_id,wait_generation)`。分澄清、正式冲突确认和资料补充。记录负责人、期限、冲突签名、预期修订及证据引用。决定记录追加，原始任务发起者或当前有权负责人操作，重复键走相同结果。 |
| `task_evidence`、`answer` | 保存获准使用过的证据 ID、锚点、用途、版本和查询坐标。每任务最多一个最终答案，记录声明与引用对应、已知/未知状态及答案生成配置。原文通过版本读取，日志只存受控引用。 |
| `feedback` | 指向 `task_id`、`answer_id` 和可选 `evidence_id`。应用校验引用来自该答案，记录反馈类型、处理状态与关联发布修订。 |
| `async_job` | 类型、业务去重键、引用、`due_at`、尝试次数、执行租约和状态。索引 `(status,due_at)`。执行租约过期可重新领取，写回须核对 fencing token，失败及重试留轨迹。 |
| `eval_dataset`、`eval_case`、`eval_run`、`eval_result` | 不可变数据集版本、期望动作与可引用版本、三组结果和评分依据。一次 Run 固定模型、配置、样例修订、业务时间和执行模式。重复回归使用稳定作业键。 |

涉及外部资源的写入不可与 PostgreSQL 共享事务。上传先登记不可见对象和作业，用预分配键与内容哈希重试；对象已写而状态未提交可重查，长期孤儿再清理。发布只读取 READY 版本。写入序列化依赖同事务行锁/版本比较，外部模型调用在事务外，结果按租约令牌提交，允许失败重放但只提交一次业务结果。回归作业与发布原子入队，评测结果独立写入。
