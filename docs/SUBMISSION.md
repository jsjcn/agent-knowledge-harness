# 多项目知识问答 Agent Harness

## 系统架构

“每项任务会给几条建议？”在「添加链接」项目里，答案是 2–10 条候选链接。在「添加图片」项目里，指南说的是每篇候选条目一张图片。成员只问前半句时，系统首先要判断他指的是哪个项目。即使选对项目，也得查清他问的是默认规则、某个站点的实际配置，还是某天以前的旧版本。

![图 1　Agent Harness 架构图。工作台调用一个 Spring Boot 应用，问答编排连接授权检索，并供发布回归复用。](images/harness-architecture.svg)

**谁决定下一步？** 工作台把问题和登录身份交给后端。Java 的 `AgentWorkflow` 用 StateGraph 管理任务状态，按条件调用规则查询、文档检索、模型或人工待办。Chat 模型返回意图、片段编号和候选陈述。程序决定能查哪些资料、是否继续检索、何时把结果交给用户。

**为什么查询既要业务日期，又要知识修订？** `asOf` 指用户问的业务时点，`publicationRevision` 指这次问答看得到的知识修订。比如补发一份历史上线周报后，同一业务日期的答案可能改变。记录两个值，才能重现当时看到的证据，并检验补录后的变化。

**数据放在哪里？** MinIO 存原件。PostgreSQL 存项目成员、文档版本、原文片段、向量、任务和事件。检索在 SQL 层按当前权限、项目或共享空间、业务有效期和发布修订过滤。比较两个项目时，分别在各自范围取证，再合并结果。

**哪些资料可以跨项目使用？** 两个项目各有自己的空间，通用指南和团队周报可以发布到共享空间。一份归属待确认的上传件先保存在私有接入区。只有归属明确、索引就绪并通过发布的版本，才会进入相应范围的问答。

[问答编排源码](../agent-runtime/src/main/java/cn/knowledgeharness/runtime/AgentWorkflow.java) · [检索与排名融合](../agent-retrieval/src/main/java/cn/knowledgeharness/retrieval/KnowledgeSearch.java) · [查询范围与版本过滤](../agent-infrastructure/src/main/java/cn/knowledgeharness/infrastructure/knowledge/JdbcSearchRepository.java)

## 一次问答怎样执行

用户发送消息，后端创建 `taskId`。正式规则题先找规则登记表中的适用条目。普通事实题分别取全文和向量检索的候选，按片段编号融合名次（RRF）。向量服务不可用时使用全文结果。模型拿到授权候选后，选择能直接回答问题的原文。

![图 2　问答工作流。中间是取证和答复，左侧是限次补查，右侧是两种人工输入。](images/harness-workflow.svg)

| 遇到的问题 | 哪一步改变了结果 | 运行证据 |
| --- | --- | --- |
| 没说是哪个项目 | “每项任务通常会给几条建议？”第一次补充后范围仍不清，系统再次追问。选定「添加链接」后，原任务引用指南答出 2–10 条。 | [R114 澄清回放](images/acceptance/growth/scope-and-resume.png) |
| 缺少站点实际配置 | 查西班牙语维基每日图片任务上限。R114 补查一次后没有新的查询词，提前结束。R27 同题补查两轮，仍缺该站点的实际记录，两次都返回 `INSUFFICIENT`。 | [R114 轨迹](evaluation/runs/harness-after-planning-r114.json) · [R27 轨迹](evaluation/runs/interaction-final.json) |
| 两份有效资料互相矛盾 | 核对两份材料是否适用于同一对象、条件和时间。确有分歧时保留双方引用，写入负责人待办。下一节展示这一步的界面与回执。 | [冲突原始记录](evaluation/runs/policy-review-demo.json) |

**怎样核验一句话？** `generate_answer` 生成带片段编号的陈述，`validate_citation` 检查候选、版本及可核对的数值，发现缺项或冲突仍可转补检或确认。展示前再核对每句话的出处和漏答项。下面摘录澄清任务 `828b4905` 的实际事件。 [逐事件 JSON](evaluation/runs/harness-after-planning-r114.json)

