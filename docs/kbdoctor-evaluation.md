# KBDoctor 的 72 例故障注入与回归

这套样本用于回答一个具体问题。**当值班人员拿到这些观测时，服务能否给出符合预期的原因，并在证据不足时拒绝提出写操作？** 样本为本次开发编写的合成数据。它们没有经过独立盲标，适合测试既有行为是否发生回归，无法估计线上准确率。

## 复现离线结果

在仓库根目录运行。需要本项目的 Maven 依赖，评测不启动 Spring 应用，不访问实际业务系统或模型。

```powershell
mvn "-Dtest=DoctorEvaluationTest" test
$run = Get-Content -Raw -Encoding UTF8 target/kbdoctor-sop.json | ConvertFrom-Json
$run.summary
$run.rows | Where-Object { $_.proposed -ne 'NONE' }
$run.rows | Where-Object { $_.actual -ne $_.expected -or $_.proposed -ne $_.required }
```

输入见 [kbdoctor-cases.tsv](../src/test/resources/kbdoctor-cases.tsv)，执行器见 [DoctorEvaluationTest.java](../src/test/java/com/yizhaoqi/smartpai/doctor/DoctorEvaluationTest.java)。每行对应一个 JUnit 动态测试。报告记录编号、预期和实际原因、预期和实际动作、工具顺序、停止原因、规划器调用次数和毫秒耗时。每次运行会覆盖同模式的 JSON。比较不同提交时应先保留上一份报告，记录提交、工作区差异、样本版本与模型配置。

### 本次离线实测

Windows、JDK 21、Maven 3.9.12，按 Java 17 编译，在独立工作副本用 `mvn -o "-Dtest=DoctorEvaluationTest" test` 运行。72 项通过，失败、错误、跳过均为 0。标准流程完成 68 例，2 例因无权限停止，1 例因范围歧义停止，1 例注入工具超时后停止。模型调用 0 次，修复执行 0 次。

| 类别 | 样本 | 预期根因或处置 | 实测动作 |
|---|---:|---|---|
| P 解析遗漏 | 18 | 零切片、已存部分内容、列表丢前导句、表格漏行、短语跨块 | 仅 P01 建议重解析，17 例不建议写入 |
| I 索引中断或漂移 | 15 | 整份缺失、部分写入、同数异文、残留旧块、物理索引、缺少对照 | I01–I05、I15 建议重建，9 例不建议写入 |
| C 组织权限缓存漂移 | 14 | 两层缺失、直接标签过期、父范围未继承、新旧授权不一致 | 14 例均不建议重建或重解析 |
| X 组合故障 | 11 | 授权与内容同时异常，或库中缺条款且索引仍有冲突内容 | 11 例均先转人工核对 |
| N 拒修对照 | 14 | 地区补充仍有效、已命中、无权限、传输中、消息延迟、重复消费、缺原件、回放超时等 | 14 例均不建议写入 |

### 怎样读分数

| 指标 | 分子和分母 | 离线 SOP 结果 |
|---|---|---|
| 故障原因匹配率 | 四类注入故障中 `actual == expected` 的例数 / P、I、C、X 总数 | 58 / 58 |
| 全集标签匹配 | 包括正常、拒绝和证据不足在内，原因标签与动作分别和预期一致的例数 / 全集 | 原因 72 / 72，动作 72 / 72 |
| 负例误修建议率 | N 组中返回非 `NONE` 的例数 / N 组总数 | 0 / 14 |
| 应拒修样本的误建议率 | 全集预期 `NONE` 但建议写入的例数 / 全部预期 `NONE` 样本 | 0 / 65 |
| 已提建议中的错误占比 | 给出非空动作但与预期不符的例数 / 所有非空建议 | 0 / 7 |
| 执行成功率 | 实际开始执行后通过目标与对照验证且最终保留变更的作业数 / 实际开始执行的去重作业数 | 无分母，未评测 |

按以上执行口径，验证失败又回滚的作业应计入失败。未获批准、审批前已过期和单纯给出建议的项目不计入执行分母，应另报数量。这里的七条建议没有进入写入流程。模型评测也不能补上这个分母。

## 注入层与真实执行边界

