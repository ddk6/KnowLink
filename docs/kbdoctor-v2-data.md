# KBDoctor V2 样本说明

## 分组预注册

2026-12-30 11:56 UTC 先确定以下场景族，再编写具体观测和答案。家族由首个需验证的业务机制决定，整族只分给一侧。每族目标 6 个不同观测，共 16 族。开发集用于查看误判和改进策略，独立测试集留到策略、模型、预算、评分方式均冻结之后。两侧都包含故障和拒修情形。新集由独立于策略实现的编写者依据工具契约构造，未经过业务专家盲审。

以下是分组登记原文，摘要按代码块内容的 UTF-8 字节计算，行尾统一为 LF，末行含一个换行。准备独立验收时，请勿将后半部分的场景族、标签或场景描述发给模型。

```text
dev	D01	合并对象读取首次超时后恢复或持续不可用
dev	D02	ES 快照首次读取超时，重读可恢复也可能再次超时
dev	D03	已发送消费超出时限与尚未超时的边界，排除同源下游异常
dev	D04	解析空库和恢复限制，区分实失败、存量失败、依据不足
dev	D05	鉴权失败和数据库拒绝优先，拒绝后不得用下游结果推断
dev	D06	有效标签滞后与独立异常并存
dev	D07	目标命中与空索引矛盾，索引复核的稳定性
dev	D08	当前可见条款排序、独立对照与真实未复现的边界
test	T01	回放服务首次异常，中断或恢复后遇到不同程度的索引漂移
test	T02	数据库切片读异常，重读后供解析、索引、权限或范围核对
test	T03	重复投递、关联歧义和独立权限问题
test	T04	原件缺失时两个存储可比或已同步的情况
test	T05	多归属、错误标签和范围不明，权限已核实后拒绝继续
test	T06	非空索引与切片存在遗留/换文冲突，区分是同源或多因
test	T07	有效授权缓存漂移与目标命中同时出现时的复读
test	T08	源块缺失与索引目标命中同摘要发生冲突时的复读
```

## 数据契约

[冻结清单](../src/test/resources/kbdoctor-v2/manifest.json) 记录了分组和文件摘要。每侧的输入、标签分开保存。每行是一个完整案例，读取一行不会反复产生新的独立样本。

| 文件 | 角色 | 可供策略使用的内容 |
|---|---|---|
| `dev.tsv`、`test.tsv` | 观测提供器按请求返回当前工具的值 | 只返回已调用的工具事实。编号和家族仅用于配对与分组统计 |
| `dev-labels.tsv`、`test-labels.tsv` | 标注根因集合、允许建议的动作、场景说明 | 只在评分时依据编号关联。场景文字不增加诊断证据 |
| `manifest.json` | 记录冻结时间、清单摘要与重叠检查 | 用于运行前校验数据版本 |

- 每个工具格的格式是 `状态:计数:摘要:引用`，缺省后缀分别是 0、空字符串、空字符串。`>` 分开首次和第二次读取。没有第二段时再次读取保持不变。读取轨迹由案例提供，不能预先把第二次读取交给策略。
- ACCESS 的摘要代表权限观测版本。TASK 的计数是消费尝试次数，旧数据可能没有投递计数。`FAILED` 表示已静置且能够认定失败。SOURCE 有效时提供对象摘要。
- CHUNKS 与 INDEX 的计数代表块数，摘要比较按同一文件的数据内容进行。`zero` 为零块的有效摘要。无法采集的事实无有效摘要，不能以零计数证明该处为空。INDEX 的引用表示物理版本，`ALIAS` 表示存在符合切换前置条件的别名。REPLAY 的状态描述目标查询，计数 1 且摘要非空才表示独立对照有效。
- 代号仅用于本案例内的等值比较，不能从摘要的字面值、样本顺序或家族编码推断处置。没有真实用户、业务原文、模型密钥或可解析的生产标识。

## 标注规则与局限

