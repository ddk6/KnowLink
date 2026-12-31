# KBDoctor 工单诊断实验

[项目首页](../README.md) · [诊断与执行流程](kbdoctor-field.md) · [各轮结果](evaluation/metrics.csv) · [Flash 低思考逐题结果](evaluation/predictions.csv)

## 实验问题

当排查只能读取四项证据时，如何选取后两项？以 H002 为例，已经查过权限和任务，确认任务重复接收。此时读取 SQL 切片和 ES 片段可发现伴随的索引漂移。若先查 MinIO，剩余一次机会就不足以比较两个存储。H063 恰好相反，原件丢失但 SQL 和 ES 一致，优先比较正文会漏掉原件问题。

### 输入和评分

- [主集合](../src/test/resources/kbdoctor-v3/holdout.tsv) 包含 78 份合成工单，54 个故障中有 18 个组合故障。另有 30 份确认工单。多份工单可能共享相同的底层观测，详见 [配对设计](kbdoctor-v3-data.md)。
- 各策略接收同一组脱敏现象和按需查询的工具结果。ACCESS、TASK 优先，失败的尝试和重试也计入预算。模型请求次数单独记录。模型实验访问真实 API，工具按合成快照返回状态。
- 预测完成后在独立进程载入标签。根因命中要求集合完全相等，漏报或多报均判错。对照、权限拒绝、归属歧义和证据不足的工单不进入故障分母。缺失工单、网络失败和预算耗尽均不能计为成功。
- 错误建议率统计应当拒绝写入却给出非空原始建议的次数。另看正确送审数和错误放行数。四次调用无法满足完整修复条件，因此该档没有送审不说明修复能力。
- 工具成本点数模拟相对开销。ACCESS、TASK 各 1 点，SOURCE、CHUNKS 各 2 点，INDEX 3 点，REPLAY 4 点。调用次数相同仍可能有不同的总开销。

## 固定预算下的实测

主集合每单最多 4 次，以下使用相同的 54 个故障。多轮是对原工单的重复观测，无法增加独立样本数。

| 策略与条件 | 逐轮定位数 / 54 | 说明 |
|---|---|---|
| 固定、条件、本地自适应 | 22、31、34 | 三个离线策略各跑一次 |
| Flash、Pro 非思考 | 14、8 | 各跑一次，严格的结构与证据校验会拒绝不合规决策 |
| Flash 低思考，最大输出 2,048 | 28、21、25 | 三轮分别有 13、22、18 份工单遇到输出上限 |
| Flash 低思考，最大输出 4,096 | 20、0、30 | 首两轮遇到网络问题，第二轮仅开始 23/78 份工单 |
| 同为 4,096，降低到 6 个工作线程 | 33、30 | 后续专项复测，曾观察到的故障影响了实验配置选择 |

后两轮相对固定顺序分别多定位 11、8 个故障。两轮组合故障完整匹配为 9/18 和 8/18。两轮所有工具共使用 494 和 487 点，固定顺序 443 点，条件分支 533 点，本地自适应 526 点。模型调用还带来额外时延。把 4,096 的五轮都按计划分母统计，合计定位 113/270 个故障题次。复测结果不可外推为普遍优势。

在预算充足的 `AMPLE` 档位，三个本地策略都定位了 54/54 个故障，正确送审 12/12。Flash 低思考 4,096 的低并发批次定位了 51/54，正确送审 9/12。已有证据支持优先在本地策略上做可回归的部署验证。

### 如何核对数据

[汇总表](evaluation/metrics.csv) 保存三种本地策略及原始模型策略的实验分组。`original` 使用默认输出上限，`long` 是在隔离副本中增加到 4,096 的 Flash 低思考实验。应用代码保留默认上限，默认命令不会自动切换到复测参数。未计入改变决策协议的探索分支。表中 `plannedFaults` 是计划故障数，`faults` 是实际观测故障数，`missing` 是未开始的工单数。

[逐题表](evaluation/predictions.csv) 包含主集合 `long / CALLS` 五轮的所有已开始工单。每行只包含合成编号、根因、工具路径、时间、预算和审批判断，不包含 API 凭据。第 2 轮缺少 55 份工单。可在仓库根目录用 Python 3.10+ 核对逐轮分子。

```python
import csv
from pathlib import Path

with Path("docs/evaluation/predictions.csv").open(encoding="utf-8", newline="") as file:
    rows = list(csv.DictReader(file))
for trial in range(1, 6):
    group = [r for r in rows if int(r["trial"]) == trial]
    assert len(group) == len({r["id"] for r in group})
    hits = sum(r["fault"] == "True" and r["exact"] == "True" for r in group)
    print(trial, len(group), hits, "/ 54")
```

## 本地复现规则组

下列 PowerShell 命令以本地工具快照为输入，无需付费接口。运行后查看 `target/kbdoctor-field`。评分程序校验样本覆盖、实际调用次数和成本。用 `confirm` 替换 `holdout` 可核对第二组。

```powershell
mvn -B "-Dtest=DoctorFieldIT" "-Dkbdoctor.field=holdout" test
if ($LASTEXITCODE -ne 0) { throw "预测未完成" }
$prediction = Get-ChildItem "target/kbdoctor-field/holdout-offline-*.json" |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
python -B -X utf8 scripts/kbdoctor_field_score.py $prediction.FullName --out "$($prediction.FullName).scores.json"
```

真实模型实验需要独立授权和费用。先阅读 [模型开关与预算](kbdoctor-field.md)，再用 [PowerShell 脚本](../scripts/Invoke-KBDoctorField.ps1) 预览。重新请求模型可能产生不同结果。历史六工具协议的离线复算可使用 `scripts/kbdoctor_v1_replay.py`，需先准备对应版本的 `target/kbdoctor-formal.json`。

## 真实中间件恢复实验

[30 个容器场景](kbdoctor-repair-lab.md) 单独验证写入路径。固定、条件和本地自适应三组各执行一次，分别使用临时 MySQL、MinIO、Redis、Kafka 和 Elasticsearch。审批由测试代理完成，使用真实 Tika 解析和短语回放，向量服务由固定二维结果替代。

每组均有 21 次进入执行，13 次验证通过、5 次失败、3 次回滚。另有 8 次无提案、1 次人工拒绝。失败和回滚包含主动注入的异常。成功要求命中目标、独立对照不变且最终保留变更。这些数字描述测试覆盖范围，无法推断线上成功率或大模型自主恢复率。