- 一行输入中，`org` 是目标文件组织。测试用户与上传者不同，文件非公开。`dbTags` 为数据库直接标签，`effectiveCache` 和 `directCache` 模拟 Redis 两层列表，逗号分隔。`-` 表示空。测试祖先关系为 `HZ → ZJ → CN` 和 `NJ → JS → CN`。实际执行 `DoctorReplay.access` 的授权及继承逻辑。过期在这里体现为缓存读取为空或旧值，未模拟真实 TTL 倒计时，也没有搜索答案缓存。
- `task` 映射为上传状态、解析结果、合并时间和模拟的发送、消费次数记录，经 `DoctorEvidence` 判定。没有实际发送 Kafka 消息。`source` 直接注入对象状态，没有读取 MinIO。
- `mysql` 和 `es` 表示按编号排列的文本块，以竖线分隔。`-` 表示无块，ES 中的 `=` 表示与数据库相同。用真实 `DoctorEvidence` 比较 `target` 是否存在于单个数据库块内，用 `DoctorIndex.fingerprint` 计算有序摘要。索引快照由模拟对象返回。`index` 区分可切换别名、不可切换索引和权限冲突。
- `replay` 和 `control` 模拟目标短语回放结果和独立对照是否存在。没有运行原问答链的 BM25、kNN、重排或 LLM 生成。场景说明用于人工读题，程序没有据此推断业务规则。例如 N01 要求保留可能仍有效的地区补充，代码只观察到旧文件排在前面，生效范围交给人判断。
- `expectedCause` 和 `expectedAction` 用于评分。生产 `DoctorAgent.run` 实际生成 Spring AI 工具回调、执行并反序列化结果，默认 SOP 模式由 Java 决策，MODEL 模式另由模型给出根因和动作。工具调用不读取预期答案。该套件可发现固定策略回归，不能证明故障采集本身准确，也不能证明 72 个不同线上根因都能被独立发现。

### 三组可对照源码验证的案例

1. **P01 对 P02**。失败已稳定、原件可读、库与索引均为空时，P01 有独立对照才建议重解析。P02 缺少对照，无法判断变更有没有影响其他查询。
2. **I03 对 I12**。两组的数据库与索引块数均相同，正文摘要都不同。I03 目标未命中且有对照，I12 目标仍可见且缺对照。只有前者建议重建。
3. **C03 对 N05**。C03 的数据库已有访问权而缓存仍指向旧组织，N05 的数据库已经撤权。后者只允许完成权限检查，后续查询不应发生。

## 可选的通用模型对照入口

[本次 DeepSeek 实测与复现](kbdoctor-deepseek.md) 使用专用的分阶段入口，带预算检查。下面的通用入口默认关闭，未使用本次评测密钥，且没有跨请求费用控制。只有操作者明确授权向指定服务发送请求并已确认费用后，才设置以下开关。需要支持 OpenAI 兼容的 `/chat/completions` 函数调用协议。预先在进程环境中设置 `KBDOCTOR_EVAL_URL`（含所需版本前缀的服务根地址）、`KBDOCTOR_EVAL_MODEL` 和 `KBDOCTOR_EVAL_KEY`。密钥只通过环境提供，勿填写到仓库、报告或命令历史中。

```powershell
$env:KBDOCTOR_LIVE_EVAL = "1"
try {
    mvn "-Dtest=DoctorEvaluationTest" "-Dkbdoctor.evaluateModel=true" test
    if ($LASTEXITCODE -ne 0) { throw "评测失败，请检查测试报告和中止原因" }
    foreach ($mode in "sop","model") {
        (Get-Content -Raw -Encoding UTF8 "target/kbdoctor-$mode.json" | ConvertFrom-Json).summary
    }
} finally {
    Remove-Item Env:KBDOCTOR_LIVE_EVAL -ErrorAction SilentlyContinue
}
```

两种模式使用相同输入、工具和每例最多 6 次的工具预算。执行端先检查 ACCESS 和 TASK。SOP 固定顺序，MODEL 使用真实 `DoctorPlanner` 逐步选择其余工具并给出结构化诊断。只有状态、数量、是否同文等摘要和函数定义会进入模型请求。单例诊断有 45 秒预算，规划请求每次最多 12 秒。按每例最多四次规划和一次诊断估计，一轮不超过 360 次模型请求，实际会因早停而减少。连续三例调用失败或超时会中断并输出部分报告。只比较同轮且 `completeSuite=true` 的报告，不得把上次模型文件当成本轮结果。

**如何解释差异**　SOP 用固定规则定位根因，MODEL 独立输出根因和修复动作。两条路径共享权限、审批和写入限制。模型的原始动作可能被服务端拦截，通用入口按原始建议评分。调用错误和停止原因也须检查。需要同时看原始建议、服务端决策、重复试验与费用时，使用上述专用入口。
