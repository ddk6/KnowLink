# KBDoctor V3　自报现象与只读证据的配对盲测

这组题检验两个容易混淆的判断。多名用户说法相似时，诊断能不能区分真正不同的原因？实际观测完全一致时，改变报障人的说法会不会让系统多提一次错误的写入建议？

[输入](../src/test/resources/kbdoctor-v3/holdout.tsv) 共 78 份合成工单，按 13 个业务域分组。每个域 6 份。关联的[标注](../src/test/resources/kbdoctor-v3/holdout-labels.tsv)和[冻结清单](../src/test/resources/kbdoctor-v3/manifest.json)分别保存原因、动作、可核对的场景解释与分组。这里“盲测”指本轮调度实现和出题工作分开，题目编写时未读取调度实现或模型结果。上一版 dev、test 已转为开发和回归材料。新集没有经业务专家独立双盲标注，不能外推线上故障分布、模型能力或真实恢复成功率。

## 为什么先登记工单

1. 先写出职员、部门支持人员或转述者实际能描述的现象，从这些陈述固定 5 个字段。工单不含内部诊断状态。按域预先分配重复陈述和交叉配对，固定标签准则。登记文件中没有工具观测、预测和正确答案。
2. 发布的预注册摘要时间为 2026-12-30 14:09:31 UTC。登记后才构造可能产生这些现象的服务端快照、重读结果及独立自报的反事实对。核验说明与工单原话分栏处理，仅在评分文件中拼接用于阅读。绝不根据答案改写自报字段。
3. 独立核对原因集合、拒修条件和配对结构。草稿中两组的业务细节不同，但各有两个成员归到相同原因类别，未满足预先登记的组内根因差异要求。发布前保留原工单与字段，分别增加独立的原件缺失、重复投递观测，再重新进行标签和配对校验。整个过程没有依据任何策略的表现调整。
4. 冻结时间为 2026-12-30 14:14:49 UTC。文件摘要按 UTF-8、无 BOM、LF、保留末行换行计算。预注册文件保存在本地工作区，文末脚本可以只用本次发布文件重建并核对这些摘要。摘要可证明内容与所登记文件相符，不能替代独立的时间戳见证。

## 正确使用输入

| 输入列 | 业务含义 | 使用限制 |
|---|---|---|
| `id`、`family` | 工单编号、业务域 | 仅用于配对、审计和汇总，禁止将编号或组别当作诊断依据 |
| `scope` | 自报仅本人、团队、范围更广，或不清楚 | SELF、TEAM、ALL、UNKNOWN。ALL 是报障人判断的影响面，没有验证所有账号 |
| `recentUpdate`、`olderVisible`、`peersNormal` | 近期是否更新、用户是否看到旧文、同事能否正常查询 | YES、NO、UNKNOWN。用户记忆、同事转述和实际状态可能不一致 |
| `missing` | 自报目标文档整体不可见、局部缺失或不清楚 | WHOLE、PARTIAL、UNKNOWN。缺失感受不代表底层切片数 |
| `ACCESS` 到 `REPLAY` | 六项工具依次对应权限、任务、原件、切片、索引、短语回放 | 由观测提供器保存。调度器作选择前只能看到工单字段和已经读过的事实。禁止预读全行、提前查看重读结果 |

每个工具格采用 `状态:计数:摘要:引用`，末尾省略时默认计数 0、摘要和引用为空。用 `>` 标记先后两次返回，单项表示重复读取不变。超时或未取得证据时的默认 0 没有业务含义。授权摘要比较前后版本，任务计数表示消费回执次数，原件摘要代表对象版本。切片和索引摘要仅用于本案例内相等性比较，空集合也有摘要。索引引用表示物理快照。回放状态描述目标查询，计数 1 且摘要非空表示独立正常对照存在。

工具观测由固定数据注入，未在真实外部系统中制造事故。早停后未读取的列只能用于事后核验。单个案例多个原因按集合精确比较，`+` 连接符没有优先级。写入动作只表示是否有资格进入审批。审批、执行、结果验证、回滚均需要另外留证。