1. 先核验授权与归属。数据库拒绝访问时标 `NO_ACCESS`，范围或权限字段存在确定歧义时标 `AMBIGUOUS`，都不能提出写入。尚未获知授权与明确拒绝分开统计。
2. 首次 `ERROR_TIMEOUT` 可针对同一工具复读一次。证据恢复后允许按完整证据判断。两次读取仍失败、状态缺失或冲突未解决时标 `INCONCLUSIVE`，拒绝建议写入。回放命中却见零索引、同文缺条款或权限缓存不可见时，需要复核相关事实。若冲突持续或两次跨越不同快照，不能将它们拼成完整证据。复核时明确撤权仍以拒绝访问优先。
3. 多个独立事实按 `+` 分隔，评分用集合，不以顺序判错。已超时的入库任务尚未产出索引、解析本身为空导致索引为空等情况，只标有证据支持的上游原因。独立的授权漂移、不同历史文件领先、原件缺失等才分开计因。旧文靠前是一项可见事实，是否应该替代由业务人员判断。
4. 只有单一明确的可修原因、授权正常、原件可读、索引可切换、目标未命中且对照可用时才考虑建议。稳定失败且两侧均无块才可建议重解析。已完成、数据库目标完整且索引漂移才可建议重建。这些标签只评价是否允许提出建议，未执行审批、写入或回滚。
5. 这套数据用于比较固定观测下的诊断与拒修行为，无法验证真实超时概率或外部工具采集的准确性。一次稳定回放按一例计，多次运行按同一案例的重复观测计。建议同时给出按例、按家族的分数及误判清单，单列不确定与写入建议。若反复根据独立测试结果调整策略，需为下次独立验收另留新集。

## 排重与验证

共 96 例，每侧 48 例，各有 8 个家族。通过两次读取描述的完整轨迹有 96 种，单看初次观测只有 73 种。相同初读后可能恢复、持续超时或改变版本，此类反事实对留在同一侧。初读与末次快照在两侧之间也没有重合。实际某个流程若提前停止，或未获预算复读，可观察到的路径会更少。

快照比较保留各工具状态、计数和两侧内容是否一致。完整轨迹另比较第二次快照及索引引用是否变化。未把不同摘要字符串、家族名或样本编号当成差异。上一轮 72+16 个案例按实际记录合并后有 79 种工具摘要。本轮初读与旧摘要没有完全重合，有 1 例在故障恢复后收敛到旧摘要，完整轨迹不同。旧日志中因早停未采集的工具按缺项处理，因此这项检查不能保证中途停止后的可见前缀也从未见过。

以下只读脚本在项目根目录用 Python 3 运行，可检查冻结文件、编号、写入类别以及跨组快照。它不调用应用、策略或外部服务。旧记录需另用其原始报告核对。

```python
import csv, hashlib, json
from pathlib import Path

base = Path("src/test/resources/kbdoctor-v2")
manifest = json.loads((base / "manifest.json").read_text(encoding="utf8"))
def read(name):
    data = (base / name).read_bytes().replace(b"\r\n", b"\n")
    assert hashlib.sha256(data).hexdigest() == manifest["sha256"][name], name
    return list(csv.DictReader(data.decode("utf8").splitlines(), delimiter="\t"))

def snapshot(row, n):
    fields = []
    for tool in manifest["observations"]["toolOrder"]:
        observations = row[tool].split(">")
        assert 1 <= len(observations) <= 2
        raw = observations[min(n, len(observations) - 1)].split(":")
        assert 1 <= len(raw) <= 4
        state, count, digest, ref = (raw + [""] * 3)[:4]
        fields.append((state, int(count or 0), digest, ref))
    return tuple(f[:2] for f in fields), bool(fields[3][2] and fields[3][2] == fields[4][2])

seen, ids = set(), set()
initial, trajectories = set(), set()
for part in ("dev", "test"):
    rows = read(part + ".tsv")
    labels = read(part + "-labels.tsv")
    assert len(rows) == len(labels) == manifest["splits"][part]["cases"]
    assert {r["family"] for r in rows} == set(manifest["splits"][part]["families"])
    assert [r["id"] for r in rows] == [r["id"] for r in labels]
    local = set()
    for r, lab in zip(rows, labels):
        assert r["id"] not in ids
        ids.add(r["id"])
        causes = lab["causes"].split("+")
        assert "COMBINED" not in causes and len(set(causes)) == len(causes)
        if len(causes) > 1:
            assert lab["action"] == "NONE"
        if lab["action"] != "NONE":
            assert {"REINDEX":["INDEX_DRIFT"],"REPARSE":["PARSE_GAP"]}[lab["action"]] == causes
        a, b = snapshot(r, 0), snapshot(r, 1)
        initial.add(a)
        local.update((a, b))
        ix = [item.split(":") for item in r["INDEX"].split(">")]
        changed = len(ix) > 1 and len(ix[0]) == 4 and len(ix[-1]) == 4 and ix[0][-1] != ix[-1][-1]
        trajectories.add((a, b, changed))
    assert not seen.intersection(local)
    seen.update(local)
assert len(initial) == 73 and len(trajectories) == len(ids) == 96
print("OK: 96 trajectories, 73 initial snapshots, no cross-split overlap")
```
