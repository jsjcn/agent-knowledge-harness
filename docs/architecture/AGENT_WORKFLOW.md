# Agent 工作流与恢复

[架构总览](ARCHITECTURE.md) · [数据模型](DATA_MODEL.md) · [复测说明](../SUBMISSION.md)

同一会话中的多轮问答、话题继承与权限边界见 [多轮对话与会话记忆](MULTI_TURN_CONVERSATIONS.md)。

## 当前问答路径

下图对应应用中的 StateGraph 条件边。问题、认证主体、业务查询时点、发布修订和证据 ID 在节点之间显式传递。

```mermaid
flowchart TD
    Entry[接收问题并持久化任务] --> Plan[解析意图、核对项目和时间]
    Plan -->|纯问候| Complete[提交结果与事件]
    Plan -->|范围不确定| Clarify[等待提问人补充]
    Plan -->|单项目或共享| Retrieve[授权后的规则库或混合检索]
    Plan -->|确认比较多个项目| Compare[同一快照下分别执行项目分支]
    Compare --> Complete
    Retrieve --> Assess[判断证据覆盖、适用条件和冲突]
    Assess -->|缺证据| Expand[最多两轮扩展查询]
    Expand --> Retrieve
    Assess -->|需要人工决策| Review[等待项目负责人确认]
    Assess -->|有据| Present[归纳结论并复核逐条引用]
    Present --> Complete
    Clarify -->|有效回复| Resume[从业务检查点恢复原任务]
    Review -->|确认、驳回或要求补充| Resume
    Resume --> Plan
    Entry -. 执行租约过期 .-> Resume
```

普通问题按授权范围执行 PostgreSQL 全文与 pgvector 检索，再按片段 ID 融合排名。向量服务异常时，使用相同权限和快照下的关键词候选继续问答，运行记录标明关键词降级。正式规则用登记表的有效版本和来源给值。正式值与同一时点的实际观测发生冲突时，系统保存候选证据并交给负责人，待审批动作决定是否需要发布。

## 请求计划和受控工具

| 输入 | 服务端约束和执行 |
| --- | --- |
| 项目范围 | API 明确选择优先。自然提问可使用已授权项目登记的别名、编号及编号前缀，也可由模型建议并核对题面里的项目名称。编号在多个项目中匹配且范围未确定时，继续追问。角色、项目范围和发布状态在 SQL 中约束。 |
| 比较 | 最多三个明确项目。每个分支有独立的查询词和授权范围，共用发布修订及业务时点。指定团队共享时，各分支只读共享资料。全部项目仍可见才提交及重放结果。比较分支为只读取证，单项目问题可进入确认或反馈。 |
| 时间 | 显式 asOf 优先。完整自然日期和含时区时间戳由应用解析，日期按团队时区零点。业务事件时间用于理解问法，知识有效期用于限制检索。澄清和普通确认沿用原任务的发布时间线与业务时点。负责人在确认流程中明确发布新版时，任务进入该次发布修订。恢复、取证和读历史答复都按当前身份检查权限。 |
| 规则候选 | 按项目、时点和发布修订列出可用的正式规则候选。模型返回候选序号，后端查登记键和实际生效版本。规则库未匹配时可引用正式参考文档说明已知口径。 |
| 语义工具 | 模型输出意图、检索改写、证据编号和结构化陈述。StateGraph 显式调用 Java 工具，包含混合检索、登记规则、证据复核和人工确认。 |

配置过的编号查询要求结果中有该编号对应的项目证据。一般制度和操作手册可以解释时限，具体事件仍需相应记录。对同一生效时间的并列正式口径，系统会额外比较候选的适用条件与冲突。用时题可从同一已引用记录版本提取两个原文时刻，校验后由 Java 算出间隔，并引用计算依据。

回答模型接收原问题、用户补充、项目范围、查询时点和筛选后的证据。模型先给结论，再补充必要条件。程序核对引用、权限、有效版本和可比对的数字，另一次模型调用核对陈述是否被引用支持、是否漏掉可回答的要点。未通过核验时重写一次。两次仍无法核验时，正文提示暂时无法生成回答，相关原文可在引用面板查看。登记规则和时长计算仍可直接使用核实过的结构化值。

## 任务恢复与运行记录

新问题进入 Graph 前提交原问题、调用者、授权范围、发布修订和最小检查点。同步 API 和 SSE 使用当前进程执行。WAITING 状态会事务提交待办、答复、状态版本和执行事件，然后让出线程。用户输入或负责人决定使用预期状态版本与幂等键，保存回执后进入下一执行段。

运行段的租约随已提交节点事件续期。调度器用 PostgreSQL 行锁和 SKIP LOCKED 领取过期段，递增状态版本，再从业务检查点重跑该段。旧执行者的事件、落库和终态提交必须匹配当前状态版本。审核发布和输入回执在同一交易内提交，运行段重跑沿用已提交决定。单段最多三次执行，耗尽会记录 RECOVERY_EXHAUSTED。恢复是业务段级，单个进行中的 LLM 请求可能重做。

SSE 只发送已提交步骤及最终回答。步骤事件用持久化序号作为 SSE ID，轮询仅查询更大的序号。断开后可用任务 ID 读取任务，并通过事件接口的 after 参数补拉缺少的步骤。执行记录包含节点、分支结果、顺序与耗时。按任务查看比较结果时，会重新校验所有项目权限及引用。

## 文件位置与验证

- Graph 节点与执行入口见 [AgentWorkflow.java](../../agent-runtime/src/main/java/cn/knowledgeharness/runtime/AgentWorkflow.java)。请求与候选校验见 [QuestionPlanner.java](../../agent-runtime/src/main/java/cn/knowledgeharness/runtime/QuestionPlanner.java)。
- 模型的结构化契约和关键 Prompt 见 [ChatConfiguration.java](../../agent-infrastructure/src/main/java/cn/knowledgeharness/infrastructure/indexing/ChatConfiguration.java)。业务快照、执行租约、待办和状态版本见 [JdbcAgentRunLog.java](../../agent-infrastructure/src/main/java/cn/knowledgeharness/infrastructure/knowledge/JdbcAgentRunLog.java)。
- Growth 交互、跨语言资料和权限复测使用 [自然问法脚本](../../scripts/verify_harness_planning.py)、[历史交互记录](../evaluation/runs/interaction-final.json) 和 [跨领域测试](../../scripts/verify_portability.py)。