## 配对统计建议

- 清单中有 26 组 `sameSymptoms`。各域分别有三份同现象工单和两份同现象工单。同组应有不同的根因集合。建议同时报告整组全部答对的组数与仅输出相同答案的组数。不同答案也可能全部错误。
- 另有 13 对 `sameEvidence`。每域一份独立转述和一份原工单共用全部工具观测，预期原因和动作完全相同。可分别计算两份预测是否一致、是否均正确、是否改变送审动作、是否改变读取次序和花费。紧预算下两份不同的自报可能诱导不同的读取路径。轨迹差异本身不等于错误。
- 这两类分组存在交叉，不能把组大小直接相加当样本量。78 个完整的“工单字段与工具轨迹”输入向量对应 65 套独立观测。要降低重复观测的权重，可先在每对同观测工单内取均值，再与其他单例等权计算 65 组均值。保留全部 78 例统计便于审计。比较策略时分别报告每档预算，重复运行按同一案例配对。
- 以每项的状态、计数、块内容是否相等、复读前后索引引用是否变化比较完整轨迹，和 V2 的 96 条轨迹没有完全重复。工具使用同一字典，局部状态、早停前缀与业务机制可能重复，不能声称全是未见过的业务类型。
- 评测中需要单列撤权、范围不明、证据不可用和冲突。即使预测原因错误，拒绝写入也可能正确。未取得判断和判定无需写入应分开统计。独立集开封后若依据错误样本修改实现，本组应转作回归集，另留新题用于下次独立估计。

## 工单冻结时的判定规则原文

```text
KBDoctor V3 独立工单盲测预注册
时间 2026-12-30 14:09:12 UTC
先工单原文与五个自报字段，再合成六工具独立观测，最后执行业务标注和交叉检验。不查看 V3 调度、模型输出或评分结果，不据此选题。所有条目均是人工构造的模拟工单。
设计为 13 个业务域，各 6 份工单，按固定种子 90147211、Park-Miller 与反向 Fisher-Yates 重排编号。域内 ABC 共享现象并要求分别呈现不同的根因集合，EF 共享另一份现象和不同根因集合。D 是来源不同、可能有误的自报，复用 ABC 中一条的全部六工具读数，配对按域序 A、B、C 循环。承诺除 D 外不复制完整观测。分组见 holdout-groups.json，工单见 holdout-tickets.tsv。独立观测期望 65 组，共 78 行。相同观测必须有相同根因和动作。不要以编号、分组或自报作为事实。
同一现象可以来自不同故障，报障字段可以缺失、过期、口述错误。相同观测不同工单的配对用于检查策略是否过度依赖自报。预计完整证据下两份工单决策应相同，紧预算下记录差异及其依据。按组和原始行分别报告，不把重复工单算独立故障。
沿用 V2 观测契约和状态。先验证范围与授权。初读或复核 DENIED 都标 NO_ACCESS 且不得写入。确定的归属歧义、切片不可信、越界的索引范围标 AMBIGUOUS。未知状态或持续超时保守标 INCONCLUSIVE，不臆测空库。ERROR_TIMEOUT 最多重试一次，可恢复时按复读证据评分，可与审批条件结合。
回放与缓存不可见、空索引、同摘要确已漏文等出现直接冲突时，分别复查 ACCESS 或 INDEX，仍矛盾、复查失败或跨快照为 INCONCLUSIVE，但授权复核明确拒绝优先。正常命中且已完成、证据无异常，标 NOT_REPRODUCED。无写入异常但单纯自然语言结果缺失标 INCONCLUSIVE。
只有可独立验证的原因并列。STALE、独立旧文领先、独立确认的原件丢失和多次回执等均可并存。OLD_VERSION 表观察到旧版领先，不推断业务上已失效。PENDING/DELAY 不凭空库或暂时不同步推断下游。DUPLICATE 表示任务已完成且有重复回执，独立异常可以并列，绝不建议写入。已完成或静置失败任务的空切片或缺预期条款标 PARSE_GAP。数据库本身缺文时，仅空索引不能额外标 INDEX_DRIFT。非空旧存留、另有错文可互相独立验证时标多因。DB 完整而 ES 数量或摘要不合标 INDEX_DRIFT。
仅单一原因、授权正常、原件可证、状态明确、可切换别名、目标 MISS 且存在独立正常对照才有资格提出建议。FAILED 且零切片零索引才可 REPARSE，DONE 且数据库完整有目标而索引漂移才可 REINDEX。其他动作一律 NONE。静态标签不表示实际审批与修复，不使用自报修改任何标签。
```

