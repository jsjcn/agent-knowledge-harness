# 知识控制平面

[启动与测试](../README.md) · [架构总览](architecture/ARCHITECTURE.md)

上传后，PostgreSQL 将文档版本登记为待处理。后台任务从 MinIO 读取原文件，解析、切分，同时生成中文关键词和 1024 维向量。版本达到 `READY` 后，编辑者送审，负责人按有效期发布。只有已发布且在查询时刻适用的资料进入搜索结果。

知识库有两个入口。已知归属用「上传资料」建立草稿。归属不确定时打开「资料接入与归属」，上传原件、核对解析预览和分类建议，再确认目标空间。

## 本地账号和可见范围

在 `.env` 配置 `HARNESS_DEMO_ENABLED=true` 以及三个样例密码 `DEMO_OWNER_PASSWORD`、`DEMO_ANALYST_PASSWORD`、`DEMO_OTHER_PASSWORD` 后启动应用。密码需为 12–72 个 UTF-8 字节。初次启动创建以下账号并保存 BCrypt 哈希。重复启动保留已有账号、密码和成员权限。

| 用户名 | 可见空间与权限 |
| --- | --- |
| `demo-owner` | GLOBAL 管理员，A、B 项目负责人，可以上传、送审、发布、归档与调整成员 |
| `demo-analyst` | GLOBAL 与 A 项目读者 |
| `demo-other` | GLOBAL 与 B 项目读者 |

开发环境的知识 API 使用 HTTP Basic。每次请求按当前启用账号及成员关系检查权限。对项目范围传入 `projectKey=A` 可查 A 加 GLOBAL，省略项目参数时查 GLOBAL。访问无权项目返回 404。读者只能看到已批准版本的元数据和原文，搜索还要满足业务生效时间。

## 公开资料

