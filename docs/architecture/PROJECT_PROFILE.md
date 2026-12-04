# 项目说明与简历素材

## 30 秒介绍

“我做了一个给多项目团队用的知识问答系统。值班员问一笔告警用了多久，系统从签收记录里找出起止时间，算出 11 分钟；问几分钟必须通知主管，就去找当时生效的批准件。两份批准件写的不一样时，系统把两个数字和原文交给负责人。负责人改完规则，还能重跑同一个问题，看员工现在会得到什么答案。” [告警实测](../evaluation/runs/chengzhou-deployed-duration.json) · [宁波批准件实测](../evaluation/runs/chengzhou-conflict-presentation.json)

```mermaid
flowchart LR
    U[问题与项目范围] --> R[授权检索与证据判断]
    R --> A[有据回答与执行事件]
    R --> H[澄清或负责人确认]
    H --> R
    A --> P[反馈与知识发布]
    P --> E[发布前后回归]
```

部署是一个 Spring Boot 应用。Maven 模块按业务职责组织。知识层处理接入、审阅、权限和版本，运行时处理 Graph 和任务恢复，评测沿用正式问答入口。项目键、说明、知识来源、发布窗口和测试用例属于业务数据。

## 三分钟演示

在已导入澄舟样例的工作台，用有云栈项目阅读权限的账号演示前两项。第三项使用单独的“RAG 知识同步演练”项目。

| 操作 | 让面试官看什么 |
| --- | --- |
| 问“冷库报警 HBR-6244 是谁签收的？”，接着问“那用了多久？” | 第二轮自己带上告警编号。打开原文核对 09:12 和 09:23。11 分钟由 Java 计算。再开一个新会话只问“那用了多久？”，系统会询问上下文。[多轮记录](../evaluation/runs/multiturn-v1.json) |
| 选云栈，问“宁波 NB-01 温度预警后没人签收，几分钟发短信给主管？”；复现留档结果时把查询时点设为 2026-11-29 18:00（北京时间）。 | 查 5 分钟和 8 分钟分别来自哪份批准件。用负责人账号打开待办。负责人处理本次咨询和发布全项目规则是两项操作。[本次真实模型运行记录](../evaluation/runs/policy-review-demo.json) |
| 展示北仓回执保留时长的前后两次回答，点开引用版本 | 同一份源文件从 32 分钟改为 47 分钟后，后台更新索引。按旧时点查询仍得到 32 分钟。试点可把同一套流程用于客服话术、优惠门槛或审批时限。[同步和回归记录](../evaluation/runs/knowledge-sync-v1.json) |

## 企业团队能复用什么

| 真实工作里的难题 | 这个项目的设计 |
| --- | --- |
| 运营需要区分“规定怎么做”和“那一次实际怎么做”。 | 前者找批准件和生效时间，后者找同编号业务记录。跨项目用语重复时，先限权限和范围再检索，答案能回到对应版本原文。 |
| 新旧文件同时生效，值班员不能靠猜选择。 | 对检索到的本项目正式资料，按同一查询时点检查。核验明确相容就继续答，确认冲突就并列原文，核验超时或输出无效就给负责人待办。三种情况可从测试复现。[工作流回归测试](../../agent-app/src/test/java/cn/knowledgeharness/AgentWorkflowTest.java) |
| 产品经常改规则，旧答案曾经正确，今天可能已过期。 | 同时记录“业务哪天生效”和“系统当时发布到哪一版”。发布和回归作业在同一事务提交，能拿同一个问题比较前后答案。换团队先换资料、角色、规则和验收题。[反馈到回归的记录](../evaluation/runs/feedback-regression-final.json) |

这里的大型互联网团队是目标应用场景。公司 SSO、企业文档逐份撤权和云上自动断线续读列入试点设计。现有验证来自本地原型、公开语料及虚构公司资料。[企业试点架构与验收条件](ENTERPRISE_HARNESS.md)

## 技术选型与开源参考

| 技术或项目 | 本项目中的落点 |
| --- | --- |
| Java 21、Spring Boot、Spring AI Alibaba Graph | 已集成 `StateGraph`、条件路由和可替换模型接口。业务检查点和确认状态写入 PostgreSQL，SSE 展示已提交事件。 [Spring AI Alibaba](https://github.com/alibaba/spring-ai-alibaba) |
| PostgreSQL、pgvector、FTS | 已实现先按项目权限和知识版本约束候选，再使用向量和全文检索，最后按 RRF 融合。用向量覆盖改写，用全文检索保留字段名、产品名和精确术语。 [pgvector](https://github.com/pgvector/pgvector) |
| LangGraph | 参考持久化、线程和人工中断的设计。这里以任务 ID、状态版本和输入回执恢复同一任务。 [LangGraph 持久化](https://docs.langchain.com/oss/python/langgraph/persistence) · [中断](https://docs.langchain.com/oss/python/langgraph/interrupts) |
| LlamaIndex | 参考接入、元数据、分片和嵌入的管线。实际解析使用 Apache Tika、PDFBox 和 POI，原文件用 MinIO 存储。 [LlamaIndex Ingestion Pipeline](https://developers.llamaindex.ai/python/framework/module_guides/loading/ingestion_pipeline/) |
| Langfuse | 参考数据集与实验留痕的组织方式。当前可观测性由数据库执行事件、各节点耗时和 SSE 提供，评测报告保存修订、用例和逐例输出。 [Langfuse Experiments](https://langfuse.com/docs/evaluation/experiments/datasets) |

## 简历可用表达

**多项目知识问答 Agent Harness｜Java 21 / Spring AI Alibaba Graph / PostgreSQL + pgvector / Vue 3**

- 实现面向多项目团队的知识问答系统，结合项目权限、规则生效时间、全文和向量检索，支持多轮追问、原文引用及按单据编号核对实际记录。
- 设计正式规则核对流程，为同时适用的冲突文件和核验失败的问题生成负责人待办；将处理结果、知识版本与发布回归关联，支持历史答案追溯。
- 搭建直接问模型、单次 RAG、完整 Harness 三组对照。在 Growth 固定 14 题上分别答对 2、10、14 题；另用澄舟 82 轮独立场景定位跨文档取证和引用错误。[Growth 对照](../evaluation/runs/harness-after-planning-r114.json) · [澄舟整套复测](../evaluation/CHENGZHOU-RAG-RETEST.md)

最能讲清工程价值的一个设计是把**知识发布时间**和**业务生效时间**分开。例如同一提问在历史时点应引用旧条款，反馈处理后可对比新旧发布修订，且每条结果都能打开当时使用的原文件。另一个设计是用数据库保证项目权限和正式规则，由模型做意图、取证和有据表述的判断。

面试官若问目前最难的问题，可以直接举青禾结算批次。系统能找到队列和邮件，但提交时间、审批规则、工作日日历需要同时齐全才能算出批次。澄舟最近一次全套复测中，82 轮有 55 轮状态符合预期，11 轮的状态、事实和引用同时符合。这组数据能说明为什么下一步要补跨文档取证。简历按本人实际分工选用以上条目。[评测原始数据](../evaluation/runs/chengzhou-rag-final/score.json) · [参赛贡献说明](../SUBMISSION.md#ai-辅助与本人贡献)
