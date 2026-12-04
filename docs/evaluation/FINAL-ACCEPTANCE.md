# Knowledge Agent Harness 最终验收

2026 年 11 月 28 日。本报告依据赛题第 2 页和开发任务书第 9、13、14 节，记录 Phase 7 的业务验证、三组横向对照、优化复测和复现方法。

## 验收对应关系

| 赛题与任务书要求 | 实测结果与证据 |
| --- | --- |
| 启动、UI、存储 | Docker Compose 应用就绪，Vue 生产构建通过。浏览器实查登录、SSE、执行过程、引用下载、回归页和移动端权限。15 项 Java 测试全部通过，无失败或跳过。集成测试连接 PostgreSQL、pgvector、MinIO、Redis，验证迁移、向量距离查询、私有对象存储及缓存读写。 |
| 接入、治理与隔离 | Java 测试上传并解析 PDF 和 DOCX，检查分片、审核、版本切换及非法文件处理。另导入 20 份 Growth 公开资料，共享 5 份、项目 A 6 份、项目 B 9 份。验证关键词、向量和混合检索，A/B 互查时原文件、检索、问答与其他项目任务均受限。 |
| 有证据回答、规则和时效 | 浏览问题事实、具体引用段落和文件权限，查询历史版本、正式规则和失效时间。`actual-pilot` 验证上线记录与上线前计划的区分。`rollout-v1`、`rollout-v2`、`expired-window` 验证应用时间及版本。 |
| 澄清、补检、冲突、人工确认 | 项目未确定时先询问。澄清和确认各保留同一个 `taskId`，两类等待任务经应用重启后都可恢复。缺证用例执行两轮补检并进入补资料待办。实际观测与正式规则冲突时，负责人可要求补充资料、确认或驳回。 [首次确认并发布](runs/interaction.json) · [最终运行交互与事件](runs/interaction-final.json) |
| 反馈、知识更新和回归 | 同一个历史问题随发布从“仅支持移动网页”变为“桌面网页已部署”，正式规则值从 `0 FLAG` 变为 `1 FLAG`。用户反馈绑定原引用，最终发布 R29 解决该反馈。发布前 R28 和发布后 R29 各执行 2 条回归，4 条均通过。 [首次闭环 R27](runs/feedback-regression.json) · [最终闭环 R29](runs/feedback-regression-final.json) |
| 三组对照与优化复测 | 同一批 14 例分别运行直接模型、普通 RAG 和完整 Harness。每份记录含模型输出、实际通过项、延迟，以及适用时的引用与 Graph 状态。 [优化前 R27](runs/before-r27.json) · [复测 R27](runs/after-r27.json) |

## 数据与实验口径

数据取自 Wikimedia Growth 官方产品页、帮助页、周报、公开讨论、Phabricator 工单和生产变更记录。入库文字是标明出处及定位的中文摘要。冲突和版本更新中的 `FLAG` 是近似业务规则的本地结构化编码，操作者是本地验收账号。 [公开语料](../../data/public-knowledge-corpus.json) · [冲突语料](../../data/growth-desktop-gate-evidence.json) · [更新语料](../../data/growth-version-update-evidence.json)

| 组 | 实际调用路径 |
| --- | --- |
| Baseline A | 直接调用聊天模型，输入问题、已提供的范围与查询时点。没有检索、知识库引用或项目权限接口。 |
| Baseline B | 按同一用户权限执行一次混合检索，取最多 8 条片段，随后调用聊天模型生成答案和引用编号。权限拒绝由接口直接返回。 |
| Harness | 通过正常问答 API 执行 Graph，可补检、查正式规则、澄清、创建负责人待办并恢复任务。状态变更按测试脚本提交真实 API 操作。 |

三组使用相同用例、历史查询时点和聊天模型 `qwen2.5vl:7b`，本机模型 ID 为 `5ced39dfa4ba`。温度为 `0`，最大生成 token 数为 `320`。检索路径使用真实 `bge-m3:latest` 向量，模型 ID 为 `790764642607`。最终对照全程固定 R27，优化前后各执行 42 组结果，共 84 组。原始报告保存语料哈希、测试集哈希、聊天参数、镜像 ID 和证据选择代码哈希。 [评测用例与评分预期](../../data/final-evaluation.json) · [评测入口和基线 Prompt](../../scripts/evaluate_final.py) · [Harness 证据选择 Prompt](../../agent-infrastructure/src/main/java/cn/knowledgeharness/infrastructure/indexing/ChatConfiguration.java)

回答检查覆盖事实和预期状态，包含明确授权拒绝和证据不足等业务结果。引用检查核对相关原始出处、定位、正文和实际文件访问，并要求所有返回引用与该题直接相关。版本项同时检查实际回答和对应历史来源。发布前后用例按两次都通过计一组更新一致性。延迟计入脚本往返以及适用的澄清或确认 API 调用，人工回复由脚本立即提交。只有 14 个用例，P95 使用最近秩法，本次对应最慢项。

## 最终对照结果