```text
#4  checkpoint           WAITING_CLARIFICATION
#12 resume_context       RESUMED
#13 retrieve             HYBRID:24
#16 validate_citation    ANSWERED
#18 complete             ANSWERED
```

## 宁波预警应在 5 分钟还是 8 分钟后升级？

**宁波 NB-01 温度预警后没人签收，几分钟发短信给主管？** 系统找到了两份适用于该场景的批准件。CHG-39A 写 5 分钟，CHG-39B 写 8 分钟。此时给出任一个数都会掩盖另一份文件。工作台保留两个数及各自的原文，显示任务正在等待负责人确认。 [该次运行的提问、引用与事件](evaluation/runs/policy-review-demo.json)

![图 3　宁波 NB-01 的工作台实拍。回答区并列两条规定，右侧展示各自的原文和版本。](images/acceptance/policy-conflict-workbench.png)

**负责人回复后会发生什么？** 另一条有完整回执的实测来自 Growth 工单 T300336。桌面实验的登记规则与当时的实际观测冲突，任务 `06caedf2` 挂起。负责人驳回将该观测作为规则依据，系统用同一个任务 ID 重新取证，按当时有效的登记规则给出答案。这次决定只处理该条争议。永久改规则需要单独审核发布。 [原任务的确认与恢复](images/acceptance/growth/observed-rule-conflict.png) · [原始回执及事件](evaluation/runs/harness-after-planning-r114.json)

| 后端要解决的问题 | 具体实现 |
| --- | --- |
| 页面重复提交了同一份回执 | 澄清和确认接口同时检查 `expectedVersion` 和 `Idempotency-Key`。数据库保存回执与任务版本，已处理的输入可以安全重试。 |
| 负责人还没回复，应用重启了 | 挂起时将待办、检查点和事件一起提交。执行中的进程退出后，调度器用 `FOR UPDATE SKIP LOCKED` 领取租约过期的执行段，从业务检查点续跑。该段正在调用的模型可能再次执行。 |
| 用户断线，看不到后续步骤 | SSE 推送已提交的事件。客户端用原任务 ID 和最后看到的序号，通过事件接口的 `after` 参数补读。恢复任务、查看历史答案时重新检查当前权限。 |

[检查点与租约源码](../agent-infrastructure/src/main/java/cn/knowledgeharness/infrastructure/knowledge/JdbcAgentRunLog.java) · [等待期间重启的实测](evaluation/runs/interaction-final.json) · [SSE 事件实现](../agent-app/src/main/java/cn/knowledgeharness/web/AgentEventStream.java)

## 一条过期反馈怎样改变下一次回答

**回放问题**　“原来的三个试点里，新编辑当时能不能用电脑浏览器给维基条目配图？”在同一业务时点（北京时间 2022-01-28 08:00），分别用 R28 和 R29 两个知识修订复跑这个问题。

1. **接入资料。** 原件进 MinIO。后台解析文档，图片可走 OCR，切片时保留页码、行号或原图位置。关键词和向量索引就绪后版本进入 `READY`。资料未确定归属时先留在私有接入区，确认归属后进入项目或共享草稿。
2. **问答与反馈。** R28 引用 V1，回答旧试点只支持移动网页。用户在这条答案上标记“知识过期”，指出后续周报已记录桌面版上线。反馈绑定原任务与旧证据。
3. **更新与回归。** 负责人审核并发布 V2。发布事务写入新修订、关联反馈并登记回归作业。后台调用同一个 `AgentWorkflow.evaluate`，分别按发布前后快照核对回答状态、引用版本和登记规则值。

| 核对项 | R28 · 旧资料 | R29 · 新资料 |
| --- | --- | --- |
| 同题答复 | 原试点仅支持移动网页 | 桌面网页已部署，符合条件的新人可以使用 |
| 答案引用版本 | V1 · `61d728fa` | V2 · `dbacd609` |
| 登记规则值 | `0 FLAG` | `1 FLAG` |
| 自动回归 | 2 条通过 | 2 条通过 |

