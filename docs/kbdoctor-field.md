# KBDoctor 的诊断、建议和执行

V3 是实验版本，沿用 V2 接口和单循环。现有 V1 入口、历史标签和默认关闭的模型与修复开关保留。部署条件与审批请求见 [服务说明](kbdoctor.md)。本轮没有新增服务、数据库表、模型依赖或管理页面。

## 哪一条约束错了

`doctor/DoctorEvidence.task` 在文件已完成且多次接收时才返回 `DUPLICATE`。原先 `DoctorHypotheses.settled()` 只承认 DONE、FAILED，提前返回使其他事实不能进入支持集合。即使规划器读到旧版并引用回放，`DoctorV2` 也会因集合中找不到该结论而拒绝。只改提示词无法解决。本地策略还会在任务检查后直接结束。

现在每一步由后端根据当前事实重新生成一组可支持的结论，提示词同步允许并发原因。`validates` 继续拒绝重复原因、错状态、缺失引用以及不符合规则的归因。MODEL 在 FINISH 时还须覆盖已经证实的全部原因。它可以提前结束，未查询的事实保持未知，仍可能漏掉并发故障。服务端依旧限定可表达的原因和举证规则，不能据此声称支持开放式病因发现。

| 已观测状态 | 可以继续确认 | 不能推断或执行 |
|---|---|---|
| DUPLICATE | 重复投递、原件丢失、解析缺口、SQL 与 ES 内容差异、旧版命中可按各自证据并列 | 整单禁止送审 |
| DELAY | 合并后投递延迟，可独立查原件和旧版回放 | 空表、暂时差异不足以证明损坏，禁止修复 |
| PENDING | 进度及确实发生的旧版命中 | 原件可能仍未合并，空库不证明故障，禁止修复 |
| DENIED 或对象归属歧义 | 撤销权限的复查结果优先，立即收口 | 禁止继续越权取证 |
| 完成后数量相同 | 需比较规范化内容指纹，能发现等量替换 | 无指纹不能证明相同 |

对应行为见 `DoctorEvidencePolicyTest`、`DoctorV2Test` 和 `DoctorV2PlannerTest`。回归例 T016 是重复投递与旧版排序并存，T017 是重复投递与原件缺失并存。H043 暴露了任务延迟也会压住独立旧版证据的问题，保留首轮失分后才修正。

## 接口接入

管理员使用 `POST /api/v1/admin/kbdoctor/v2?strategy=ADAPTIVE&profile=TRIAGE`。以下为虚构的请求示例，使用时应换成有权限核验的文件、用户和独立对照。TRIAGE 只用于诊断分流。

```json
{
  "fileId": 101,
  "viewerId": 42,
  "query": "夜间交通补助",
  "expectedText": "夜间交通补助每次上限八十元",
  "controlQuery": "访客临时通行",
  "symptoms": {
    "scope": "TEAM",
    "recentUpdate": "YES",
    "olderVisible": "NO",
    "missing": "PARTIAL",
    "peersNormal": "UNKNOWN"
  }
}
```

工单可询问影响本人、团队或全部用户（SELF、TEAM、ALL），是否近期变更、能否看到旧版、同事是否正常（YES、NO），整份或部分不可检索（WHOLE、PARTIAL）。所有字段可答 UNKNOWN。应由报障人或受理人填写，空值归一为未知。没有自动判断全公司范围的能力。用户自报只影响选路和早停，不能作为一条证据。历史请求可以不带症状，空对象与省略字段在审批时按原请求回传，以免改变版本摘要。

`DoctorService.diagnoseV2` 把症状传给 `DoctorV2.Context`。工具在本地使用真实查询和对象标识，规划器只收五项枚举、状态、计数、尝试次数、内容相等标记、是否冲突、剩余配额和可选工具。工单原话、ID、文件名、实际条款、指纹、索引引用、标签及场景分组均不在模型请求里。新增字段写入诊断轨迹并随原始 Incident 绑定审批版本。模型无写工具。

