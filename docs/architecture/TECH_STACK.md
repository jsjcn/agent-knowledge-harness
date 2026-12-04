# 技术栈与兼容验证

[架构总览](ARCHITECTURE.md) · [架构决策](DECISIONS.md)

**核对日期 · 2026-11-28**

## 1. Phase 1 基线

| 组件 | 选型与版本 | 用法和当前验证程度 |
| --- | --- | --- |
| Java / Maven | Java 21 LTS、Maven 3.9.12 | 本机 JDK 21.0.9 已运行验证。Maven 3.9.12 临时下载并比对 Apache SHA-512，Phase 1 固化到 Wrapper。 [Spring Boot 3.5 系统要求](https://docs.spring.io/spring-boot/3.5/system-requirements.html) |
| Spring Boot | `org.springframework.boot:spring-boot-starter-parent:3.5.16` | 使用 Boot parent 管理 JDBC、Jackson、Flyway、Micrometer 等版本。实验已启动最小 Boot 上下文，正式服务仍待建设。 [官方发布说明](https://spring.io/blog/2026/06/25/spring-boot-3-5-16-available-now/) |
| Spring AI Alibaba | `com.alibaba.cloud.ai:spring-ai-alibaba-bom:1.1.2.3` 和 `spring-ai-alibaba-graph-core` | 仅引入 Graph Core。已验证 BOM、JAR、源码和节点暂停/恢复。 [发布 BOM](https://maven-central.storage-download.googleapis.com/maven2/com/alibaba/cloud/ai/spring-ai-alibaba-bom/1.1.2.3/spring-ai-alibaba-bom-1.1.2.3.pom) · [发布 Graph POM](https://maven-central.storage-download.googleapis.com/maven2/com/alibaba/cloud/ai/spring-ai-alibaba-graph-core/1.1.2.3/spring-ai-alibaba-graph-core-1.1.2.3.pom) |
| Spring AI | `org.springframework.ai:spring-ai-bom:1.1.8`、`spring-ai-starter-model-openai` | 用 `ChatModel / EmbeddingModel` 封装支持当前 OpenAI API 要求的服务商，另提供 Mock。启动验证了两类 Bean。真实模型服务、结构化输出和维度须联调。 [Spring AI 1.1.8](https://spring.io/blog/2026/06/12/spring-ai-1-1-8-1-0-9-avaialble-now/) |
| PostgreSQL / pgvector | PostgreSQL 17、pgvector 0.8.7、Boot 管理 pgjdbc 42.7.11 | 镜像 `pgvector/pgvector:0.8.7-pg17-bookworm` 已拉取并验证服务器 17.12、扩展 0.8.7。启用 `vector / btree_gist`，Flyway 管理迁移。业务 SQL 通过 Spring JDBC 实现。 [pgvector 镜像与查询](https://github.com/pgvector/pgvector) |
| 关键词搜索 | PostgreSQL FTS `simple` + ICU4J 79.1 | 解析和查询采用相同的中文切词和归一化，入库 `tsvector`，GIN + `ts_rank_cd` 排序。已验证中文 DOCX 条款检索。Phase 3 在关键词和向量路径上加 RRF。 [PostgreSQL FTS](https://www.postgresql.org/docs/17/textsearch-controls.html) · [Unicode ICU](https://icu.unicode.org/) |
| 解析 | Apache Tika 3.4.0、PDFBox 3.0.8、Apache POI 5.5.1 | Tika 识别二进制文件类型，PDFBox 和 POI 提取 PDF 与 Word 正文，保留页码或段落。Markdown/TXT 保留行号。PDFBox 和 POI 的版本与 Tika 3.4.0 发布 POM 一致。 [Apache Tika 3.4.0](https://tika.apache.org/3.4.0/index.html) · [PDFBox 3.0](https://pdfbox.apache.org/3.0/migration.html) |
| 文件存储 | MinIO Community 源码标签 `RELEASE.2025-10-15T17-29-55Z`，AWS SDK for Java v2 2.59.10 | Phase 1 使用 S3 兼容端口访问本地私有桶。MinIO 服务器从固定源码构建。 [MinIO 固定源码标签](https://github.com/minio/minio/releases/tag/RELEASE.2025-10-15T17-29-55Z) · [AWS SDK 2.59.10](https://github.com/aws/aws-sdk-java-v2/releases/tag/2.59.10) |
| 缓存 | Redis 7.4.12，可选 Compose profile | MVP 的知识可见性、权限、恢复、事件序号不经过 Redis。后续启用缓存时，按用户授权版本、范围、发布修订和时态构造键。 [Redis Docker 文档](https://redis.io/docs/latest/operate/oss_and_stack/install/install-stack/docker/) |
| UI 与实时 | Vue 3、官方 Create Vue + Vite、Node 24；Spring MVC SSE | Phase 6 用 npm lockfile 固化 UI 版本，首版只订阅步骤事件和已校验输出。上传与确认用 REST。 [Vue 快速开始](https://vuejs.org/guide/quick-start.html) · [Vite Node 要求](https://vite.dev/guide/) |
| 可观测性 | Spring Boot Actuator、PostgreSQL 执行事件、SSE | 当前记录任务节点、结果、顺序和耗时。界面订阅已提交的事件。OpenTelemetry 和 Langfuse 在 [借鉴来源](#5-借鉴来源) 中提供观测设计参考。 [OpenTelemetry Trace](https://opentelemetry.io/docs/concepts/signals/traces/) |

模型默认通过环境变量选定 endpoint、API Key、Chat 模型及 Embedding 模型。原型索引固定 1024 维，启动联调核对输出维度，检索使用同一模型键。变更模型或维度需要重建索引并切换，Mock 向量和真实向量各用独立模型键及环境。正式运行前记录供应商模型标识和数据使用许可。

## 2. 兼容关系与真实依赖解析

- Alibaba 官方 1.x 版本页列出 1.1.2.2、Spring AI 1.1.2 及 Boot 3.5.8/3.5.10 的对应关系。Maven Central 发布了 1.1.2.3，Graph Core POM 的 Spring AI 依赖仍为 1.1.2。团队原型选择同主次线的补丁组合 Boot **3.5.16** / Spring AI **1.1.8** / Alibaba Graph **1.1.2.3**，并执行了本页的运行验证。 [Alibaba 1.x 兼容表](https://www.java2ai.com/en/docs/1.x/versions/) · [1.1.2.3 实际 POM](https://maven-central.storage-download.googleapis.com/maven2/com/alibaba/cloud/ai/spring-ai-alibaba-graph-core/1.1.2.3/spring-ai-alibaba-graph-core-1.1.2.3.pom)
- Maven 工程由 Boot parent 管理通用依赖，导入 Alibaba BOM 和 Spring AI BOM，Graph Core 和模型 starter 不单独指定版本。PostgreSQL driver 是 Graph POM 的可选依赖，应用显式声明 `org.postgresql:postgresql`。依赖树解析为 Graph 1.1.2.3、全部实际 Spring AI 依赖 1.1.8、pgjdbc 42.7.11。
- Boot 3.5.16 是 3.5.x 最后一个 OSS 版本。锁定组合用于比赛本地原型，依赖限定在需要的模块。团队试点验收要核对实际依赖风险并完成受支持的框架组合升级或获得对应维护支持。 [Boot 维护状态](https://spring.io/blog/2026/06/25/spring-boot-3-5-16-available-now/) · [Spring 版本发布日历](https://spring.io/projects/)

## 3. Graph PostgreSQL Checkpoint 的实际 API

`1.1.2.3` 发布版的 `graph-core` JAR 已包含
`com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresSaver`。
官方 PostgreSQL 教程中的旧坐标 `spring-ai-alibaba-graph-checkpoint-postgres` 及 `PostgreSqlSaver` 与当前 JAR 布局不同，原型使用发布源码中的类和方法。 [当前发布源码包](https://maven-central.storage-download.googleapis.com/maven2/com/alibaba/cloud/ai/spring-ai-alibaba-graph-core/1.1.2.3/spring-ai-alibaba-graph-core-1.1.2.3-sources.jar) · [旧教程](https://java2ai.com/en/docs/frameworks/graph-core/core/checkpoint-postgres/)

临时验证使用的 API 调用如下。应用中会在确认合法的业务恢复收据后再更新 Graph 输入。

```java
var saver = PostgresSaver.builder()
        .datasource(dataSource)
        .stateSerializer(graph.getStateSerializer())
        .build();
var compiled = graph.compile(CompileConfig.builder()
        .saverConfig(SaverConfig.builder().register(saver).build())
        .interruptBefore("resume_context")
        .build());
var config = RunnableConfig.builder().threadId(executionSegmentId).build();
compiled.invoke(Map.of("originalQuery", "refund"), config);

// 使用相同线程 ID，在另一个 JVM 重新构造 graph、saver 和 compiled。
var snapshot = compiled.getState(config);
var updated = compiled.updateState(snapshot.config(), Map.of("confirmedProject", "A"));
compiled.invoke(Map.of(), updated);
```

示例图的 `resume_context` 是最小断点。应用图使用独立 `park_for_input`，支持业务恢复时直接进入 `resume_context`。应用原生检查点由迁移创建表，运行用 `CreateOption.CREATE_NONE`。保存业务等待状态和原生游标涉及不同事务，生产恢复策略以业务记录校验确切游标，异常时以业务检查点重进。

## 4. Phase 0 验证记录

实验在仓库之外的临时目录和隔离容器中运行，使用合成输入。Maven Central 直连在本机返回 HTTP 403，依赖通过 Central 镜像下载，项目计划保持使用 Maven 的标准发布仓库和 BOM。数据库实验镜像清单摘要为 `sha256:b513c48566e4777cd3370451400000c78eda6a08131d68f4c31d4a76f27bd8fd`。

| 实测项 | 执行方式 | 结果 |
| --- | --- | --- |
| Maven 发布依赖 | Maven 3.9.12 运行 `dependency:build-classpath`、`dependency:tree` | BUILD SUCCESS，Spring AI 依赖统一到 1.1.8。 |
| Java 和 Boot | 用上述类路径编译临时 Java 探针，启动无 Web 的 Boot 上下文 | 实例化 `OpenAiChatModel` 与 `OpenAiEmbeddingModel`，模型服务不参与该实验。 |
| 原生状态持久化 | 同一个 PostgreSQL 临时库。JVM A 读入 `refund` 后在指定节点前暂停并退出，JVM B 新建 saver、读取检查点、补入 `A`，再调用 Graph | `PAUSE_OK next=resume_context`、`RESUME_OK result=refund:A`。原问题与新增槽位均被保留。 |
| 业务恢复入口 | 用最小图分别跑正常入口和预装业务状态的新线程，配置 `park_for_input` 为原生断点 | `BUSINESS_ENTRY_OK`。新任务停在断点，从业务状态重进的线程保留原问题和确认槽位并绕过断点。 |
| 时态、授权与扩展 | PostgreSQL 17.12 上通过 `psql ON_ERROR_STOP=1`，校验 `vector / btree_gist`、中文词项、权限过滤和发布范围重叠 | `before=7 boundary=14 revision_1=7`，B 虽向量更近仍排除，同范围重叠触发排他约束。 |
| 设计文档检查 | Mermaid 11.12.0 检查图语法，脚本检查相对文档链接和 Markdown 表格 | 五份文档、五张图、十二处相对文档链接均通过。 |

这些验证覆盖候选版本、原生跨 JVM 恢复和时态 SQL 设计。基础工程实测见第 6 节。

## 5. 借鉴来源

| 来源 | 本项目采用的工程思想 |
| --- | --- |
| DeepSeek Harness | 采用端口和受控工具接口表达可替换能力，节点生命周期产生统一事件。 [项目架构](https://github.com/deepseek-ai/deepseek-harness/blob/master/docs/architecture.md) |
| Claude Code / Anthropic | 采用小而明确的上下文及权限边界、持久化交接状态，恢复时重读结构化进度和证据。 [Claude Code](https://code.claude.com/docs/en/overview) · [Anthropic Harness 研究](https://www.anthropic.com/research/effective-harnesses-for-long-running-agents) |
| OpenHands | 执行服务和交互客户端读写各自的边界，使用类型化事件和独立执行生命周期。 [OpenHands SDK 架构](https://docs.openhands.dev/sdk/arch/overview) |
| Spring AI Alibaba | 用 StateGraph、条件边和持久化检查点管理可读、可测的业务流程。 [Graph 持久化文档](https://www.java2ai.com/docs/frameworks/graph-core/core/persistence/) |
| LlamaIndex | 借鉴解析、元数据、分片和嵌入的流水线，将版本与定位贯穿至 Evidence。 [Ingestion Pipeline](https://developers.llamaindex.ai/python/framework/module_guides/loading/ingestion_pipeline/) |
| Langfuse | 使用 Trace 串起一个任务，节点跨度记录模型和检索成本，版本化评测用例与输出。 [Langfuse 观测模型](https://langfuse.com/docs/observability/data-model) · [评测数据集](https://langfuse.com/docs/evaluation/experiments/datasets) |

## 6. Phase 1 基础工程实测

2026-11-28，在 Windows JDK 21 和 Docker Desktop 上验证。Maven Wrapper 固定在 3.9.12，Boot 继续使用 3.5.16。对象存储端口选用 AWS SDK v2 的同步 S3 客户端访问本地 MinIO，依赖由同一 SDK BOM 管理。通过 `If-None-Match: *` 保证原文键的首次写入。 [S3 条件写入](https://docs.aws.amazon.com/AmazonS3/latest/userguide/conditional-writes.html)

| 验证项 | 实际结果 |
| --- | --- |
| Maven Wrapper 与集成测试 | 启用 `HARNESS_INFRA_TEST=true` 执行 `verify`。6 项通过，0 失败，0 跳过。 |
| PostgreSQL 与 Flyway | PostgreSQL 17.12 上迁移 V1、V2 均成功。验证 pgvector 查询、`btree_gist`、GLOBAL 空间与发布修订头。 |
| MinIO | 按固定标签及源码校验值构建，版本输出提交 `9e49d5e7a648f00e26f2246f4dc28e6b07f8c84a`。应用写入后读回原字节，重复键写入被拒绝，匿名 GET 返回 403。 |
| Redis | 启用后应用通过 Redis 健康检查，写入并读回带 TTL 的测试值。Windows 独立 JAR 在关闭 Redis 且连接地址不可达时仍就绪。 |
| 启停与持久化 | Compose 中四个服务均为 healthy，应用的 readiness 和 liveness 均返回 `UP`。正常停机日志记录 `Graceful shutdown complete`。容器强制重建后，测试用户行和测试对象仍可读，Flyway 校验两条迁移且保持在 v2。 |
| 本地网络 | 本机 Maven Central 直连返回 403。容器构建通过 Central 镜像成功，本机 `.env` 已配置 Docker 构建镜像地址。 |

运行及复验命令见 [README](../../README.md)。

## 7. Phase 2 知识控制平面实测

2026-11-28 在独立 PostgreSQL 数据库和 MinIO 测试桶中执行 `clean verify`。8 项通过、0 失败、0 跳过。测试经真实 HTTP 接口上传生成的 PDF、DOCX 和 Markdown 文件，覆盖以下业务。

- PDF 规则定位到第 2 页，DOCX 规则定位到第 2 段，Markdown 片段保留章节和第 3 行。
- 中文关键词和 pgvector 查询均取得已发布证据。项目读者只检索获授权空间，负责人撤销权限后拦截规则和原文读取。独立验证了 GLOBAL 规则、项目默认隔离和负责人显式启用回退。
- 同键上传及发布重试沿用原版本或原发布修订。待审规则保持不可查询，负责人选择后才进入规则时间线。
- 退款期在 Asia/Shanghai 生效边界由 7 天切换为 14 天。归档移除目标时间段，旧版重发可回退，历史时点仍能读到当时版本。
- 伪装成 PDF 的文本进入 `INVALID_DOCUMENT`，通过事件可查失败阶段。

另用本机 OpenAI 兼容测试服务验证 Spring AI 请求和返回，用 TXT 跑通向量入库和查询。错误维度返回 HTTP 503。当前运行实例使用带明确模型键的 Mock 向量。

本机 Compose 从 V2 升级至 V4，应用与存储服务均健康。接口和样例账号说明见 [知识控制平面](../knowledge-control-plane.md)。
