# KBDoctor V2 技术演进与复现

## 为什么改

V1 在校验权限和归属后，模型每次从剩余工具里选一个。只要没有异常，集齐六项才会请求结论。成本上限低于一次全量检查时，即使已发现明显故障也无法正常回答。V1 的 `COMBINED` 只有一个标签，难以审计到底发现了哪几处异常。历史正式报告里，Flash 在 72 例的 11 个组合故障中只识别出 2 个。它对 65 个不应写入的样本提出 18 次写入建议，均被服务端阻止。见 [历史实验](kbdoctor-deepseek.md)。

V2 将三个决定拆开。诊断器决定继续、结束或放弃。服务端验证每一个原因的依据，并决定是否允许创建提案。管理员才可以批准提案。对检索故障的诊断和对数据的修改分别设门槛。

## 如何读代码

| 入口 | 负责什么 |
|---|---|
| [DoctorAgent](../src/main/java/com/yizhaoqi/smartpai/doctor/DoctorAgent.java) | 保留 V1 SOP、模型循环和写入规则。抽出静态 callbacks 工厂，两个版本同用无参 Spring AI 工具。旧报告新增可空 v2，旧字段与构造器保留 |
| [DoctorController](../src/main/java/com/yizhaoqi/smartpai/doctor/DoctorController.java) 和 [DoctorService](../src/main/java/com/yizhaoqi/smartpai/doctor/DoctorService.java) | 管理员入口、开关、审批、版本、执行、验证和回滚 |
| [DoctorEvidence](../src/main/java/com/yizhaoqi/smartpai/doctor/DoctorEvidence.java) | 把文件、授权、交付、对象、索引、回放转换为 Fact |
| [DoctorV2](../src/main/java/com/yizhaoqi/smartpai/doctor/DoctorV2.java) | 每次请求创建 Session，控制作用域、工具白名单、时间和点数、冲突、终止与轨迹 |
| [DoctorHypotheses](../src/main/java/com/yizhaoqi/smartpai/doctor/DoctorHypotheses.java) | 每步从已见事实重算可支持的原因，校验引用，计算本地策略和独立写入门槛 |
| [DoctorV2Planner](../src/main/java/com/yizhaoqi/smartpai/doctor/DoctorV2Planner.java) | 模型策略。通过 JSON 选取单个动作，严格检查字段、枚举、重复键、引用和剩余预算。真正调用工具的是本地回调 |
| [DoctorJournal](../src/main/java/com/yizhaoqi/smartpai/doctor/DoctorJournal.java) 和 [DoctorIndex](../src/main/java/com/yizhaoqi/smartpai/doctor/DoctorIndex.java) | 已有 SQL 互斥、审批审计、ES 克隆、别名切换与有条件回切。V2 没引入新表、队列或编排平台 |

## 两类诊断器和一套安全门槛

原接口 `POST /api/v1/admin/kbdoctor?mode=SOP` 与 `mode=MODEL` 保留。新增 `POST /api/v1/admin/kbdoctor/v2?strategy=ADAPTIVE&profile=AMPLE`。复用 [V1 的鉴权、请求及审批说明](kbdoctor.md)，`kbdoctor.enabled` 默认关闭。请求必须来自管理员。`viewerId` 是需要模拟权限的用户，和发起诊断的管理员分开。

```json
{
  "fileId": 101,
  "viewerId": 42,
  "query": "杭州出差补助",
  "expectedText": "每日600元",
  "controlQuery": "育儿假申请"
}
```

请用环境中真实存在的测试文件和用户替换示意值，确保对照指向无关的正常材料。请求不会自动批准任何修复。

- `BRANCH` 是有条件分支的 SOP。任务进行中、延迟或重复时可提前返回。任务确认失败先查原件，其他已完成任务先比两侧切片。支持超时复读、冲突处理和多原因，作为强对照。
- `ADAPTIVE` 是可解释的本地启发式策略，默认选项，无模型费用。通常先看切片，发现空库优先核对原件，能比较两侧就查索引。已知正文完整或缓存异常时可先回放。命中且两侧一致时可结束。预算买不起成对检查时只用允许的工具。它不学习权重，不能把它的实测结果记为 LLM 成绩。
- `MODEL` 使用同一个循环，额外需要 `kbdoctor.model-enabled=true`。只允许官方 DeepSeek 基址与受支持模型，测试例外仅限无密钥的本地回环端口。生产服务读取已配置的模型供应商。实验通过独立计量器接入，默认关闭。普通服务的模型开关一旦打开也可能发生费用，实验脚本的账单限额只约束相应实验进程。