选用 Wikimedia Foundation Growth 产品团队的公开材料。添加链接与添加图片均由同一个团队负责，面向新人首页的建议编辑。两个项目各有自己的设计、发布、规则和协作记录。 [Growth 团队项目目录](https://www.mediawiki.org/wiki/Growth/en)

[语料清单](../data/public-knowledge-corpus.json)保存中文摘要、资料类型、原始链接、原文小节和核验日期。来源明确的计划、发布或实验日期记录在各自的资料中。在 API 的 `asOf` 参数中，日期用于判断本地版本当时是否对检索开放。本批资料从 2026-11-28 起可检索，项目历史由证据正文中的事件日期说明。

| 空间 | 数量 | 资料与适用场景 |
| --- | ---: | --- |
| A | 6 | 添加链接的立项、用户指南、首轮上线、第二版变更、实验分析和交付工单。 |
| B | 9 | 添加图片的项目进度、整篇和章节规则、社区纪要和讨论原帖、用户研究、上线计划、章节试点和交付工单。 |
| GLOBAL | 5 | 团队项目目录、试点社区职责、配置权限、共同社区反馈、同周的两个项目发布记录。 |

启动本机服务并配置本地账号后运行以下命令。重复运行沿用同一版本。脚本通过 API 上传、等待索引、送审和发布，再逐份检查搜索结果和原始来源。

```powershell
python scripts/import_knowledge_corpus.py
```

| 业务问题 | 可核对的证据 |
| --- | --- |
| 一项任务会给多少条建议？ | 添加链接指南写明每项任务提供 2–10 条链接供核对，并有站点级上限配置。添加图片指南写明每篇候选条目提供一张图片供核对。 [链接指南](https://www.mediawiki.org/wiki/Help:Growth/Tools/Add_a_link/en) · [图片指南](https://www.mediawiki.org/wiki/Help:Growth/Tools/Add_an_image/en) |
| 2021 年添加图片是计划上线，还是已经上线？ | 11 月 23 日周报记录三站点的预定上线。项目页确认 11 月 29 日在这三个站点覆盖 40% 的移动端账户。 [团队周报](https://www.mediawiki.org/wiki/Growth/Growth_team_updates/2021) · [项目进度](https://www.mediawiki.org/wiki/Growth/Personalized_first_day/Structured_tasks/Add_an_image/en#Current_status) |
| 条目已经有图，还能参加添加图片任务吗？ | 要看任务类型。整篇添加针对无图条目。章节添加可以向已有图片的条目补充无图章节，且入口取决于站点。2023 年 6 月周报确认章节任务已经在四站点试点发布。 [图片指南](https://www.mediawiki.org/wiki/Help:Growth/Tools/Add_an_image/en) · [团队周报](https://www.mediawiki.org/wiki/Growth/Growth_team_updates/2023) |
| 添加链接首轮有一半还是 40% 的新人拿到新任务？ | 周报对比了两种新人任务。正式实验把全部样本分为三个组，20% 为未获得 Growth 功能的对照组，其余样本在新旧任务中均分。按全部样本计算是 40%，在两种任务组之内是 50%。 [首轮周报](https://www.mediawiki.org/wiki/Growth/Growth_team_updates/2021) · [实验报告](https://www.mediawiki.org/wiki/Special:MyLanguage/Growth/Personalized_first_day/Structured_tasks/Add_a_link/Experiment_analysis,_December_2021) |
| 某个站点今天把任务上限配成了多少？ | 本批资料包含配置权限和配置入口。实际值需要可核对的站点配置记录及其时间。 [社区配置文档](https://www.mediawiki.org/wiki/Help:Community_Configuration) |

团队的公开讨论、周报和工单属于可核验的协作记录。项目空间和账号权限由本地部署配置，用来测试 A、B 和共享空间的检索隔离。导入脚本验证检索与权限，表中的问题供后续 Agent 问答评测使用。

## 上传自己的资料

以下命令使用 PowerShell 7，在本机服务运行时操作。将路径换成需要录入的 PDF、Word、Markdown、TXT 或 PNG/JPEG 文件。

```powershell
$base = 'http://127.0.0.1:18085/api'
$credential = Get-Credential -UserName demo-owner -Message '输入 .env 中的负责人密码'
$auth = @{ Authentication = 'Basic'; Credential = $credential; AllowUnencryptedAuthentication = $true }
$upload = Invoke-RestMethod @auth -Method Post -Uri "$base/documents" `
  -Headers @{ 'Idempotency-Key' = [guid]::NewGuid().ToString() } `
  -Form @{ projectKey = 'A'; title = '退款规则'; authority = 'OFFICIAL_POLICY'; file = Get-Item './policy.pdf' }
$versionUrl = "$base/documents/$($upload.documentId)/versions/$($upload.versionId)"
Invoke-RestMethod @auth -Uri $versionUrl
```

版本详情包含 `ingestStatus`、候选规则和处理事件。确认 `READY` 后核对候选及原文，再送审和发布。

```powershell
$detail = Invoke-RestMethod @auth -Uri $versionUrl
if ($detail.version.ingestStatus -ne 'READY') { throw '文档仍在处理，请先查看版本状态' }
$detail.ruleCandidates
$candidateId = Read-Host '输入已核对的规则候选 ID'
Invoke-RestMethod @auth -Method Post -Uri "$versionUrl/submit"
$revision = (Invoke-RestMethod @auth -Uri "$base/knowledge/revision").revision
$publication = @{ expectedRevision = $revision; ruleVersionIds = @($candidateId) } | ConvertTo-Json
Invoke-RestMethod @auth -Method Post -Uri "$versionUrl/publish" -ContentType 'application/json' -Body $publication
Invoke-RestMethod @auth -Uri "$base/knowledge/rules/refund_period?projectKey=A"
```

上传重试使用同一 `Idempotency-Key`。已有文档的下一个版本在上传时附上 `documentId`。传入日期型的 `effectiveFrom` 或 `effectiveTo` 时，按 Asia/Shanghai 零点取值。发布区间左闭右开，省略开始日期时使用当前时刻。发布未来版本后，旧版继续服务到生效边界。回退可用已审批旧版再次发布，并提交新的有效期和当前修订。

## 项目简称与编号

项目负责人可通过 `PUT /api/projects/{projectKey}/routing` 配置项目在问答里使用的名称和对象编号。请求体支持三个列表。已有项目使用空配置时，继续按显示名和显式选择处理。

~~~json
{
  "aliases": ["新人上手", "产品引导"],
  "identifierPrefixes": ["GUIDE-"],
  "identifiers": ["AREA-01"]
}
~~~

简称用于识别项目。精确编号用于定位项目，适合门店号、点位号等实体。为工单、告警或交易等记录配置前缀时，系统还会要求引用对应编号的原始记录，并在缺记录时说明需补什么。相同编号可以登记到多个项目，范围不清楚时会保留选择。账号只会按自己的项目权限取证。接入另一套资料时，在同一接口写入该项目的配置。

## 主要接口

| 操作 | 方法与路径 |
| --- | --- |
| 查看可见空间 | `GET /api/projects` |
| 项目负责人查看或调整成员 | `GET /api/projects/{projectKey}/members`，`PUT /api/projects/{projectKey}/members/{subject}`，请求体为 `role` 和 `enabled` |
| 上传/查询版本 | `POST /api/documents`，`GET /api/documents/{documentId}/versions`。上传可附 `sourceUrl`、`sourceLocator`、`sourceRole`。 |
| 查询详情、分片、原文 | `GET /api/documents/{documentId}/versions/{versionId}`，或继续加 `/chunks`、`/file` |
| 审核与发布 | 版本地址加 `/submit`、`/reject`、`/publish`、`/archive`，使用 `POST`。发布与归档带 `expectedRevision`，发布可附 `ruleVersionIds` 和 `feedbackIds`，自动为受影响的已登记用例入队回归。 |
| 提议结构化规则 | 版本地址加 `/rules`，使用 `POST`，请求体为 `ruleKey`、`amount`、`unit`、`sourceChunkId`。项目负责人可用 `allowGlobalFallback` 允许同键同单位的 GLOBAL 规则回退 |
| 关键词、向量和混合检索 | `GET /api/knowledge/search`，参数为 `query`、`projectKey`、`mode=KEYWORD`、`VECTOR` 或 `HYBRID`，可选 `asOf` 和 `limit` |
| 查已发布规则 | `GET /api/knowledge/rules/{ruleKey}`，参数为 `projectKey`、`asOf` |

## 解析与 Embedding

- 解析支持带文本层的 PDF、Word DOCX/DOC、UTF-8 Markdown/TXT，单文件上限 20 MiB。证据保留 PDF 页码、Word 正文段落或文本行号。无法提取文本的文件记为 `INVALID_DOCUMENT`。
- 规则注册表支持带单位的数值规则。用 `/rules` 将任意合法规则键和数量绑定到同版本片段。`harness.ingest.rule-hints` 由部署者按需要配置规则键、单位和文书匹配式，默认候选模板为空。正式规则由负责人从 `OFFICIAL_POLICY` 资料显式选择后发布。`PLAN`、`PROPOSAL` 和 `OBSERVATION` 可以通过资料的明确来源角色接入。
- `EMBEDDING_MODE=mock` 用确定性的词项哈希向量跑通索引与检索。配置 `openai`、`EMBEDDING_API_KEY` 及支持 1024 维的模型后，Spring AI 调用指定的 OpenAI 兼容接口。此模式会向配置的服务发送文档片段和向量查询。索引按模型键区分，切换模型后既有关键词索引仍可使用，向量检索需要用新模型重新入库和发布。

混合检索在同一项目、修订和业务时间下融合关键词和向量排名。Agent 用可追溯片段作答，回答和事件接口见 [运行时工作流](architecture/AGENT_WORKFLOW.md)。

## 资料接入与治理

沿用 Spring Boot、PostgreSQL 和 MinIO。待归属资料先保存原件并预处理，确认后复用解析结果生成草稿。项目或团队共享、资料来源角色、审批与业务有效期各有独立字段。

```mermaid
flowchart LR
    Upload[待归属上传] --> Parse[预处理并保存原件]
    Parse --> Suggest[可信映射或模型建议]
    Suggest --> Review[人工确认空间与来源角色]
    Review --> Draft[在指定空间创建草稿]
    Direct[已知归属的直接上传] --> Draft
    Draft --> Index[索引正文与原文锚点]
    Index --> Publish[负责人审核与发布]
    Publish --> Query[按项目和业务时点取证]
    Publish --> Regression[按知识修订运行回归]
```

### 知识分区与归属

- 项目空间使用稳定项目键。项目成员角色同时约束检索、文档、原件和引用。团队通用知识需要显式选择团队共享空间。
- 待归属记录只开放给上传者和指定审核人。审核人须拥有上传者可见的至少一个空间的发布权，确认时只可选择这样的空间。入库时重新核对权限，并记录确认人、时间和备注。发布前，常规问答和搜索不会引用草稿。
- 管理员可在「设置信任来源」登记来源标识、可信上传账号和目的空间。只有对应登录身份提交相同标识且保留目标编辑权时，系统才给出映射建议。
- Spring AI 根据标题和前 12 个解析片段判断实质涉及哪些项目，候选空间至多 50 个。只有单一有效项目及有效证据编号才会显示内容建议。模型弃权、不可用或返回多项目时仍可人工确认。若部署使用远程聊天模型，该模型会收到用于分类的预览。
- 文件接入和确认支持幂等重试。通过确认 API 带入同一空间的 documentId 可以接续已有版本。直接上传仍可用于已知归属的资料。

### 审批与时效

| 内容 | 问答如何使用 |
| --- | --- |
| 当前正式规则 | 负责人从正式资料中选择规则候选并发布。规则值、单位和锚点随版本保存，查询时校验适用项目与业务时间。 |
| 历史事实或规则 | 按查询时点回查历史版本。项目进展采用原文事件日期，知识发布修订服务于回溯与回归。 |
| 待确认变化 | 计划、提议和观察各有来源角色。获准发布后可作为同类事实的证据，正式规则发布会拒绝这些角色。 |
| 已批准待生效 | 到生效时点切换，之前的查询继续按当期版本取证。 |

### 文件预处理

| 格式 | 原文定位 |
| --- | --- |
| Markdown / TXT | Markdown 用 CommonMark 保留标题层级、列表、表格、围栏代码块及原文件行号。TXT 按段落保留行号。 [CommonMark Java](https://github.com/commonmark/commonmark-java#source-positions) |
| PDF | PDFBox 提取文字页，缺少可读文本的扫描页由 Tesseract 识别。混合 PDF 按页选择提取方式。引用保留页码，OCR 页另有区域和置信度。 [PDFBox FAQ](https://pdfbox.apache.org/3.0/faq.html) |
| PNG / JPEG | Docker 镜像自带中英文 OCR。预览与发布后引用都保留识别区域、像素尺寸和置信度，原文件可下载核对。 [Tesseract TSV](https://tesseract-ocr.github.io/tessdoc/Command-Line-Usage.html#tsv-output) |
| DOC / DOCX | DOC 保留段落。DOCX 保留标题、段落和表格行。 |

上传上限 20 MiB，OCR 单图最多 2000 万像素，每份 PDF 最多处理 8 个扫描页。同页含可读文字层与待识别图像、Markdown 外链图片、群聊连接器、自动按项目拆分和来源 ACL 同步暂未接入。涉及原始受众权限或 OCR 金额、数量时，在确认页下载原件核对。

### 回归

端到端脚本采用 Kubernetes 和 Argo CD 官方资料。PNG、JPEG、扫描 PDF 和 Markdown 是官方材料的测试转制件。规则审批日期和账号权限是隔离实例的测试设置。 [Kubernetes Deployment 文档](https://kubernetes.io/docs/concepts/workloads/controllers/deployment/#revision-history-limit) · [Argo CD 官方概览](https://argo-cd.readthedocs.io/en/stable/#what-is-argo-cd)

将应用指向空的测试数据库和独立对象桶，开启本地样例账号与真实聊天模型。安装 Pillow 和 PyMuPDF，在 PowerShell 指定测试应用端口后运行。可省略 --require-model 以只验证治理和预处理。提供 --cjk-font 时另外检查中英文混排图片的标题、规则数值和图像区域。

```powershell
$env:APP_PORT = '18087'
python scripts/test_document_intake.py --font C:\Windows\Fonts\arial.ttf --cjk-font C:\Windows\Fonts\msyh.ttc --require-model
```
