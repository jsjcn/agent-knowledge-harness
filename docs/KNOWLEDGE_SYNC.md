# RAG 知识库自动同步

配置一个目录和目标项目。把文件放进去，知识库会自动接收。原文件改了，系统给对应文档建新版。源文件移走后，允许自动发布的来源会按现有流程归档文档，当前搜索随之停止返回它。

```text
扫描来源目录 → 比对文件 SHA-256 → 上传新增或修改的文档
                                     ↓
                               切片、全文索引和向量
                                     ↓
                               索引就绪 → 送审或自动发布
                                     ↓
                      按生效时间切换 → 登记用例自动回归
```

## 和参考文章怎么对应

| 文章里的问题 | 本项目的实现 |
| --- | --- |
| 谁来发现文档改动？ | 可持续运行的目录同步任务默认每 10 秒扫一遍。配置中指定目录、项目和执行账号。 |
| 怎么知道改的是哪份文档？ | 来源 ID 加目录内相对路径是稳定标识。同步任务把它与知识库 `documentId`、最近的 `versionId` 和 SHA-256 一起保存在 SQLite。 |
| 内容变化怎么更新索引？ | 同一文档上传新版，整份文件重新切片和建索引。哈希相同的文件不会触发上传或重算向量。 |
| 什么时候切换？ | 新版索引就绪后进入现有发布流程。原来的发布事务负责在同一时间边界结束旧版、启用新版。旧原件和证据保留，支持历史查询和回退。 |
| 源文件下线怎么办？ | 连续两次成功扫描都看不到文件才确认删除。自动发布目录调用归档接口，审核目录在同步状态和日志中记录待处理，由负责人从知识库归档。目录整体不可读时跳过本轮删除。 |

使用文章的目录轮询、内容哈希和文档级增量思路，结合文中保留旧版本的发布方式。自动参考来源检查索引就绪后发布，已有回归作业在发布事务内入队；正式规则的发布由负责人审核。 [小林面试笔记 · RAG 知识库动态更新](https://xiaolinnote.com/ai/rag/19_dynamic_update.html)

## 在本地使用

在 `.env` 中配置下列项。目录路径相对 Compose 文件。账号需要有对应项目的编辑权限，自动发布还需要负责人权限。团队共享空间可填 `GLOBAL`。

```dotenv
KNOWLEDGE_SYNC_HOST_DIR=./data/knowledge-sync
KNOWLEDGE_SYNC_SOURCE=warehouse-reference
KNOWLEDGE_SYNC_PROJECT=rag-sync-demo
KNOWLEDGE_SYNC_USER=demo-owner
KNOWLEDGE_SYNC_PASSWORD=填写本机账号密码
KNOWLEDGE_SYNC_AUTHORITY=APPROVED_REFERENCE
KNOWLEDGE_SYNC_AUTO_PUBLISH=true
KNOWLEDGE_SYNC_INTERVAL_SECONDS=10
```

创建并选定目录，用已有项目或在工作台创建目标项目，然后启动可选服务。

```powershell
docker compose --profile knowledge-sync up -d knowledge-sync
docker compose logs --tail 40 knowledge-sync
```

在目录放入 Markdown、TXT、PDF、Word 或 PNG/JPG 文件。参考资料自动发布后，在工作台选择目标项目问文件里的问题。编辑文件再问一次即可验证更新。自动发布设置只适用于 `APPROVED_REFERENCE`。正式规则目录配置 `OFFICIAL_POLICY` 和 `false`，后台会建索引并送审，项目负责人可以从「知识库」进入文档版本发布或归档。

本机演练服务已接入 `data/knowledge-sync`，目标项目是「RAG 知识同步演练」。选择该项目后，可以问「按照北仓调度回执说明，测试环境里调度回执保留多少分钟？」当前文件和索引均已切换为 47 分钟。

## 重试和现阶段边界

- 同步状态保存在 Compose 的 `knowledge-sync-data` 卷。上传前保存请求标识和待传文件内容，服务中断后重传原请求。即使源文件在中断时又改了一次，也会先找回之前已接收的文档，再在同一份文档下录入新版本。
- 多个进程使用同一份同步状态时，由 SQLite 文件锁串行扫描。若发布时另一个人先更新了知识库修订，下次扫描会用当前修订重试。解析失败的新版保留错误信息，旧版仍按现有时间线提供服务。
- 每个服务配置对应一个来源目录和项目。移动或重命名文件会产生一个新增和一个删除，外部文档系统若提供不随文件名变化的文档 ID，可以复用现有上传和发布接口。
- 自动发布的目录适合来源可信的参考资料。目录读取面向小型内部资料集，每轮读取支持格式的文件并比对哈希。更大来源可以用外部变更列表和版本号缩小扫描量。

## 复测

本机已导入资料、启用模型与示例账号时，可重跑同一组端到端用例：

```powershell
python scripts/verify_knowledge_sync.py --output docs/evaluation/runs/knowledge-sync-v1.json
```

实测 8 项通过。持续运行的 Compose 服务也验证了只编辑源文件即可让问答从 32 分钟切换到 47 分钟，并保留 32 分钟的历史答案。两组已登记的发布前后回归都通过，自动归档后普通关键词、向量和混合检索均排除旧片段。所有测试文档放在独立的 `rag-sync-demo` 项目。 [实测记录](evaluation/runs/knowledge-sync-v1.json) · [目录同步任务](../scripts/sync_knowledge_directory.py)