三者复用相同的诊断工具和授权校验。旧报告 `mode` 保留两个取值，V2 的实际方法请看 `report.v2.strategy`。回传 `steps` 记录工具、尝试次数、状态、本次点数、时间、选择阶段和当前假设，`claims` 记录通过校验的原因和证据，`raw` 是解析后提交的动作，`decision.action` 是后端放行的动作。解析前即失败的原始响应不保存，不能从 `NONE` 推断模型从未输出异常文本。

## 一次诊断的具体流程

1. 先执行 ACCESS。数据库明确拒绝就停止。随后 TASK 检查文件归属、唯一性、消费次数与进度。鉴权异常没有通过前不读后续内容。权限、任务超时也受同一预算约束。
2. 服务端用当前事实计算可选工具和各自价格。模型只见状态、数量、尝试次数、两侧内容是否一致、可选工具、冲突提示和剩余预算。它不能选择文件 ID 或自带参数，不接收原文、问题、摘要、版本引用、评测编号或答案。每次调用都重新生成上下文，不保留模型思维文本。
3. 策略选择一个工具、`FINISH` 或 `ABSTAIN`。例如索引内容不同，可在四步后提交下面的只读发现。首次查 INDEX 只知道索引类型和数量，必须补到 CHUNKS 才能判断内容漂移。

```json
{"move":"FINISH","claims":[{"cause":"INDEX_DRIFT","evidence":{"CHUNKS":"OK","INDEX":"ALIAS"}}],"action":"NONE"}
```

4. 服务端逐项核验引用是否来自本轮，且能支持原因。`ALIAS` 仅表示索引形态，仍须由后端比较数量和有序内容指纹。单项引用、相同内容硬报漂移、重复原因和编造返回值均拒收。多个已确认故障须分别给出，旧字段汇总为 `COMBINED`。模型只报其中一项时以 `INCOMPLETE_CLAIMS` 转人工，保留原始动作和当步已支持的假设。漏查工具造成的未知故障仍有可能遗漏。
5. 未验证的写入不得通过。即使策略得到一个有效结论，也可以只有 `DIAGNOSED`。主动放弃、工具无结果、快照变化和冲突都不生成写入权限。转人工在此指记录审计和停止，当前没有工单派发系统。
6. 一次成功读取后不能任意重复。首次超时只允许该工具再读一次。回放命中却见零条索引、同内容但缺目标、缓存不可见却能命中，均触发相关工具复核。若前后观测有变，返回 `SNAPSHOT_CHANGED`，矛盾持续则 `CONFLICT`。没有重读预算时停止。重试时刷新文件实体并比较版本，防止拼接不同文件。持续超时不会触发无限循环。

| 工具 | ACCESS | TASK | SOURCE | CHUNKS | INDEX | REPLAY |
|---|---:|---:|---:|---:|---:|---:|
| 预设相对点数 | 1 | 1 | 2 | 2 | 3 | 4 |

| 档位 | 次数上限 | 点数上限 | 设计目的 |
|---|---:|---:|---|
| AMPLE | 8 | 20 | 六项需要 13 点，留有限的重读空间 |
| CALLS | 4 | 20 | 作用域检查后通常还能查询两项 |
| COST | 8 | 7 | 作用域检查后剩 5 点，查索引与切片恰好花完 |

按实际尝试计费，失败也计。点数是实验设定，不代表人民币或实测延迟。诊断使用单调时钟 45 秒预算，每步前后校验。模型 HTTP 限时取剩余预算与 12 秒或思考模式 24 秒的较小值。同步数据库或 SDK 调用可能晚于预算返回，此时丢弃结果并停止，未实现强制打断底层 I/O。审批复查、修复和事后验证独立于诊断预算。

## 修复的额外约束

只有六项完整、有且只有一项可修故障、原件有身份、权限正常、单目标可切换别名、目标查询确实 MISS 且有独立正常对照，才允许继续调用原有 `DoctorAgent.decide`。任务已完成、SQL 完整且两侧不同才考虑 REINDEX。稳定失败且两侧都空才考虑 REPARSE。模型不建议写入时不会自动补一个建议。所有版本的修复开关 `kbdoctor.repair-enabled` 默认关闭。

批准时按请求、排序后的事实和动作核对版本，SQL 条件更新抢占作业。生成向量前和切换前各跑一次全量 SOP。切换后重查授权、任务、原件、分块、别名目标、内容摘要、目标命中和正常对照。只在验证成功后提交数据库更新和 VERIFIED。准备阶段失败可记 FAILED，切换后失败尝试 ROLLED_BACK，有外部写入或结果不确定则保留现场供 REVIEW。没有跨 MySQL、ES、对象存储的全局原子事务，外部绕开约定直接写切片仍有并发窗口。全库暂停写入、克隆成本等限制沿用 [原修复方案](kbdoctor.md)。