| 指标 | 直接模型 | 单次检索 RAG | Harness 优化前 | Harness 复测 |
| --- | ---: | ---: | ---: | ---: |
| 回答正确 | 1/14 | 11/14 | 13/14 | 13/14 |
| 引用准确 | 0/10 | 5/10 | 8/10 | 9/10 |
| 项目隔离 | 12/14 | 14/14 | 14/14 | 14/14 |
| 版本判断 | 0/5 | 3/5 | 3/5 | 5/5 |
| 多轮澄清与恢复 | 0/1 | 0/1 | 1/1 | 1/1 |
| 冲突确认与恢复 | 0/1 | 0/1 | 1/1 | 1/1 |
| 更新一致性 | 0/1 | 1/1 | 0/1 | 1/1 |
| 非必要澄清 | 0/13 | 0/13 | 0/13 | 0/13 |
| 响应中的跨项目证据泄漏 | 0 | 0 | 0 | 0 |
| 混合检索次数 | 0 | 12 | 13 | 13 |
| 延迟 P50 | 500 ms | 552 ms | 1247 ms | 591 ms |
| 延迟 P95 | 845 ms | 1031 ms | 4684 ms | 2424 ms |

直接模型和普通 RAG 列采用同次最终复测，优化前的两组基线正确率分别同为 `1/14` 和 `11/14`。直接模型在两个越权输入上仍生成文本，因此隔离失败两例。该组未连接知识库，两例没有返回受限文档或引用。普通 RAG 和 Harness 双向拒绝访问。同一语料下，Harness 的复测尾部仍比一次 RAG 更慢，最慢项是含两轮补检的缺证问题。 [优化前原始结果](runs/before-r27.json) · [复测原始结果](runs/after-r27.json)

## 发现、修改、复测

1. 上线问题在旧版有时只引用上线前计划，有时把计划和实际发布一并列出。只匹配时间、功能和站点容易把拟议事件与已发生事件混在一起。复测要求引用实际部署记录，核对范围及覆盖比例。
2. 旧版正确找到“当时仅支持移动网页”的片段，却将这条明确的否定证据判成 `PARTIAL`，触发补检。复测要求直接给出有据结论，引用历史版本。 [闭环首次失败记录](runs/pre-update-defect.json)
3. 已选项目 B、只说“这个项目”和“建议任务”的隐含指代题仍会误判缺证。旧版答出每项一张候选图片，复测补检后仍未采用指南。拒绝推断避免了误套项目 A 的数量，但此例仍计失败。 [中间复测 R25](runs/after.json) · [最终复测 R27](runs/after-r27.json)

实际改动集中在通用证据选择和输出格式。模型先确定所问事实，再区分计划与实际事件、明确否定与真正缺证、项目通用规则与特定对象配置。Graph 和评测均从正式 API 运行。 [改动位置](../../agent-infrastructure/src/main/java/cn/knowledgeharness/infrastructure/indexing/ChatConfiguration.java)

这次样本来自一个团队的两个公开项目。评分以固定的业务事实、状态和引用断言为准，适合复现本地验收。语义更开放的问法、其他团队语料和规模化压力测试尚无实测覆盖。

## 复现

Compose 使用 `.env` 中的三个本机演示账号及真实模型配置。以下命令假定 PostgreSQL 和 MinIO 已就绪，应用镜像已构建，`knowledge_harness_replay` 为新建的独立数据库。测试桶由应用创建。Maven 集成测试同样使用独立数据库和桶。启动和真实模型配置见 [主 README](../../README.md)。

```powershell
docker compose exec -T postgres sh -c 'createdb -U "$POSTGRES_USER" knowledge_harness_replay'
docker compose run -d --name knowledge-harness-replay --no-deps -p 127.0.0.1:18087:8080 -e DATABASE_URL=jdbc:postgresql://postgres:5432/knowledge_harness_replay -e MINIO_BUCKET=knowledge-documents-replay app
Invoke-RestMethod http://127.0.0.1:18087/actuator/health/readiness
# 返回 UP 后运行用例
$env:APP_PORT = '18087'
$env:PYTHONUTF8 = '1'
python scripts/import_knowledge_corpus.py
python scripts/verify_phase4.py --restart-container knowledge-harness-replay --report docs/evaluation/runs/replay-interaction.json
python scripts/verify_phase5.py --report docs/evaluation/runs/replay-feedback.json
$revision = (Get-Content docs/evaluation/runs/replay-feedback.json -Raw | ConvertFrom-Json).publication.revision
python scripts/evaluate_final.py --label replay --revision $revision --report docs/evaluation/runs/replay-benchmark.json
```

`--revision` 使用闭环报告的 `publication.revision`。对照复测期间冻结知识发布，旧镜像和新镜像依次连接同一套测试数据。原运行机保留旧镜像标签 `knowledge-agent-harness/app:phase7-before`。在同一测试集中重复运行时，模型候选顺序和个别生成结果可能有波动，保留每一批的真实输出和镜像标识。

## 团队演进范围

当前证据覆盖单机原型、项目隔离和发布回归。团队试点阶段由项目负责人维护规则生效期与确认队列，由共享知识管理员处理过期资料和共享反馈，由平台主管负责备份、状态监控及恢复演练。质量巡检重点检查越权、来源失效、误用旧版本和无依据的具体数值。回退按新的发布修订执行，并自动运行相关回归。身份系统接入、多人并发压力和生产运维成本保留为团队演进计划。 [架构与演进规划](../architecture/ARCHITECTURE.md#7-从原型到团队工具)

赛题和验收方向由用户提供。Codex 辅助编写测试、调整证据选择 Prompt、执行实测和整理本报告。模型、开源组件和语料来源均随仓库记录。 [技术来源](../architecture/TECH_STACK.md)