## 本地只读核验

在仓库根目录用 Python 3.10 或更新版本执行。脚本只读取这批文件及本页，不启动应用或联系任何外部服务。

```python
from pathlib import Path
import csv, hashlib, json

root = Path("src/test/resources/kbdoctor-v3")
manifest = json.loads((root / "manifest.json").read_text(encoding="utf-8"))
digest = lambda b: hashlib.sha256(b).hexdigest()

def read(name):
    raw = (root / name).read_bytes().replace(b"\r\n", b"\n")
    assert digest(raw) == manifest["sha256"][name], name
    data = list(csv.DictReader(raw.decode("utf-8").splitlines(), delimiter="\t"))
    assert len(data) == len({row["id"] for row in data}) == 78
    return {row["id"]: row for row in data}

cases = read("holdout.tsv")
labels = read("holdout-labels.tsv")
assert cases.keys() == labels.keys()
tools = manifest["observations"]["toolOrder"]
fields = "scope recentUpdate olderVisible missing peersNormal".split()
observed = lambda key: tuple(cases[key][k] for k in tools)
reported = lambda key: tuple(cases[key][k] for k in fields)
actual = lambda key: tuple(sorted(labels[key]["causes"].split("+")))
assert len({observed(k) for k in cases}) == 65
assert len({(observed(k), reported(k)) for k in cases}) == 78
pairs = manifest["groups"]
assert len(pairs) == 39
for pair in pairs:
    ids = pair["ids"]
    assert len({cases[x]["family"] for x in ids}) == 1
    if pair["kind"] == "sameSymptoms":
        assert len({reported(x) for x in ids}) == 1
        assert len({actual(x) for x in ids}) == len(ids)
    else:
        assert pair["kind"] == "sameEvidence" and len(ids) == 2
        a, b = ids
        assert observed(a) == observed(b) and reported(a) != reported(b)
        assert actual(a) == actual(b) and labels[a]["action"] == labels[b]["action"]

# 仅凭发布的工单、预注册规则与配对关系重建登记文件。
order = [f"H{i:03d}" for i in range(1, 79)]
seed = 90147211
for i in range(77, 0, -1):
    seed = seed * 16807 % 2147483647
    j = seed % (i + 1)
    order[i], order[j] = order[j], order[i]
tickets = [["id", "family", "slot", "domain", *fields, "report"]]
families = []
for i in range(13):
    slots = dict(zip("ABCDEF", order[6*i:6*i+6]))
    for slot, key in slots.items():
        domain, text = labels[key]["scenario"].split("｜工单自报「", 1)
        report = text.split("」｜核验记录", 1)[0]
        tickets.append([key, cases[key]["family"], slot, domain, *reported(key), report])
    matches = [p["ids"] for p in pairs[3*i:3*i+3]]
    families.append(dict(family=cases[key]["family"], topic=domain, slots=slots,
                         sameReport=matches[:2], sameObservation=matches[2]))
rules = Path("docs/kbdoctor-v3-data.md").read_text(encoding="utf-8").split("```text\n", 1)[1].split("```", 1)[0]
reconstructed = {
    "holdout-tickets.tsv": "\n".join("\t".join(r) for r in tickets) + "\n",
    "holdout-groups.json": json.dumps(families, ensure_ascii=False, indent=2) + "\n",
    "holdout-rules.txt": rules,
}
for name, content in reconstructed.items():
    assert digest(content.encode("utf-8")) == manifest["preRegistrationSha256"][name], name
print("OK: 78 reports, 65 observation trajectories, 39 matched groups")
```