![图 4　回归工作台实拍。同一场景另一次回放 R109，可在工作台打开每项断言。上表 R28、R29 的数据来自原始运行记录。](images/acceptance/regression-workbench.png)

**旧答案还能复现吗？** 另一次目录同步演练把回执保留时长从 32 分钟改成 47 分钟。新时点读到 47，历史时点仍读到 32。旧版和新版均保留了原文定位。 [目录同步实测](evaluation/runs/knowledge-sync-v1.json)

[本次闭环的原始 JSON](evaluation/runs/feedback-regression-final.json) · [R28/R29 归档截图](images/acceptance/feedback-loop.png) · [回归如何调用同一工作流](../agent-app/src/main/java/cn/knowledgeharness/EvaluationConfiguration.java)

## 测评结果与下一步

Growth 对照固定同一组 14 题、知识修订 R114 和聊天模型 `qwen2.5vl:7b`。直接问模型使用它已有的知识。单次 RAG 把一次授权检索的前 8 个片段交给模型。完整 Harness 可以澄清、补检、确认及复核引用。每题记录输入、输出、引用、事件和耗时。

| 检查项 | 直接问模型 | 单次 RAG | 完整 Harness |
| --- | ---: | ---: | ---: |
| 回答与预期状态 | 2/14 | 10/14 | **14/14** |
| 该引的资料是否引对 | 0/10 | 6/10 | **9/10** |
| 项目隔离 | 12/14 | 14/14 | **14/14** |
| 历史版本判断 | 0/5 | 3/5 | **5/5** |
| 澄清后恢复 / 确认后恢复 | 0/1 · 0/1 | 0/1 · 0/1 | **1/1 · 1/1** |
| 本批 P95 耗时 | 1.73 秒 | 2.25 秒 | **15.16 秒** |

“回答与预期状态”也给正确的缺证或权限阻断计分。引用只在 10 道适用题上评分。脚本即时提交人工回执，耗时包含相应 API 往返。14 题的 P95 对应本批最慢一例。 [三组逐题原始结果](evaluation/runs/harness-after-planning-r114.json) · [对照截图](images/acceptance/growth-benchmark.png)

### 改了什么，哪里还会错

- **Growth 同题复测。** 项目 B 的泛指问法曾带进多余引用。调整项目解析和证据选择后，该题通过，整批引用从 **8/10 到 9/10**。剩余失败题是图片任务的适用条件，答对条件的同时，多引了一份项目概述。 [优化前记录](evaluation/runs/harness-before-planning-r114.json) · [剩余失败用例](images/acceptance/growth/image-eligibility.png)
- **换成虚构企业资料。** 澄舟用 74 个用例、82 轮提问。加入项目编号路由、编号取证与 OCR 等改动后，状态正确从 **20/82 到 55/82**，状态、事实和引用同时通过从 **5/82 到 11/82**。青禾 Q025 需要把提交时间、审批规则和工作日日历拼在一起，目前还不能稳定算出结算批次。 [逐轮评分](evaluation/runs/chengzhou-rag-final/score.json) · [Q025 回放](images/acceptance/chengzhou/q025.png)

### 演进规划与验收

| 阶段 | 谁来做、怎么验收 |
| --- | --- |
| 修复已有失败题 | 研发先补 Q025 的跨文档字段和日期计算，给每个计算输入保留原文。固定 82 轮复跑，看严格通过数、误引及多余追问，同时回归权限与旧版题。 |
| 单团队试点 | 项目负责人维护规则与待办，知识管理员维护共享来源，平台人员接入企业身份和权限。演练撤权后再查历史、重新发布已批准旧版、备份恢复，再核对回归结果。 |
| 扩大使用范围 | 在线问答与批量索引、回归同时压测，记录 P95、队列等待与每次成功回答的模型用量，据实测决定是否拆分后台工作进程。 |

