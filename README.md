# Knowledge Agent Harness

这是一个面向多项目产品与运营团队的知识问答工作台。规则和业务记录散落在文档、群聊和工单中，成员需要知道某条信息属于哪个项目、在何时适用、原文在哪里。Agent 按权限和查询时间取证，提供带出处的答案。范围不清时请提问人确认，缺记录时补查，现行规则冲突时交负责人裁定。演示与测评使用一套自建的澄舟零售科技资料包。

[参赛提交稿（PDF）](output/pdf/knowledge-agent-harness-submission.pdf) · [在线阅读](docs/SUBMISSION.md) · [架构与工作流](#架构与工作流) · [快速启动](#快速启动) · [演示](#演示) · [验收截图](#赛题验收截图) · [关键-prompt-与配置](#关键-prompt-与配置) · [样例资料](#样例资料) · [运行记录与测评](#运行记录与测评) · [演进规划](#演进规划)

## 架构与工作流

![Agent Harness 架构图。问答、授权检索、知识发布和回归在一个 Spring Boot 进程中运行，回归复用线上问答编排。](docs/images/harness-architecture.png)

后端采用模块化单体架构。图中间的 `AgentWorkflow` 用 Spring AI Alibaba StateGraph 编排问答。模型通过 JSON 提议意图、检索词和证据编号，Java 程序核对项目授权和候选集合，并按条件边调用下一步工具。右侧的检索组件在用户可读空间、业务时点和发布修订内查找原文。左侧的发布组件把知识变更和回归作业写入同一事务，再用变更前后的快照复跑线上问答流程。浏览器通过 REST 提问和提交回执，通过 SSE 接收执行事件。 [参赛报告](docs/SUBMISSION.md) · [项目代码](https://github.com/jsjcn/agent-knowledge-harness)

### RAG 的知识库和检索

上传的原件保存在 MinIO。后台按 PDF 页、Word 段落或表格行、Markdown 章节等提取正文，扫描页走 OCR。较长的正文块按最多 800 个字符分片，相邻长片重叠 80 个字符。每片记录所属空间、文档版本和原文位置。ICU 分词后的词项进入 PostgreSQL 全文索引，同一片段另存一份 bge-m3 生成的 1024 维向量。待索引就绪、版本审核发布后，相应权限范围内的用户才能检索。

提问时，先限定当前用户可见的空间、知识修订和业务有效期。全文和向量检索各取最多 30 片，按片段编号合并，用 RRF 累加两路名次分数。每份文档最多保留 3 片。工作流再按问题所需的来源类型筛选最多 14 片，供模型选择支持结论的原文。云栈报警用时补测调用原图 OCR 和值班手册，从 09:12 与 09:23 算得 11 分钟，再按 15 分钟时限判定未超时。 [报警用时实测](docs/evaluation/runs/chengzhou-deployed-duration.json)

### 每次问答怎么执行

![单项目问答工作流。主线取证并核验，范围不明时请提问人选项目，缺证时改写检索词，口径冲突时请负责人确认。](docs/images/harness-workflow.png)

三条分支分别解决不同的问题。项目指代不清时，只向提问人列出有权访问的项目。项目已确定、原文却缺少所问事实时，系统换词补查，最多两轮，没有新查询就提前结束。两条规定对同一对象同时生效且结论矛盾时，系统保存双方依据和业务检查点，等待负责人裁定，再恢复原任务。参赛报告第 3.2 节用澄舟运行记录展示了三条路径。 [参赛报告](docs/SUBMISSION.md#32-三类边界的运行结果)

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
| `demo-owner` | 本地负责人。创建澄舟测试项目、分配成员、发布文档、处理待办并查看回归。 |
| `demo-analyst` | 星桥闭环脚本会授予其测试项目的读取权限，用于提问与提交反馈。 |
| `demo-other` | 本地读者账号。整套澄舟评测由脚本另外创建七个测试身份。 |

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

### 3. 启动应用并准备澄舟资料包

```bash
docker compose up --build -d --wait
docker compose ps
curl --noproxy "*" -fsS http://127.0.0.1:18085/actuator/health/readiness
```

PowerShell 中可用 `curl.exe` 执行同一条就绪检查。看到 `{"status":"UP"}` 后，从仓库根目录解压 [澄舟资料包](data/chengzhou-test-pack.zip)。解压在根目录下得到 `05挑战赛_知识问答测试资料/`。打开 [本机工作台](http://127.0.0.1:18085/) 后用负责人账号登录。下方的闭环演示和整套评测都使用这一个资料包。

| 入口 | 默认地址 |
| --- | --- |
| 工作台及 API | `http://127.0.0.1:18085/` |
| 就绪检查 | `http://127.0.0.1:18085/actuator/health/readiness` |
| PostgreSQL | `127.0.0.1:15432`，数据库 `knowledge_harness` |
| MinIO | API `127.0.0.1:19000`，控制台 `http://127.0.0.1:19001/` |

Flyway 在启动时应用迁移，应用创建或检查私有文档桶。PostgreSQL 与 MinIO 使用命名卷。`docker compose logs --tail 100 app` 可查看启动、迁移和服务异常。`docker compose down` 停止服务并保留数据卷。启用可选 Redis 时，在 `.env` 设置 `COMPOSE_PROFILES=cache` 和 `REDIS_ENABLED=true` 后重新启动。 [Compose 配置](compose.yaml)

## 演示

### 先看星桥的发布闭环

脚本读取澄舟的星桥两份批准件，在本机创建独立的测试项目并发送同一个问题。第一次答 30 元。员工提交过期反馈，负责人发布新版后，答案变为 45 元。发布自动触发前后两次回归。

```powershell
python -B scripts/verify_chengzhou_feedback.py agent-app/target/chengzhou-feedback-loop.json
```

用 `demo-owner` 打开「待办与反馈」的「用户反馈」，选「澄舟 · 星桥发布回归」。从该条反馈点进「回归评测」，可以查看发布前后的知识快照、引用版本和金额。 [闭环原始记录](docs/evaluation/runs/chengzhou-feedback-loop.json)

![星桥发布回归的完整工作台，发布前与发布后均显示通过，展开项显示 45 CNY](docs/images/acceptance/chengzhou-feedback-workbench.png)

### 再看云栈冲突怎样交给负责人

澄舟的宁波 NB-01 仓点两份批准件同时生效，分别规定 5 分钟和 8 分钟后补发短信。工作台把两份文件一并列出，将任务转给负责人。图中可打开两份原件，也能看到任务已经进入待确认状态。 [冲突实测](docs/evaluation/runs/chengzhou-conflict-presentation.json)

![云栈短信升级规则发生冲突时的完整工作台](docs/images/acceptance/policy-conflict-workbench.png)

## 赛题验收截图

整套验收使用澄舟 74 个用例、82 轮提问。上面的两张图是完整的彩色工作台实拍。下表的逐题图由答复、引用和评分记录生成，包含失败和部分通过的轮次。

| 想核对什么 | 先看哪题 |
| --- | --- |
| 项目指代不明时先问用户 | Q071，同一个 HZ-01 可能指门店或冷库。 [截图](docs/images/acceptance/chengzhou/q071.png) |
| 已经明确项目，继续补查 | Q073，云栈监控截图还未入库，补查后仍缺签收记录。 [截图](docs/images/acceptance/chengzhou/q073.png) |
| 两份有效批准件结论不同 | Q018，5 分钟与 8 分钟同屏保留，转负责人确认。 [截图](docs/images/acceptance/chengzhou/q018.png) |
| 多份资料仍未拼出答案 | Q025，青禾单据预计哪天进入结算批次，实测未通过。 [截图](docs/images/acceptance/chengzhou/q025.png) |

### 澄舟 74 例截图

<details>
<summary>展开 Q001–Q074 的逐例截图</summary>

每张图包含该用例的所有轮次，并标明状态、事实、引用和严格评分。[澄舟逐轮评分](docs/evaluation/runs/chengzhou-rag-final/score.json)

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
{"statements":[{"text":"当时新领的星桥试点会员券最高减 45 元。","sources":[2]}]}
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

[下载澄舟零售科技测试资料包](data/chengzhou-test-pack.zip)。38 份虚构业务原件分属星桥优惠券、云栈预警和青禾结算三个项目。题库有 74 个用例共 82 轮、7 个测试身份与 6 个知识快照。解压后可从包内 `07_playbook/从员工的问题开始.md` 了解业务背景。

| 包内目录 | 用途 |
| --- | --- |
| `01_corpus/` | 把原件导入知识库。包含批准件、操作手册、告警截图、扫描 PDF、日历和邮件。 |
| `02_ingest/` | 记录项目、权限、有效期、版本替换关系、锚点与原件哈希。 |
| `03_questions/` | 向系统发送问题，声明身份、知识快照与会话轮次。 |
| `04_evaluator_only/` | 在评分端读取预期状态、答案要点与引用要求。 |

## API 快速参考

本机演示用 HTTP Basic 认证。先运行星桥发布闭环，再用以下 PowerShell 7 示例重问发布后的规则。命令读取闭环报告中的项目和查询时点。

```powershell
$base = 'http://127.0.0.1:18085'
$run = Get-Content -Raw -Encoding utf8 agent-app/target/chengzhou-feedback-loop.json | ConvertFrom-Json
$credential = Get-Credential -UserName demo-analyst -Message '输入本地演示账号密码'
$auth = @{ Credential = $credential; Authentication = 'Basic'; AllowUnencryptedAuthentication = $true }
$body = @{
    question = $run.question
    projectKey = $run.project
    asOf = $run.asOf
    ruleKey = $run.after.ruleFact.key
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

| 评分项 | 模型直接问答 | Harness 改造前 | Harness 复测 |
| --- | ---: | ---: | ---: |
| 处理状态符合预期 | 39/82 | 20/82 | 55/82 |
| 状态、事实与引用同时符合 | 0/82 | 5/82 | 11/82 |

三组使用同一套澄舟问题和评分条件。直接问答只向聊天模型提供问题、题目给定的范围和时间，以及此前的用户提问。两次 Harness 运行通过应用 API，以题库身份逐轮取证。直接问答有一轮没有产出可评分状态，总分母仍为 82。复测改善了项目定位和冲突处理。青禾结算这类需要串起多份材料的题，仍经常漏条件或引错来源。 [直接问答输出和评分](docs/evaluation/runs/chengzhou-direct-baseline.json) · [改造前评分](docs/evaluation/runs/chengzhou-local/score.json) · [复测评分](docs/evaluation/runs/chengzhou-rag-final/score.json) · [逐轮回答及节点记录](docs/evaluation/runs/chengzhou-rag-final/answers-native.jsonl)

### 重跑评测

在本机可写的测试实例运行。评测会创建测试账号、上传资料、分批发布并重放权限撤销。每次使用新的测试项目前缀和输出目录。首次运行前安装用于创建测试账号的依赖。

```powershell
python -m pip install bcrypt
Expand-Archive -LiteralPath data/chengzhou-test-pack.zip -DestinationPath .
python -B scripts/evaluate_chengzhou.py --prefix CZEVAL --report-dir agent-app/target/chengzhou-rerun --credentials agent-app/target/chengzhou-rerun-local-accounts.json --routing-hints data/chengzhou-routing.json --jobs 3
python -B scripts/score_chengzhou.py agent-app/target/chengzhou-rerun
$env:NO_PROXY = '127.0.0.1,localhost'
python -B scripts/evaluate_chengzhou_direct.py agent-app/target/chengzhou-direct.json --jobs 3
```

评测导入时仅从 `01_corpus/` 取资料。它按六个知识快照控制资料发布时间，原始答复、逐步事件与评分分别留档。配置了其他本地应用端口或数据库容器时，可用 `APP_PORT` 和 `--postgres-container` 指定。测试账号的本地凭证放在 Git 忽略的 `target/`。 [评测实现](scripts/evaluate_chengzhou.py) · [完整复测记录](docs/evaluation/CHENGZHOU-RAG-RETEST.md)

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

本页成绩来自单机原型上的澄舟资料包。企业 SSO、来源级权限同步与生产并发容量属于试点验收范围。 [团队版设计与验收条件](docs/architecture/ENTERPRISE_HARNESS.md) · [架构决策](docs/architecture/DECISIONS.md)

## AI 辅助与本人贡献

参赛者提供业务目标、架构取舍、试用反馈与验收方向。Codex 辅助实现、测试、故障定位和文档整理。公开资料、模型配置和实测记录见上文。 [参赛贡献说明](docs/SUBMISSION.md#ai-辅助与本人贡献)
