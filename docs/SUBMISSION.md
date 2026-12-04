# 多项目团队知识问答 Agent Harness

本项目围绕多项目知识接入、问答取证和规则变更，验证从资料归属到发布回归的业务闭环。面向成员的问题保留项目、业务时点和引用版本，面向负责人提供冲突确认、反馈处理和新规则发布。

## 方案和工程职责

| 模块 | 业务保证 |
| --- | --- |
| 知识治理 | 原件私有存储。接入时按来源映射或内容建议归属，经人工确认进入项目或共享草稿。审核后按业务窗口发布，可查历史和重新发布旧版。 |
| Agent Harness | 模型读自然语言并提议项目、时间和工具。应用核验候选、状态和权限。Graph 执行澄清、规则查询、混合检索、有限补检及人工确认。 |
| 执行状态与事件 | PostgreSQL 保存任务、业务检查点、输入回执、事件和执行租约。进程退出后调度器接管过期执行段；放行仍受任务版本和当前权限约束。 |
| 回答和回归 | 每条最终陈述保存所用证据 ID。发布在同一事务入队针对受影响版本的用例，检查回答状态、引用版本、规则数值与可选的必需事实。 |

依赖组合为 Java 21、Spring Boot、Spring AI Alibaba Graph、PostgreSQL/pgvector、MinIO 和 Vue。当前发布及恢复使用单应用和 PostgreSQL，不要求额外编排服务。 [架构图与模块职责](architecture/ARCHITECTURE.md) · [当前 Graph 与恢复契约](architecture/AGENT_WORKFLOW.md) · [技术与引用来源](architecture/TECH_STACK.md)

## Prompt、配置与公开样例

- 请求计划输出意图、已在题面出现的项目、时间用途和必要的分支问题。规则选择仅可引用工具返回的候选序号。回答组织和语义复核以有权限的候选原文为输入。 [Prompt 与 Spring AI 适配器](../agent-infrastructure/src/main/java/cn/knowledgeharness/infrastructure/indexing/ChatConfiguration.java)
- 演示配置包含聊天模型、1024 维向量模型、连接超时和本机演示账号配置。样例模型为 qwen2.5vl:7b 与 bge-m3。部署者按自己的模型地址配置，凭证保存在本机环境中。 [启动、配置和测试](../README.md)
- 主测试使用 Wikimedia Growth 团队的官方项目页、帮助、周报和公开工单。另用 Kubernetes Deployment、Argo CD 与 OpenGitOps 官方资料验证更换项目名和业务背景后的运行。组员权限、测试发布时刻和结构化规则值是隔离环境设置。 [Growth 资料](../data/public-knowledge-corpus.json) · [平台交付资料](../data/portability-platform-gitops.json) · [接入与预处理](knowledge-control-plane.md)

## 可回放的演示

1. 用负责人账号提问「对比添加链接和添加图片两个项目，每项任务各会给出多少条建议？」。观察各项目分支、实际引用和权限约束。
2. 直接提问「2022-01-28T08:21:06Z 时，在 T300336 报告的添加图片桌面网页实验中，该账号点击任务应显示移动端限制弹窗吗？」。进入同一任务的负责人待办，从正式记录与实际观测处理冲突。
3. 回放知识过期反馈、送审、发布与回归。历史时点读旧版，生效边界后读新版本，打开两次答案各自的来源。 [实际更新闭环记录](evaluation/runs/feedback-regression-final.json)

## 运行与测评证据

| 验证 | 实际运行记录 |
| --- | --- |
| 优化前后与基线 | 在固定知识修订上实际调用直接模型、单次混合检索和完整 Harness。保留用例分母、逐例回答、引用、事件和延迟。 [历史验收报告](evaluation/FINAL-ACCEPTANCE.md) |
| 自然语言与恢复 | 覆盖点名项目、范围不明、两项目取证、越权、历史规则冲突、同任务确认恢复、业务事件日期、进程强制退出接管和发布事实回归。恢复测试启动了真实任务，强制停止隔离容器，并仅缩短该任务的测试租约。 [运行记录](evaluation/runs/harness-request-planning.json) |
| 另一套公开语料 | 五个回答场景、同任务澄清、两个方向的跨项目问答与原件访问阻断。 [第二语料复测](evaluation/runs/harness-portability-retest.json) |

对照脚本的事实与引用检查适用于固定业务用例，生产发布回归可登记自然语言必需事实，使用结构化语义评估并保留状态、版本和数值的确定性判定。当前离线业务样本适合单机复现，尚需扩大盲测题和并发负载样本。

R114 复测包含 14 例。直接模型的回答检查为 2/14，一次检索 RAG 为 10/14，Harness 为 14/14。Harness 引用为 9/10，历史版本为 5/5，项目隔离为 14/14。剩余引用失败例答出正确条件，同时附带了评分范围之外的项目概述。共享周报用例经逐项目取证后同时覆盖两个所问数量。这批对照与隔离回归并行执行，其中比较问法的耗时包含两个项目分支。 [R114 改造前审计](evaluation/runs/harness-before-planning-r114.json) · [R114 最终三组对照](evaluation/runs/harness-after-planning-r114.json)

常规自然问法复测对已加载 Growth 样例的实例运行。进程中断与发布变更只在隔离实例上运行。 [复测脚本](../scripts/verify_harness_planning.py)

```powershell
$env:APP_PORT = '18087'
python scripts/verify_harness_planning.py --report harness-planning-replay.json
```

## 演进、责任与回退

项目负责人维护正式规则、时间窗口和争议确认。团队知识管理员维护共享资料及来源映射。平台主管负责运行巡检、凭证、容量和备份恢复。试点先跟踪待处理积压、跨项目阻断、证据失效率、回归失败和 P95，按实测决定扩容。回退用重新发布历史已批准版本追加新修订，并运行对应回归。

本地目录已验证文档增量同步。企业来源权限同步、公司单点登录、云上客户端兼容以及容量验证列为试点工作。比较查询支持多项目独立取证，正式规则确认和反馈通过单项目任务处理。 [目录同步证据](evaluation/runs/knowledge-sync-v1.json) · [团队版架构与分阶段验收](architecture/ENTERPRISE_HARNESS.md)

## AI 辅助与本人贡献

参赛者提供业务目标、架构取舍与试用反馈。Codex 辅助实现、测试、故障定位和文档整理。公开资料、开源组件和模型的来源见上文。提交人应按实际承担的方案、编码和验证工作核对本人贡献说明。