[完整验收截图索引（14 个 Growth、74 个澄舟用例）](../README.md#赛题验收截图) · [团队试点计划](architecture/ENTERPRISE_HARNESS.md)

## 关键 Prompt、运行配置与复现

关键 Prompt 都在 `ChatConfiguration.java`。调用使用 JSON 输出、温度 0，关闭模型内部工具执行。Graph 按下表消费结构化字段，工具由服务端调用。 [Prompt 原文及模型适配](../agent-infrastructure/src/main/java/cn/knowledgeharness/infrastructure/indexing/ChatConfiguration.java)

| 阶段 | 输出如何影响下一步 |
| --- | --- |
| `REQUEST` 定范围 | 返回意图、项目原文与时间用途。“每项任务有几条建议”没有点名项目时，返回空的 `targets`。服务端结合显式项目、当前授权与会话话题决定是否追问。 |
| `SELECTION` 选证据 | 源码示例为 `{"status":"ANSWERED","evidence":[2],"searchQueries":[]}`。数字 2 指候选列表中的第二段。只有部分有据或缺证时，模型可提出补检词。 |
| `PRESENTATION` / `REVIEW` 写答复 | 每句附支持它的 `sources` 编号。复核返回 `supported` 与 `missing`，逐项核对数字、范围与遗漏的问项。模型给出无法核证的陈述会触发重写或保留未核实状态。 |

### 在本机复现

1. 准备 Docker Compose v2、Python 3 和可访问的聊天、向量服务。复制 `.env.example` 为 `.env`，填写数据库和对象存储凭据。启用 `HARNESS_DEMO_ENABLED=true`，按示例设置三个演示账号的本地密码。
2. 本机 Ollama 示例使用 `qwen2.5vl:7b` 和 1024 维的 `bge-m3:latest`。先用 `ollama pull` 下载这两个模型。在 `.env` 将 `CHAT_MODE` 和 `EMBEDDING_MODE` 都设为 `openai`，填入模型名、兼容接口路径和密钥。Docker Desktop 容器访问宿主机 Ollama 的基址是 `http://host.docker.internal:11434`。 [完整配置示例](../README.md#2-配置模型)
3. 在项目根目录运行下列命令。服务就绪后，导入脚本会上传、等待索引、送审并发布 Growth 公开语料。

```bash
docker compose up --build -d --wait
python scripts/import_knowledge_corpus.py
```

打开 `http://127.0.0.1:18085/`，用 `demo-owner` 新建会话，保持自动范围，问“每项任务通常会给几条建议供核对？”。选「添加链接」并继续原任务，打开指南引用和执行记录。复跑发布与测评时使用隔离数据库和对象桶，先运行 `verify_phase4.py` 和 `verify_phase5.py`，再把本次发布修订传给 `evaluate_final.py`。 [隔离实例和完整命令](../README.md#重跑评测)

**样例资料。** 主演示使用 Wikimedia Growth 的 20 份公开项目页、指南、周报和工单，分属添加链接、添加图片和共享空间。澄舟是虚构业务，公开仓库提供问法、运行记录和评分，完整导入需另备原始资料包。另用 Kubernetes、Argo CD、OpenGitOps 的公开材料做了跨领域复测。 [Growth 资料与出处](../data/public-knowledge-corpus.json) · [GitOps 语料](../data/portability-platform-gitops.json) · [迁移复测](evaluation/runs/harness-rag-v11-portability-latest.json)

### AI 辅助与本人贡献

本人确定业务目标和验收方向，参与架构取舍并提供试用反馈。Codex 辅助代码实现、测试和回放脚本、故障定位、制图与文档整理。结构图按项目代码绘制，排版参考 C4 的组件边界与关系标注，工作流参考 arc42 的运行场景写法。 [项目代码](https://github.com/jsjcn/agent-knowledge-harness) · [C4 绘图说明](https://c4model.com/diagrams/notation) · [arc42 运行场景](https://docs.arc42.org/section-6/)
