# Knowledge Agent Harness

这是一个多项目团队使用的知识问答工作台。成员可以查某一天适用的规则，也可以核对某件事当时是否真的发生。有依据的结论附有原文。查不到站点的实际配置时，系统会继续检索。遇到两份同时生效却规定不同数值的批准件，就把两份原文放在同一条待办里，交给项目负责人确认。

[参赛提交稿（PDF）](output/pdf/knowledge-agent-harness-submission.pdf) · [在线阅读](docs/SUBMISSION.md) · [架构与工作流](#架构与工作流) · [快速启动](#快速启动) · [演示](#演示) · [验收截图](#赛题验收截图) · [关键-prompt-与配置](#关键-prompt-与配置) · [样例资料](#样例资料) · [运行记录与测评](#运行记录与测评) · [演进规划](#演进规划)

## 架构与工作流

![Agent Harness 架构图。问答、授权检索、知识发布和回归在一个 Spring Boot 进程中运行，回归复用线上问答编排。](docs/images/harness-architecture.png)

后端采用模块化单体架构。图中间的 `AgentWorkflow` 用 Spring AI Alibaba StateGraph 编排问答。模型通过 JSON 提议意图、检索词和证据编号，Java 程序核对项目授权和候选集合，并按条件边调用下一步工具。右侧的检索组件在用户可读空间、业务时点和发布修订内查找原文。左侧的发布组件把知识变更和回归作业写入同一事务，再用变更前后的快照复跑线上问答流程。浏览器通过 REST 提问和提交回执，通过 SSE 接收执行事件。 [参赛报告](docs/SUBMISSION.md) · [项目代码](https://github.com/jsjcn/agent-knowledge-harness)

### RAG 的知识库和检索

上传的原件保存在 MinIO。后台按 PDF 页、Word 段落或表格行、Markdown 章节等提取正文，扫描页走 OCR。较长的正文块按最多 800 个字符分片，相邻长片重叠 80 个字符。每片记录所属空间、文档版本和原文位置。ICU 分词后的词项进入 PostgreSQL 全文索引，同一片段另存一份 bge-m3 生成的 1024 维向量。待索引就绪、版本审核发布后，相应权限范围内的用户才能检索。

提问时，先限定当前用户可见的空间、知识修订和业务有效期。全文和向量检索各取最多 30 片，按片段编号合并，用 RRF 累加两路名次分数。每份文档最多保留 3 片。工作流再按问题所需的来源类型筛选最多 14 片，供模型选择支持结论的原文。Growth 上线题实测从 30 片缩到 14 片，最后引用实际部署记录第 15 行，给出三个站点及 40% 移动端账户的覆盖范围。 [该次运行记录](docs/evaluation/runs/harness-after-planning-r114.json)

### 每次问答怎么执行

![单项目问答工作流。主线取证并核验，范围不明时请提问人选项目，缺证时改写检索词，口径冲突时请负责人确认。](docs/images/harness-workflow.png)

三条分支分别解决不同的问题。项目指代不清时，只向提问人列出有权访问的项目。项目已确定、原文却缺少所问事实时，系统换词补查，最多两轮，没有新查询就提前结束。两条规定对同一对象同时生效且结论矛盾时，系统保存双方依据和业务检查点，等待负责人裁定，再恢复原任务。第 3.4 节用原始运行记录展示了三条路径。 [参赛报告](docs/SUBMISSION.md#34-三类模糊边界的实际运行结果)

| 步骤 | 输入与控制 | 结果 |
| --- | --- | --- |
| 1. 建立任务 | 认证身份、原问题、本轮查询时点和知识修订。连续追问会在原会话创建新任务。 | 生成 `taskId`，保存这次执行的上下文。 |
| 2. 理解范围 | 优先使用显式项目和时间，结合项目别名、已登记编号和授权会话话题。 | 单项目、共享范围或明确的多项目比较。无法确定范围时挂起等待澄清。 |
| 3. 取证并判断 | 按身份、项目、发布修订和业务时点限定候选。规则题可走正式登记表，其余问题用全文与向量检索融合。 | 同时适用的规则发生冲突时转负责人。缺证可改写查询补检，最多两轮。 |
| 4. 组织并校验答案 | 使用已选证据生成逐条陈述。程序检查引用、权限、有效版本和可比对数值，再做语义核验。 | 提交经核验的答案与引用。仍缺证或无法核验时保留相应状态。 |
| 5. 暂停与恢复 | 澄清或审批写入业务检查点，回执带状态版本和幂等键。执行租约过期时由调度器接管。 | 原任务继续处理。应用重启后可查询已保存的状态与事件。 |

每轮新消息用自己的知识快照。追问时前文用于找回对象，本轮仍重新取证。继续一条已挂起的任务时通常保留原查询时点和修订。负责人明确在确认流程中发布新版时，该任务进入该次发布修订。读取历史引用、恢复任务或执行对照时都会检查当前权限。 [问答 Graph](docs/architecture/AGENT_WORKFLOW.md) · [多轮会话](docs/architecture/MULTI_TURN_CONVERSATIONS.md)

### 知识更新如何回到问答

**上传与归属 → 解析、切片和索引 → 审核发布 → 用新修订回归。** 已知归属的资料可直接建版本草稿。归属未确定时，先保存私有原件，给出归属建议，确认后再进入项目或共享草稿。索引就绪的版本送审后由负责人按业务有效期发布。发布与受影响回归作业在同一事务提交，必要时可重新发布已批准的历史版本以回退。 [知识治理](docs/knowledge-control-plane.md#资料接入与治理)

部署为一个 Spring Boot 应用。PostgreSQL 管理权限、发布、任务和事件，并使用全文索引和 pgvector 检索。MinIO 存原件，Vue 工作台通过 REST 发起操作并通过 SSE 显示已提交的执行事件。

| 模块 | 职责 |
| --- | --- |
| `agent-app`、`frontend` | 认证、API、SSE 和浏览器工作台。 |
| `agent-runtime` | 项目与意图规划、StateGraph、答案核验、会话和任务续跑。 |
| `agent-knowledge`、`agent-retrieval` | 文档和版本契约、接入、规则查询与授权检索。 |
| `agent-task`、`agent-evaluation` | 反馈契约、回归用例、断言与调度任务。 |
| `agent-infrastructure`、`agent-common` | 数据库、对象存储、模型和解析适配，以及 Maven 公共模块。 |

[技术架构](docs/architecture/ARCHITECTURE.md) · [数据模型](docs/architecture/DATA_MODEL.md)

## 项目方案

多项目团队往往同时有操作手册、计划、工单、周报和历史版本。回答「实际发生了什么」需要实际记录，回答「按规定应该怎么做」需要当时生效的正式口径。一个答案能否展示，还取决于提问人是否能访问对应的项目和引用。

| 业务场景 | 本项目的处理方式 |
| --- | --- |
| 项目名称、编号或前文指代不明确 | 结合显式选项、项目简称、记录编号和同一会话中的话题定位范围。无法确定时只提供当前用户有权访问的选项。 |
| 同一规则曾经改过 | 分开记录知识发布修订和业务生效时间。查询带上版本和时间约束，引用指向实际采用的文档版本。 |
| 找到了相关资料，但关键事实仍缺失 | 在授权范围内有限补检。根据现有证据返回支持的部分，或说明还缺哪类记录。 |
| 两份有效资料给出不同口径 | 同时呈现两份材料和冲突点，生成负责人待办。负责人可确认依据、驳回或请求补资料。 |
| 用户指出旧答案过期 | 将反馈挂到原任务和关联证据。负责人可在发布新版时关联处理，并按发布修订查看自动回归。 |

## 快速启动

### 1. 准备环境

- **Docker 路线**需要 Docker Engine 或 Docker Desktop、Compose v2 和 Python 3。Python 用于导入、回放和评测。首次构建会获取容器镜像以及 npm、Maven、Go 构建依赖。
- **完整问答演示**需要一个 OpenAI 兼容的聊天接口和一个可返回 **1024 维**向量的 Embedding 接口。可以使用本机模型，下面给出已用于演示的 Ollama 配置。
- **本机开发**另需 JDK 21。前端开发需要 Node.js 24.12 或更高版本。Compose 构建已包含这些构建环境。

克隆或下载仓库后，在项目根目录复制环境配置。

```powershell
if (-not (Test-Path .env)) { Copy-Item .env.example .env }
```

```bash
[ -f .env ] || cp .env.example .env
```

在 `.env` 中为本地 PostgreSQL 和 MinIO 设置凭证，并配置三个演示账号。每个演示密码需占 12–72 个 UTF-8 字节，以下占位文字请替换为各自的本地密码。

```dotenv
HARNESS_DEMO_ENABLED=true
DEMO_OWNER_PASSWORD=replace-with-local-owner-password
DEMO_ANALYST_PASSWORD=replace-with-local-analyst-password
DEMO_OTHER_PASSWORD=replace-with-local-reader-password
```

| 本地账号 | 能演示的操作 |
| --- | --- |
| `demo-owner` | A、B 项目负责人与共享空间管理员。可比较项目、维护成员、发布文档、处理待办并查看回归。 |
| `demo-analyst` | A 项目和共享空间读者，可演示「添加链接」以及项目访问边界。 |
| `demo-other` | B 项目和共享空间读者，可演示「添加图片」及版本引用。 |

首次启动时初始化演示账号。已有数据卷中的账号不会因编辑 `.env` 而重设密码。 [账号与可见范围](docs/knowledge-control-plane.md#本地账号和可见范围)

### 2. 配置模型

运行 Ollama 后，在宿主机准备模型。

```bash
ollama pull qwen2.5vl:7b
ollama pull bge-m3:latest
```

以下为 **Docker Desktop 容器访问宿主机 Ollama** 的示例。在 Linux 或其他部署中，将地址改为应用容器实际可达的模型地址。使用其他兼容服务时，按服务设置模型名、路径和密钥。

```dotenv
CHAT_MODE=openai
CHAT_BASE_URL=http://host.docker.internal:11434
CHAT_PATH=/v1/chat/completions
CHAT_MODEL=qwen2.5vl:7b
CHAT_API_KEY=ollama-local
CHAT_READ_TIMEOUT=35s

EMBEDDING_MODE=openai
EMBEDDING_BASE_URL=http://host.docker.internal:11434
EMBEDDING_PATH=/v1/embeddings
EMBEDDING_MODEL=bge-m3:latest
EMBEDDING_API_KEY=ollama-local
```

`.env.example` 默认使用 `CHAT_MODE=disabled` 和 `EMBEDDING_MODE=mock`，适合检查服务、接入和索引链路。运行本页的模型问答和对照评测前，请切换到上述模型模式。首次导入前选定 Embedding 模型。切换模型后，已有关键词索引仍可用，向量部分需用新模型重建索引并发布。 [.env.example](.env.example)

### 3. 启动应用并导入公开语料

```bash
docker compose up --build -d --wait
docker compose ps
curl --noproxy "*" -fsS http://127.0.0.1:18085/actuator/health/readiness
python scripts/import_knowledge_corpus.py
```

PowerShell 中可用 `curl.exe` 执行同一条就绪检查。看到 `{"status":"UP"}` 后再导入语料。导入脚本读取根目录的 `.env`，通过 API 逐份上传、等待索引、送审和发布，并核对检索和原始来源。打开 [本机工作台](http://127.0.0.1:18085/) 后用演示账号登录。

| 入口 | 默认地址 |
| --- | --- |
| 工作台及 API | `http://127.0.0.1:18085/` |
| 就绪检查 | `http://127.0.0.1:18085/actuator/health/readiness` |
| PostgreSQL | `127.0.0.1:15432`，数据库 `knowledge_harness` |
| MinIO | API `127.0.0.1:19000`，控制台 `http://127.0.0.1:19001/` |

Flyway 在启动时应用迁移，应用创建或检查私有文档桶。PostgreSQL 与 MinIO 使用命名卷。`docker compose logs --tail 100 app` 可查看启动、迁移和服务异常。`docker compose down` 停止服务并保留数据卷。启用可选 Redis 时，在 `.env` 设置 `COMPOSE_PROFILES=cache` 和 `REDIS_ENABLED=true` 后重新启动。 [Compose 配置](compose.yaml)

## 演示

### 三分钟体验

![Growth 示例的问答工作台，左侧展示带出处的上线结论，右侧展示引用版本和原文](docs/images/growth-qa-demo.png)

*本机工作台实拍。问题来自 Wikimedia Growth 的添加图片项目，回答区可逐条打开引用。*

| 顺序 | 在工作台怎么操作 | 观察结果 |
| --- | --- | --- |
| 1. 真实出处 | 用 `demo-other` 登录，选 **B · 添加图片**，问「添加图片在 2021 年 11 月底实际上线了吗？覆盖哪些站点和账号？」 | 公开记录确认 **2021 年 11 月 29 日**上线，覆盖阿拉伯语、捷克语和孟加拉语维基百科 **40% 的移动端账户**。打开右侧引用，对照实际发布记录与事前计划。 |
| 2. 先澄清范围 | 用 `demo-owner` 登录，新建会话，保留「自动确定范围」，问「每项任务通常会给几条建议供核对？」 | 选择 A 后点「继续原任务」，核对任务 ID 和引用。添加链接指南的通用口径是每项任务 **2–10 条**，站点可配置上限。 |
| 3. 比较两个项目 | 用负责人账号、新会话和自动范围，问「对比添加链接和添加图片，每项任务分别会给多少条建议？」 | 分项目查看证据。添加图片指南描述的是每篇候选条目提供 **一张图片**，与添加链接的计量对象不同。 |
| 4. 边界与缺证 | 在项目 B 问「西班牙语维基百科目前把新人每日添加图片任务的上限实际配置成多少？」 | 查看目前能证明的配置入口，以及缺少哪项站点记录。切到「执行记录」可核对这次任务经过的步骤。 |

以上场景使用快速启动中的 Growth 语料。第一个问题问的是 **正文中的历史事件**，可以保持查询时点默认值。要判断历史时点适用哪个规则版本，则在「查询设置」填写 `asOf`。 [示例问题与资料出处](docs/knowledge-control-plane.md#公开资料)

### 回放冲突、恢复和发布回归

以下脚本会创建任务、发布样例版本，并执行已登记的回归。请在隔离环境中回放，隔离实例的启动命令见 [重跑评测](#重跑评测)。

```bash
python scripts/verify_phase4.py --report agent-app/target/demo-interaction.json
python scripts/verify_phase5.py --report agent-app/target/demo-feedback.json
```

- **Phase 4** 在 Wikimedia 工单 T300336 的历史时点复现正式预期和实际观测之间的冲突。脚本核对双方引用、负责人待办和原任务恢复。可用 `--restart-container <隔离应用容器名>` 在任务等待期间重启应用。
- **Phase 5** 回放旧答案、过期反馈、审核新版和发布回归。根据报告中的 `publication.revision`，以负责人身份在「回归评测」选择项目 B 和该修订号，查看回答、版本和规则值的前后变化。 [历史闭环记录](docs/evaluation/runs/feedback-regression-final.json)

仓库另存了一条澄舟冲突实测。「宁波 NB-01 温度预警后没人签收，几分钟发短信给主管？」两份批准件分别给出 **5 分钟**与 **8 分钟**。工作台状态为 `WAITING_CONFIRMATION`，记录同时保留两份批准件的版本和原文。 [冲突演示原始结果](docs/evaluation/runs/policy-review-demo.json)

## 赛题验收截图

按赛题的五项要求对照实现与证据。截图索引覆盖 **Growth 冻结对照 14 例**和**澄舟 74 例、82 轮**。标为工作台实拍的图片来自本机运行界面。标为归档回放的图片由原始答复、评分和执行事件生成，保留未通过项。 [Growth 逐例记录](docs/evaluation/runs/harness-after-planning-r114.json) · [澄舟逐轮答复](docs/evaluation/runs/chengzhou-rag-final/answers-native.jsonl)

| 验收要求 | 核对内容 | 证据 |
| --- | --- | --- |
| 知识管理与分层 | 新资料接入并按版本发布，历史查询保留旧版。A、B 的读者双向访问受限。 | [目录接入和版本切换](docs/images/acceptance/knowledge-sync.png) · [A 到 B](docs/images/acceptance/growth/deny-a-to-b.png) · [B 到 A](docs/images/acceptance/growth/deny-b-to-a.png) |
| 问答 Harness 与交互 | 范围不明先澄清，缺证补查，冲突转负责人。确认后能回到原任务。 | [澄清与续跑](docs/images/acceptance/growth/scope-and-resume.png) · [缺证补检](docs/images/acceptance/growth/unknown-local-setting.png) · [冲突与恢复](docs/images/acceptance/growth/observed-rule-conflict.png) |
| 最小闭环 | 公开资料走接入、问答、反馈、更新和回归，核对回答和版本变化。 | [闭环回放](docs/images/acceptance/feedback-loop.png) · [回归评测工作台（本机 R109）](docs/images/acceptance/regression-workbench.png) |
| 测评与优化复测 | 同批次对照直接模型、单次 RAG 与完整 Harness。用冻结修订复跑优化前后结果。 | [同题对照与复测](docs/images/acceptance/growth-benchmark.png) · [14 例全量截图](#growth-14-例截图) |
| 可持续演进 | 规划规则维护、质量巡检、回退、试点验收和规模化测试。 | [演进规划](#演进规划) |

### 代表性截图

**规则冲突交给负责人。** 宁波 NB-01 两份批准件给出 5 分钟和 8 分钟两种口径。工作台保留两份引用并显示该任务已转负责人。 [该场景的历史归档记录](docs/images/acceptance/policy-conflict.png)

![本机工作台实拍，宁波温度预警的 5 分钟与 8 分钟两份审批口径并列，任务正在等待确认](docs/images/acceptance/policy-conflict-workbench.png)

**发布前后用同一个问题复跑。** Growth 桌面试点由旧版的移动端约束切换到已部署桌面网页。R29 解决了关联旧引用的反馈，发布前后共 4 条回归通过。 [该次闭环原始记录](docs/evaluation/runs/feedback-regression-final.json)

![R28 到 R29 的归档回放，显示接入与审批、旧回答、关联反馈、新回答和四条回归结果](docs/images/acceptance/feedback-loop.png)

**同批次基线与优化复测。** R114 引用准确从 8/10 到 9/10，改善的用例是项目 B 的相似问法。 [优化前记录](docs/evaluation/runs/harness-before-planning-r114.json) · [复测记录](docs/evaluation/runs/harness-after-planning-r114.json)

![Growth R114 冻结 14 例，直接模型、单次 RAG、Harness 优化前与复测的结果对照](docs/images/acceptance/growth-benchmark.png)

### Growth 14 例截图

<details>
<summary>展开每个 Growth 用例的截图与实际结果</summary>

| 用例 | 场景 | Harness 实际状态 | 回放截图 |
| --- | --- | --- | --- |
| `actual-pilot` | 常规问答 · 区分计划与实际上线 | ANSWERED | [查看](docs/images/acceptance/growth/actual-pilot.png) |
| `link-count` | 常规问答 · 添加链接的建议数量 | ANSWERED | [查看](docs/images/acceptance/growth/link-count.png) |
| `image-eligibility` | 适用条件 · 整篇与章节任务 | ANSWERED · 引用未通过 | [查看](docs/images/acceptance/growth/image-eligibility.png) |
| `shared-rollout` | 共享资料 · 一题分别核对两个项目 | ANSWERED | [查看](docs/images/acceptance/growth/shared-rollout.png) |
| `lookalike-in-b` | 跨项目混淆 · 相似术语与独立口径 | ANSWERED | [查看](docs/images/acceptance/growth/lookalike-in-b.png) |
| `scope-and-resume` | 主动澄清 · 选择范围后继续原任务 | ANSWERED | [查看](docs/images/acceptance/growth/scope-and-resume.png) |
| `unknown-local-setting` | 证据不全 · 补查站点实际配置 | INSUFFICIENT | [查看](docs/images/acceptance/growth/unknown-local-setting.png) |
| `observed-rule-conflict` | 规则冲突 · 同一任务等待并恢复 | ANSWERED | [查看](docs/images/acceptance/growth/observed-rule-conflict.png) |
| `gate-fix-boundary` | 时点边界 · 修复生效后的正式规则 | ANSWERED | [查看](docs/images/acceptance/growth/gate-fix-boundary.png) |
| `rollout-v1` | 版本对照 · 旧版移动端规则 | ANSWERED | [查看](docs/images/acceptance/growth/rollout-v1.png) |
| `rollout-v2` | 版本对照 · 新版桌面网页规则 | ANSWERED | [查看](docs/images/acceptance/growth/rollout-v2.png) |
| `expired-window` | 时效判断 · 规则已失效 | INSUFFICIENT | [查看](docs/images/acceptance/growth/expired-window.png) |
| `deny-a-to-b` | 权限隔离 · A 读者访问 B | DENIED · HTTP 404 | [查看](docs/images/acceptance/growth/deny-a-to-b.png) |
| `deny-b-to-a` | 权限隔离 · B 读者访问 A | DENIED · HTTP 404 | [查看](docs/images/acceptance/growth/deny-b-to-a.png) |

</details>

### 澄舟 74 例截图

<details>
<summary>展开 Q001–Q074 的逐例截图</summary>

每张图包含该用例的所有轮次，并标明状态、事实、引用和严格评分。该队列是独立于 Growth 的虚构业务评测。 [澄舟逐轮评分](docs/evaluation/runs/chengzhou-rag-final/score.json)

| 用例 | 用例 | 用例 | 用例 | 用例 | 用例 |
| --- | --- | --- | --- | --- | --- |
| [Q001](docs/images/acceptance/chengzhou/q001.png) | [Q002](docs/images/acceptance/chengzhou/q002.png) | [Q003](docs/images/acceptance/chengzhou/q003.png) | [Q004](docs/images/acceptance/chengzhou/q004.png) | [Q005](docs/images/acceptance/chengzhou/q005.png) | [Q006](docs/images/acceptance/chengzhou/q006.png) |
| [Q007](docs/images/acceptance/chengzhou/q007.png) | [Q008](docs/images/acceptance/chengzhou/q008.png) | [Q009](docs/images/acceptance/chengzhou/q009.png) | [Q010](docs/images/acceptance/chengzhou/q010.png) | [Q011](docs/images/acceptance/chengzhou/q011.png) | [Q012](docs/images/acceptance/chengzhou/q012.png) |
| [Q013](docs/images/acceptance/chengzhou/q013.png) | [Q014](docs/images/acceptance/chengzhou/q014.png) | [Q015](docs/images/acceptance/chengzhou/q015.png) | [Q016](docs/images/acceptance/chengzhou/q016.png) | [Q017](docs/images/acceptance/chengzhou/q017.png) | [Q018](docs/images/acceptance/chengzhou/q018.png) |
| [Q019](docs/images/acceptance/chengzhou/q019.png) | [Q020](docs/images/acceptance/chengzhou/q020.png) | [Q021](docs/images/acceptance/chengzhou/q021.png) | [Q022](docs/images/acceptance/chengzhou/q022.png) | [Q023](docs/images/acceptance/chengzhou/q023.png) | [Q024](docs/images/acceptance/chengzhou/q024.png) |
| [Q025](docs/images/acceptance/chengzhou/q025.png) | [Q026](docs/images/acceptance/chengzhou/q026.png) | [Q027](docs/images/acceptance/chengzhou/q027.png) | [Q028](docs/images/acceptance/chengzhou/q028.png) | [Q029](docs/images/acceptance/chengzhou/q029.png) | [Q030](docs/images/acceptance/chengzhou/q030.png) |
| [Q031](docs/images/acceptance/chengzhou/q031.png) | [Q032](docs/images/acceptance/chengzhou/q032.png) | [Q033](docs/images/acceptance/chengzhou/q033.png) | [Q034](docs/images/acceptance/chengzhou/q034.png) | [Q035](docs/images/acceptance/chengzhou/q035.png) | [Q036](docs/images/acceptance/chengzhou/q036.png) |
| [Q037](docs/images/acceptance/chengzhou/q037.png) | [Q038](docs/images/acceptance/chengzhou/q038.png) | [Q039](docs/images/acceptance/chengzhou/q039.png) | [Q040](docs/images/acceptance/chengzhou/q040.png) | [Q041](docs/images/acceptance/chengzhou/q041.png) | [Q042](docs/images/acceptance/chengzhou/q042.png) |
| [Q043](docs/images/acceptance/chengzhou/q043.png) | [Q044](docs/images/acceptance/chengzhou/q044.png) | [Q045](docs/images/acceptance/chengzhou/q045.png) | [Q046](docs/images/acceptance/chengzhou/q046.png) | [Q047](docs/images/acceptance/chengzhou/q047.png) | [Q048](docs/images/acceptance/chengzhou/q048.png) |
| [Q049](docs/images/acceptance/chengzhou/q049.png) | [Q050](docs/images/acceptance/chengzhou/q050.png) | [Q051](docs/images/acceptance/chengzhou/q051.png) | [Q052](docs/images/acceptance/chengzhou/q052.png) | [Q053](docs/images/acceptance/chengzhou/q053.png) | [Q054](docs/images/acceptance/chengzhou/q054.png) |
| [Q055](docs/images/acceptance/chengzhou/q055.png) | [Q056](docs/images/acceptance/chengzhou/q056.png) | [Q057](docs/images/acceptance/chengzhou/q057.png) | [Q058](docs/images/acceptance/chengzhou/q058.png) | [Q059](docs/images/acceptance/chengzhou/q059.png) | [Q060](docs/images/acceptance/chengzhou/q060.png) |
| [Q061](docs/images/acceptance/chengzhou/q061.png) | [Q062](docs/images/acceptance/chengzhou/q062.png) | [Q063](docs/images/acceptance/chengzhou/q063.png) | [Q064](docs/images/acceptance/chengzhou/q064.png) | [Q065](docs/images/acceptance/chengzhou/q065.png) | [Q066](docs/images/acceptance/chengzhou/q066.png) |
| [Q067](docs/images/acceptance/chengzhou/q067.png) | [Q068](docs/images/acceptance/chengzhou/q068.png) | [Q069](docs/images/acceptance/chengzhou/q069.png) | [Q070](docs/images/acceptance/chengzhou/q070.png) | [Q071](docs/images/acceptance/chengzhou/q071.png) | [Q072](docs/images/acceptance/chengzhou/q072.png) |
| [Q073](docs/images/acceptance/chengzhou/q073.png) | [Q074](docs/images/acceptance/chengzhou/q074.png) |  |  |  |  |

</details>

## 关键 Prompt 与配置

模型侧使用结构化 JSON 返回路由、证据编号和陈述。代码核对模型选择是否来自本次工具返回的候选，并在权限、版本、状态和持久化边界上作最终判定。下表归纳运行中的 Prompt 约束。

| Prompt | 约束与输出 |
| --- | --- |
| `REQUEST` | 区分会话、项目概况、进展、正式规则与其他事实。只把题面点名的项目列为比较候选，把业务事件日期与规则生效日期分开。 |
| `RULE_ROUTING` | 从本次返回的登记规则候选选择编号。无法区分时返回 `{"choice":null}`。 |
| `SELECTION` | 按项目、时点、适用对象和条件挑选可直接回答问题的正文。计划只支持计划类陈述，实际发生必须有实际记录。返回状态、片段编号和可选补检词。 |
| `POLICY_CONFLICT` | 对照同一场景下同时适用的正式资料，返回冲突、相容或不确定。触发条件或适用对象不同的两份资料按各自范围理解。 |
| `PRESENTATION` 与语义复核 | 第一句给结论，按需保留条件和细节。每条陈述绑定原文编号，核对陈述是否被来源支持、是否覆盖用户问到且有据的要点。 |
| `DURATION_INPUTS`、`CLAIM_REGRESSION` | 前者摘取原文中可核验的时间，由程序计算时差。后者找出回归结果没有覆盖的已登记事实。 |

两个响应示例分别对应证据选择与结果表达。编号只在当前候选列表中有意义。

```json
{"status":"ANSWERED","evidence":[2],"searchQueries":[]}
```

```json
{"statements":[{"text":"添加图片在 2021 年 11 月 29 日上线。","sources":[2]}]}
```

| 配置 | 用途 |
| --- | --- |
| `APP_PORT`、`POSTGRES_*`、`MINIO_*` | 本机端口、数据库和私有文档桶。`APP_PORT` 默认 `18085`，导入脚本和前端代理可读取该项。 |
| `CHAT_*`、`EMBEDDING_*` | 模型地址、请求路径、模型名和凭据。聊天超时默认 `35s`，向量索引按模型键区分。 |
| `HARNESS_DEMO_ENABLED`、`DEMO_*_PASSWORD` | 本地演示身份与初始化密码。实际密码在本机的 `.env` 管理。 |
| `RULE_HINTS_ENABLED` | 候选规则提示开关。正式数值及生效范围由负责人审阅发布。 |
| `KNOWLEDGE_SYNC_*` | 可选目录同步服务的来源、目标项目、账号、资料类型、扫描间隔和发布方式。 |

[Compose 配置](compose.yaml) · [应用配置](agent-app/src/main/resources/application.yml)

<details>
<summary><strong>配置本地资料目录增量同步</strong></summary>

在工作台创建项目 `rag-sync-demo`，或选用自己的演练项目。创建 `data/knowledge-sync` 目录，把下列选项写入本机 `.env`。同步服务的账号要有目标项目编辑权限，自动发布参考资料还需要负责人权限。

```dotenv
KNOWLEDGE_SYNC_HOST_DIR=./data/knowledge-sync
KNOWLEDGE_SYNC_SOURCE=warehouse-reference
KNOWLEDGE_SYNC_PROJECT=rag-sync-demo
KNOWLEDGE_SYNC_USER=demo-owner
KNOWLEDGE_SYNC_PASSWORD=replace-with-configured-owner-password
KNOWLEDGE_SYNC_AUTHORITY=APPROVED_REFERENCE
KNOWLEDGE_SYNC_AUTO_PUBLISH=true
KNOWLEDGE_SYNC_INTERVAL_SECONDS=10
```

```bash
docker compose --profile knowledge-sync up -d knowledge-sync
docker compose logs --tail 40 knowledge-sync
```

在目录保存 `北仓调度回执.md`，正文写「在测试环境中，北仓调度回执保留 32 分钟。」索引并发布后提问回执保留时长。把 32 改为 47 再问，对照版号和旧时点答案。同步按文件哈希识别变化，同一来源同一路径走同一文档的新版。正式规则可用 `OFFICIAL_POLICY` 与 `KNOWLEDGE_SYNC_AUTO_PUBLISH=false`，待负责人核对后发布。 [同步配置与实测](docs/KNOWLEDGE_SYNC.md)

</details>

## 样例资料

| 数据集 | 内容与用途 | 入口 |
| --- | --- | --- |
| Wikimedia Growth | **20 份**公开来源摘要。A 添加链接 6 份，B 添加图片 9 份，GLOBAL 共享 5 份。清单保留来源链接、小节和可入库正文，用于首次演示和基线对照。 | [语料清单](data/public-knowledge-corpus.json) |
| Growth 补充材料 | 项目概况与历史里程碑、桌面实验中的正式预期与观测、新旧试点版本。冲突和更新的本地结构化规则用 `FLAG` 记录，可追溯到公开资料。 | [概况](data/growth-project-context.json) · [冲突](data/growth-desktop-gate-evidence.json) · [更新](data/growth-version-update-evidence.json) |
| 澄舟零售科技 | 虚构业务资料。按门店优惠券、冷链预警和商家结算测试编号路由、OCR、时态、冲突、隔离和跨文档取证。原资料包包含 **38 份原件**与 **74 个用例、82 轮**。 | [项目路由配置](data/chengzhou-routing.json) · [接入及实测报告](docs/evaluation/CHENGZHOU-LIVE-TEST.md) |
| 平台交付与 GitOps | Kubernetes、Argo CD 和 OpenGitOps 的公开资料，用来更换业务领域和项目实体后复用同一条问答链路。 | [语料清单](data/portability-platform-gitops.json) · [跨领域复测](docs/evaluation/runs/harness-rag-v11-portability-latest.json) |
| Growth 评分用例 | 固定问题、预期事实、状态与引文约束，供对照脚本读取。评分数据留在评测侧。 | [用例定义](data/final-evaluation.json) |

Growth 与 GitOps 的公开语料可直接从本仓库导入。重跑澄舟整套评测需要另外准备原始样例资料包和本地验收账号。仓库提供澄舟的运行记录、逐例截图、路由配置和评分。

添加 Growth 项目概况样例时，可以执行 `python scripts/import_knowledge_corpus.py --corpus data/growth-project-context.json`。上传自己的资料可从「知识库」创建版本，确认索引状态为 `READY` 后送审并发布。支持 PDF、Word、Markdown、TXT 和常见 PNG/JPEG 图片，单文件上限 20 MiB。主应用容器带 Tesseract，用于扫描件与图片中的文字识别。 [文件接入与证据定位](docs/knowledge-control-plane.md#文件预处理)

## API 快速参考

本机演示用 HTTP Basic 认证。以下 PowerShell 7 示例提示输入 `demo-other` 的本地密码，并输出本轮状态、文本和引用。

```powershell
$base = 'http://127.0.0.1:18085'
$credential = Get-Credential -UserName demo-other -Message '输入本地 B 项目读者密码'
$auth = @{ Credential = $credential; Authentication = 'Basic'; AllowUnencryptedAuthentication = $true }
$body = @{
    question = '添加图片在 2021 年 11 月底实际上线了吗？覆盖哪些站点和账号？'
    projectKey = 'B'
} | ConvertTo-Json

$result = Invoke-RestMethod @auth -Method Post -Uri "$base/api/agent/ask" -ContentType 'application/json; charset=utf-8' -Body $body
$result | Select-Object taskId, status, asOf, publicationRevision, answer
$result.citations | Select-Object title, versionNo, anchor, originalUrl
Invoke-RestMethod @auth -Uri "$base$($result.eventsUrl)"
```

| 方法与路径 | 用途 |
| --- | --- |
| `POST /api/agent/ask`、`POST /api/agent/ask/stream` | 同步问答或 SSE。请求含 `question`，可选 `projectKey`、`asOf`、`ruleKey`。会话请求可带 `conversationId` 和 `expectedTurn`。 |
| `POST /api/agent/conversations`、`GET /api/agent/conversations/{conversationId}` | 创建会话或读取已有轮次。 |
| `GET /api/agent/tasks/{taskId}`、`GET /api/agent/tasks/{taskId}/events?after=0` | 查询任务结果并按已持久化序号补读执行事件。 |
| `POST /api/agent/tasks/{taskId}/clarify` | 提问人用 `expectedVersion` 与补充文本或项目范围继续任务。 |
| `GET /api/agent/followups`、`POST /api/agent/tasks/{taskId}/decision` | 负责人读取待办，提交确认、驳回或请求补资料。 |
| `POST /api/agent/tasks/{taskId}/feedback` | 原提问人提交反馈，附 `answerVersion`、类型和可选证据。 |
| `POST /api/documents`、`POST /api/intakes` | 上传已知项目文档，或接收待归属资料。 |
| `POST /api/evaluation/cases`、`GET /api/evaluation/regressions` | 登记回归用例，按项目和 `publicationRevision` 查询发布后的结果。 |

澄清、确认与反馈请求头使用 `Idempotency-Key`。应用按任务归属及当前项目权限检查读取、原件下载和修改操作。

## 运行记录与测评

### Growth 三组对照

R114 使用 **同一批 14 个用例、同一个冻结知识修订和同一聊天模型**。直接模型只收到问题和已知范围。单次 RAG 按权限做一次混合检索再生成。Harness 走正常问答 API，包含适用的补检、澄清、规则查询和确认恢复。

| R114 指标 | 直接模型 | 单次混合 RAG | 完整 Harness |
| --- | ---: | ---: | ---: |
| 回答与预期状态 | 2/14 | 10/14 | **14/14** |
| 引用准确 | 0/10 | 6/10 | **9/10** |
| 项目隔离 | 12/14 | 14/14 | 14/14 |
| 历史版本判断 | 0/5 | 3/5 | **5/5** |
| 澄清与原任务恢复 | 0/1 | 0/1 | **1/1** |
| 冲突确认与恢复 | 0/1 | 0/1 | **1/1** |
| 耗时 P50 | 587 ms | 858 ms | 2,133 ms |
| 耗时 P95 | 1,731 ms | 2,248 ms | 15,158 ms |

「回答与预期状态」含有据回答、预期的权限阻断和缺证结局。项目隔离指标包括是否正确处理越权题。延迟包含适用的澄清和确认 API 往返，回放由脚本即时提交人工动作。14 题足以复核这次运行，每个快照的质量和耗时应和当批记录一起解读。早期 R27 的 Harness 复测为回答 **13/14**、引用 **9/10**、版本 **5/5**。 [R114 原始结果](docs/evaluation/runs/harness-after-planning-r114.json) · [R27 方法与结果](docs/evaluation/FINAL-ACCEPTANCE.md)

### 澄舟整套复测

同一套 **74 个用例、82 轮**，比较项目路由、任务恢复、规则冲突判定以及编号取证和 OCR 改动前后的输出。严格通过要求**状态、事实与引用同时符合预期**。

| 指标 | 改造前 | 第一轮复测 | 加入编号取证和 OCR 后 |
| --- | ---: | ---: | ---: |
| 状态符合预期 | 20/82 | 52/82 | 55/82 |
| 严格通过 | 5/82 | 10/82 | 11/82 |
| 非必要的选项目追问 | 55 | 15 | 15 |
| 直接权限探针 | 5/5 | 5/5 | 5/5 |
| 宁波短信审批冲突进入确认 | 0/2 | 2/2 | 2/2 |

剩余问题集中在跨文件拼合事实、金额和时点计算，以及 OCR 后的原文字段核对。例如青禾结算批次需要同时找到提交时间、审批规则和工作日历，目前还没有稳定聚齐。 [澄舟复测分析](docs/evaluation/CHENGZHOU-RAG-RETEST.md) · [逐项评分](docs/evaluation/runs/chengzhou-rag-final/score.json)

### 运行记录索引

| 能力 | 记录中的行为 | 原始记录 |
| --- | --- | --- |
| 真实冲突与转人工 | 同一个问题同时引用 5 分钟和 8 分钟批准件，生成项目负责人待办。 | [规则确认](docs/evaluation/runs/policy-review-demo.json) |
| 多轮对话 | 「那用了多久？」继承有权访问的告警编号。新会话遇到同一短问会要求补充对象。 | [多轮轨迹](docs/evaluation/runs/multiturn-v1.json) |
| 可核验的时间计算 | 冷链报警从 09:12 到 09:23，程序以两个原文时间核算为 11 分钟，并核对 15 分钟时限。 | [时长实测](docs/evaluation/runs/chengzhou-deployed-duration.json) |
| 任务恢复 | 澄清及冲突任务保留原任务 ID，应用重启后仍可处理。记录保留证据和事件顺序。 | [交互与恢复](docs/evaluation/runs/interaction-final.json) |
| 反馈与发布回归 | 桌面试点结构化值由 `0 FLAG` 更新为 `1 FLAG`。R28 与 R29 各两条回归，共 4 条通过。 | [发布闭环](docs/evaluation/runs/feedback-regression-final.json) |
| 目录同步 | 实测 8 项检查通过。文件从 32 分钟改为 47 分钟，历史查询仍可回到旧值。 | [目录同步](docs/evaluation/runs/knowledge-sync-v1.json) |
| 更换业务语料 | 同一入口覆盖 GitOps 项目介绍、版本保留、回滚、共享原则、缺配置和权限边界。 | [跨领域复测](docs/evaluation/runs/harness-rag-v11-portability-latest.json) |

### 重跑评测

以下为有模型配置且 Compose 已就绪时的 PowerShell 7 示例。隔离实例用新数据库和新对象桶，端口 `18087`。数据库名、桶名和容器名应选当前环境未占用的名称。脚本读入相同的本机演示凭据。

```powershell
docker compose exec -T postgres sh -c 'createdb -U "$POSTGRES_USER" knowledge_harness_replay'
docker compose run -d --name knowledge-harness-replay --no-deps -p 127.0.0.1:18087:8080 -e DATABASE_URL=jdbc:postgresql://postgres:5432/knowledge_harness_replay -e MINIO_BUCKET=knowledge-documents-replay app
```

待 `http://127.0.0.1:18087/actuator/health/readiness` 返回 `UP`，再执行以下步骤。评测期间保持知识修订固定。

```powershell
$env:APP_PORT = '18087'
$env:PYTHONUTF8 = '1'
python scripts/import_knowledge_corpus.py
python scripts/verify_phase4.py --restart-container knowledge-harness-replay --report agent-app/target/replay-interaction.json
python scripts/verify_phase5.py --report agent-app/target/replay-feedback.json
$revision = (Get-Content agent-app/target/replay-feedback.json -Raw | ConvertFrom-Json).publication.revision
python scripts/evaluate_final.py --label replay --revision $revision --report agent-app/target/replay-benchmark.json
```

`evaluate_final.py` 从宿主机直接调用模型跑两条基线，并通过应用 API 跑 Harness。若宿主机访问模型的地址和容器不同，可设置 `EVAL_CHAT_BASE_URL`。完成三组对照后，可在隔离环境中运行 `python scripts/verify_portability.py --report agent-app/target/replay-portability.json`。使用 `Remove-Item Env:APP_PORT` 恢复 PowerShell 当前会话的默认目标。 [完整评测步骤](docs/evaluation/FINAL-ACCEPTANCE.md#复现)

## 开发与测试

| 操作 | 命令 |
| --- | --- |
| Java 验证 | Windows `.\mvnw.cmd verify`，macOS/Linux `sh ./mvnw verify`。 |
| 本地前端 | 启动后端后，在 `frontend/` 执行 `npm ci` 和 `npm run dev`。Vite 将 `/api` 和 `/actuator` 代理到后端。 |
| 生产前端构建 | 在 `frontend/` 执行 `npm ci` 和 `npm run build`。Docker 构建将产物打入应用镜像。 |
| 日志与就绪 | `docker compose logs --tail 100 app`，再访问应用的 `/actuator/health/readiness`。 |

本机直接跑 Java 时，先用 Compose 启动 PostgreSQL、MinIO 等所需依赖。释放应用端口后，在项目根目录运行 `java -jar agent-app/target/agent-app.jar`。应用从根目录加载本机 `.env`，直接运行的 Maven 构建可配合 Vite 开发服务器使用。若在宿主机运行应用，本地模型地址应从容器的宿主机别名改为宿主机可直接访问的地址。

启用基础设施集成测试时，设置 `HARNESS_INFRA_TEST=true`，将 `DATABASE_URL` 和 `MINIO_BUCKET` 指向隔离数据库与桶，准备好可运行迁移的数据库账号，再执行 Maven 验证。集成用例会创建样例文档。需要逐步排查时，可以先验证就绪，再看文档版本是否 `READY` 且已发布，最后核对选用项目、查询时点和真实模型。 [技术栈与运行依赖](docs/architecture/TECH_STACK.md)

### 启动和问答排查

| 现象 | 检查位置 |
| --- | --- |
| Maven Wrapper 下载失败 | `MVNW_REPOURL` 用于指定 Wrapper 发行包镜像，例如 `https://maven-central.storage-download.googleapis.com/maven2`。本机 Maven 依赖镜像在 `settings.xml` 配置，Docker 构建的 Maven 依赖镜像则用 `MAVEN_MIRROR_URL`。 |
| 界面加载后登录失败 | 检查 `HARNESS_DEMO_ENABLED`、三个密码的字节长度，以及是否沿用已初始化的数据库卷。 |
| 问答模型调用失败 | 核对容器看到的模型地址、路径和已安装模型。使用宿主机地址时，分别确认容器能连接模型，以及评测脚本在宿主机能连接模型。 |
| 上传成功却搜不到 | 打开知识库版本详情，检查解析、索引、审批和业务生效时间。再核对当前账号与查询指定的项目。 |
| 发布后回归列表为空 | 确认已登记与该文档关联的用例，并在回归页筛选本次发布的实际修订号。 |

提交到公开仓库时，保留 `.env.example`、受控样例和可公开的运行记录。`.env`、本地账号文件、同步目录及构建输出属于本地运行环境。公开赛题附件或资料包前，确认对应材料允许公开分发。 [Git 忽略配置](.gitignore)

## 演进规划

| 阶段 | 接下来交付什么 | 如何验收 |
| --- | --- | --- |
| 质量修复 | 跨文件关键字段补检、OCR 原文字段复核、费用与时长计算的证据校验。优先复现青禾结算批次等已有失败样例。 | 固定 82 轮复跑，逐题记录严格通过率、引文准确率和非必要追问变化。保留权限与历史规则的对照题。 |
| 单团队试点 | 接入企业身份与文档权限来源，测试撤权、客户端断线、任务幂等和备份恢复。由项目负责人维护正式规则和待办，团队管理员维护共享知识。 | 演练换网、刷新和并发更新。复核撤权后在检索、历史、原件下载和模型输入中的生效情况。 |
| 扩大部署 | 测量在线问答与索引、回归并行时的容量和成本，再决定是否独立部署 worker。 | 记录 P95、队列最长等待、回归失败和每次成功回答的模型用量，演练数据库及原件联合恢复。 |

当前结果基于单机原型、公开 Growth/GitOps 资料及虚构澄舟场景。企业 SSO、来源级权限同步与生产并发容量属于试点验收范围。 [团队版设计与验收条件](docs/architecture/ENTERPRISE_HARNESS.md) · [架构决策](docs/architecture/DECISIONS.md)

## AI 辅助与本人贡献

参赛者提供业务目标、架构取舍、试用反馈与验收方向。Codex 辅助实现、测试、故障定位和文档整理。公开资料、模型配置和实测记录见上文。 [参赛贡献说明](docs/SUBMISSION.md#ai-辅助与本人贡献)
