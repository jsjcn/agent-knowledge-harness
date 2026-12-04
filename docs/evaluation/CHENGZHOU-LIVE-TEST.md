
# 澄舟资料包实测

2026 年 11 月 29 日在本机工作台执行。聊天模型为 `qwen2.5vl:7b`，向量模型为 `bge-m3:latest`。题库使用 74 个用例、82 轮提问，参考答案只由本地评分器读取。

## 接入结果

38 份来源通过知识 API 上传、索引、送审并发布。本机修订从 114 到 152。星桥、云栈、青禾的新版接到原文档的版本链上，用业务时间区分旧版、新版和部分回滚。

| 工作台空间 | 资料数 | 内容 |
| --- | ---: | --- |
| `CZQA-ORI` | 10 | 星桥优惠券 |
| `CZQA-HBR` | 11 | 云栈冷库报警 |
| `CZQA-CNP` | 10 | 青禾商户结算 |
| `CZQA-TEAM` | 4 | 内部协作 |
| `CZQA-FIN` | 2 | 财务专用测试资料 |
| `CZQA-PUBLIC` | 1 | 对外联系信息 |

34 份原件直接上传。2 份 CSV、1 份 JSON 台账和 1 封 EML 转成带原件路径与段落标记的 Markdown 接入。4 张截图和 1 份纯图片 PDF 都经过应用内置 OCR，提取出 41 个片段。原始格式保存在资料包里。

## 问答结果

| 检查 | 实测 |
| --- | --- |
| 原题执行 | 82 / 82 轮返回 HTTP 200。中位耗时 3.9 秒 |
| 严格通过 | 5 / 82 轮，4 / 74 个用例。严格通过要求回答状态、内容和引用均符合金标 |
| 回答方式 | 16 轮直接回答，61 轮要求先选项目，5 轮提示材料不足 |
| 规则切换 | 6 / 6 项独立检索检查通过，含新旧券、部分回滚和结算规则生效分钟 |
| 权限 | 5 / 5 项直接检查通过。撤权后，云栈截图的搜索和下载均返回 404。财务专用资料对无权限身份返回 404 |
| 财务标记与不可用引文 | 原题运行的自动检查未命中此类暴露。权限表现以实际探针覆盖范围为限 |

应用实际答对了规则更新前后两次相同的问题。第一次回答“最高减 30 元、满 149 元、7 天”，第二次回答“最高减 45 元、满 199 元、5 天”。两次引用的是不同版本。后来部分回滚时，检索确实切到 v3。问答答出了 30 元、149 元、5 天，附带的额外引用超过本题允许范围，因此严格评分未通过。

## 选中项目后的诊断

另做 12 轮诊断，模拟用户在工作台选中项目后继续问。12 轮均沿用原任务，7 轮在继续时切换到了较新的知识修订。诊断结果与原题成绩分开保存。其中有些答案包含正确事实，但缺少必要引用或遗漏了第二个问题。

- **只报编号容易卡在选项目。** 问“冷库报警 HBR-6244 是谁签收的”，自然问法先收到通用的项目选择提示。手动选中云栈后才开始取证。
- **截图上的人名读错了。** 原图签收人是“余禾”。应用 OCR 把这行读成 `RAR (Bai HEHE)`，Agent 沿用了错字，也没有完成 09:12 到 09:23 的 11 分钟计算。
- **选完项目，有时会换到新版资料。** 模拟图片不可见的 Q016 开始于知识修订 141，图片在修订 142 发布。继续原任务时跳到了 152，答复引用了当初没有的截图。评分器把这记为一次证据超出测试快照，测试身份本身有云栈查看权限。
- **两份短信审批冲突时，只选了其中一份。** 用“短信”检索可看到 5 分钟、8 分钟两份批准件。Agent 只引用 5 分钟的那份，直接给出了执行口径。
- **结算需要把三份资料一起看。** Q025 找到了队列和邮件，但没有算出 12 月 2 日批次。Q027 找到了扫描 PDF 里的 17:20 回执时限，但漏答了实际到账要查银行流水。

## 结果和复现

- [原始问答与节点日志](runs/chengzhou-local/answers-native.jsonl) · [原题评分](runs/chengzhou-local/score.json)
- [入库记录](runs/chengzhou-local/imported-documents.jsonl) · [运行摘要与权限记录](runs/chengzhou-local/run-summary.json)
- [规则生效分钟检查](runs/chengzhou-local/effective-time-probes.json) · [多关键词探查](runs/chengzhou-local/keyword-combination-probes.json)
- [选项目后的现场回答](runs/chengzhou-local/project-selected-retest.json) · [选项目后的评分](runs/chengzhou-local/project-selected-retest-score.json)

从项目根目录运行。当前部署已保留 `CZQA` 空间。用新前缀运行一次新试验，可从图片尚未发布的状态开始。脚本使用本机 Demo 管理员，以原有应用接口发布知识资料。七个专用账号由本机 PostgreSQL 建立，密码存于项目外的本地文件。脚本需要 Python 3.10+ 和 bcrypt。

```powershell
$fixtureCredentials = Join-Path $env:LOCALAPPDATA 'CodexHarnessFixtures/chengzhou-CZQB.private.json'
python -B scripts/evaluate_chengzhou.py --prefix CZQB --credentials $fixtureCredentials --report-dir docs/evaluation/runs/chengzhou-rerun
python -B scripts/score_chengzhou.py docs/evaluation/runs/chengzhou-rerun
python -B scripts/retest_chengzhou.py docs/evaluation/runs/chengzhou-rerun --credentials $fixtureCredentials
python -B scripts/score_chengzhou.py docs/evaluation/runs/chengzhou-rerun
```