## 本地复现

在 KnowLink 根目录使用有依赖缓存的 Maven、JDK 17 以上和 Python 3.10 以上。这里使用 JDK 21、Java release 17。若本地尚无 Maven 依赖，先按仓库说明准备，不需要配置模型密钥。下列命令均不启用付费模型。

```powershell
mvn -o -B "-Dtest=DoctorV2Test,DoctorV2PlannerTest,DoctorFlowTest" test
mvn -o -B package
$predictions = foreach ($suite in 'regression','challenge','dev','test') {
    mvn -o -B "-Dtest=DoctorV2BenchmarkIT" "-Dkbdoctor.suite=$suite" test | Out-Host
    if ($LASTEXITCODE -ne 0) { throw $suite }
    (Get-ChildItem "target/kbdoctor-v2/$suite-offline-*.json" | Sort-Object LastWriteTime -Descending | Select-Object -First 1).FullName
}
python -X utf8 scripts/kbdoctor_v2_score.py @predictions --out "target/scores-$([guid]::NewGuid()).json"
```

[预测端](../src/test/java/com/yizhaoqi/smartpai/doctor/DoctorV2BenchmarkIT.java) 先独立产生预测，文件名随机。[评分端](../scripts/kbdoctor_v2_score.py) 在预测结束后读标签并重算计量和逐例失分。默认不接受不完整实验或覆盖旧评分。历史回放另用 `python -X utf8 scripts/kbdoctor_v1_replay.py`，需要与仓库并列的 `KBDoctor-DeepSeek/kbdoctor-formal.json`。该脚本重建同目录结构下的 `KBDoctor-V2/v1-replay.json`。输入、标签与分组见 [数据说明](kbdoctor-v2-data.md)。

Docker 需要本地已有镜像，见 [DoctorLabIT](../src/test/java/com/yizhaoqi/smartpai/doctor/DoctorLabIT.java)。测试只处理自行创建的临时容器。两组串行运行，结果写入 `target/kbdoctor-v2-repairs-策略名.json`。重复实验前归档上次报告。

```powershell
mvn -o -B "-Dtest=DoctorLabIT" "-Dkbdoctor.labStrategy=ADAPTIVE" test
mvn -o -B "-Dtest=DoctorLabIT" "-Dkbdoctor.labStrategy=BRANCH" test
```

## 官方模型实验

[预算脚本](../scripts/Invoke-KBDoctorV2.ps1) 默认只打印估算。`pilot` 选用开发集 D001、D018、D037，分别涉及工具恢复、双故障、证据矛盾。独立集和真实修复另行授权。V1 用原非思考 Flash，V2 可选 Flash、FlashLow、Pro、ProLow。Low 请求低强度思考。V2 与 V1 的差异包含协议、提示、核验和输出上限，无法归因为单个因素。

```powershell
foreach ($arm in 'V1','Flash','FlashLow','Pro') {
    ./scripts/Invoke-KBDoctorV2.ps1 -Suite pilot -Profile AMPLE -Arm $arm
    ./scripts/Invoke-KBDoctorV2.ps1 -Suite test -Profile ALL -Arm $arm
}
```

明确接受外发和计费并加上 `-AllowPaid` 后，脚本才会请求安全输入密钥，临时设置两道允许开关并运行指定单组。额外需要明确的模型、思考配置、请求数、token 和微元限额。每次预留 4096 输入和该组最大输出，计量缺失、返回型号变化、超限立即停止。只有普通协议错误允许下一例，累计三次调用错误或超时停止诊断批次。按响应 usage 估算，思考 token 已含在输出，不重复加。不能替代服务商账单。实验后对每个试次的独立预测文件单独评分，保留失败轨迹，重跑不覆盖旧文件。`repairs` 只支持 V2 充足预算，历史 V1 另见原报告。

## 现有证据支持的边界

免费复测中，独立集 25 个故障在充足预算下 BRANCH 定位 23 个，ADAPTIVE 定位 22 个。4 次工具预算下分别定位 13 和 14 个。两者均漏掉重复投递并伴随其他异常的两条组合故障。较新的真实模型实验使用不同的工单和策略，结果见 [工单评测记录](kbdoctor-results.md)。建议保留强条件 SOP 作为部署候选，模型先在只读回放里证明额外收益。