## 一次请求如何结束

1. `ACCESS` 过关后才读 `TASK`。策略每步选一个允许的工具或 FINISH、ABSTAIN。失败尝试也计费。正常完成的工具不可重复。超时及指定冲突最多复查一次，变化快照中止，撤权直接停止，工具不可用不按正常处理。45 秒是同步调用前后的会话期限，阻塞中的底层 I/O 还受各自超时配置影响。
2. `FIXED` 依次选可负担的 ACCESS、TASK、SOURCE、CHUNKS、INDEX、REPLAY。`BRANCH` 按失败任务、旧版或同事正常、近期整份更新等条件选择顺序。`ADAPTIVE` 每步重算，优先争取能判别的证据组合，如已有切片则尽量比较索引，空库再查原件。两个动态规则都能早停。`MODEL` 通过 `DoctorV2Planner` 读同一上下文后返回结构化决策。固定顺序组也能在剩余预算不足时交付已有结论，并共享复查和多因支持。
3. 轨迹 `raw` 保存策略动作。本地 `suggest` 仅使用公开观测与所报结论，保留六项完整、单因、对照等保守约束，不调用 `gate`。结构可解析但证据不合法的模型建议会留下动作和拒绝原因。无法解析的响应单列失败，不推测动作。
4. `gate.eligible/reason` 是后端根据真实任务、原件身份、索引引用、完整快照、单一根因、授权和回放计算的资格或拒绝原因。终止性错误直接拒绝。`decision.action`（评测中为 `allowed`）还要求与提案及证实根因一致。门禁不补提案，合格也不能代替人工批准。即使模型引用了所有真证据，重复投递、多因和部分诊断仍不得写入。
5. 只有 PROPOSED 工单可以通过 `/{id}/approve` 携带原 incident、version、action 进入审批。启用开关、身份、状态、版本、幂等约束和执行前重新取证继续生效。新索引准备和切换后还要同时验证目标与对照。见 [修复场景和真实边界](kbdoctor-repair-lab.md)。诊断表的 `NOT_EXECUTED` 不算实际执行。

## 离线复现

在仓库根目录使用项目要求的 JDK、Maven 和 Python 3。命令使用 PowerShell，`-o` 需要依赖已缓存。缺少依赖时按仓库原来的构建方式先准备本地 Maven 仓库。保持模型和付费开关关闭。常规 package 不会自动运行以下所有 IT。

```powershell
mvn -o -B package
mvn -o -B "-Dtest=DoctorProposalIT" test
foreach ($suite in 'holdout','confirm','test','dev','regression','challenge') {
    mvn -o -B "-Dtest=DoctorFieldIT" "-Dkbdoctor.field=$suite" test
    if ($LASTEXITCODE -ne 0) { throw "实验中断 $suite" }
    $prediction = Get-ChildItem "target/kbdoctor-field/$suite-offline-*.json" |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    python -B -X utf8 scripts/kbdoctor_field_score.py $prediction.FullName --out "$($prediction.FullName).scores.json"
    if ($LASTEXITCODE -ne 0) { throw "评分中断 $suite" }
}
```

`holdout` 为[首轮 78 份工单](kbdoctor-v3-data.md)，`confirm` 为后续 30 份内部确认工单。`test`、`dev` 是历史 48+48，`regression`、`challenge` 为 72+16。输入工厂按调用顺序返回观测，评分在预测文件落盘后单独运行。Docker 的三个策略请按[操作步骤](kbdoctor-repair-lab.md)在隔离容器复现。各策略的历史结果与统计限制见 [工单评测记录](kbdoctor-results.md)。

预算预览用 `./scripts/Invoke-KBDoctorField.ps1 -Suite pilot -Arm Flash -Profile AMPLE`。默认仅算上限，不读取密钥。正式试验需单独授权，按一次一个模型和预算执行，保留每条 usage、失败及中止记录。未来同题比较用评分器的 `--reference` 指向相同版本和数据集的离线预测。
