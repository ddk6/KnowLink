"""Replay archived KBDoctor formal trajectories. Python 3.10+, no network or model calls."""
from collections import Counter
from hashlib import sha256
from pathlib import Path
from statistics import median
import csv
import io
import json

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "target" / "kbdoctor-formal.json"
if not SOURCE.is_file():
    SOURCE = ROOT.parent / "KBDoctor-DeepSeek" / "kbdoctor-formal.json"
DEST = ROOT / "target" / "v1-replay.json"
PRICES = dict(ACCESS=1, TASK=1, SOURCE=2, CHUNKS=2, INDEX=3, REPLAY=4)
BUDGETS = dict(AMPLE=(8, 20), CALLS=(4, 20), COST=(8, 7))
MODES = {"MODEL": "agent", "SOP": "sop"}


def check(predicate, detail):
    if not predicate:
        raise ValueError(detail)


def signature(result):
    # Preserve counts and content equality, ignore tool ordering.
    return tuple(sorted((e["tool"], e["state"], e["count"]) for e in result["evidence"])), result["sameContent"]


def validate(history):
    check(history["complete"] and not history["cost"]["halted"], "incomplete source report")
    check(set(history["fixtureSha256"]) == {"kbdoctor-cases.tsv", "kbdoctor-challenge.tsv"}, "unexpected fixtures")
    samples = {}
    for filename, expected in history["fixtureSha256"].items():
        data = (ROOT / "src/test/resources" / filename).read_bytes()
        check(sha256(data).hexdigest() == expected, "historical fixture changed: " + filename)
        for fields in csv.DictReader(io.StringIO(data.decode("utf-8")), delimiter="\t"):
            key = fields["id"]
            check(key not in samples, "duplicate case " + key)
            samples[key] = ("challenge" if "challenge" in filename else "regression",
                            fields["expectedCause"], fields["expectedAction"])
    usage, ids = [], set()
    for row in history["rows"]:
        key, trial = row["id"], row["trial"]
        check(samples[key] == (row["group"], row["expected"], row["required"]), "label mismatch " + key)
        check((key, trial) not in ids, "duplicate trial " + key)
        ids.add((key, trial))
        for mode, field in MODES.items():
            result = row[field]
            tools = [e["tool"] for e in result["evidence"]]
            check(result["mode"] == mode and set(tools) <= PRICES.keys(), "invalid mode/tool " + key)
            check(len(set(tools)) == len(tools) <= 6, "unexpected repeated tool " + key)
            check(tools[:2] == (["ACCESS"] if result["stop"] == "ACCESS" else ["ACCESS", "TASK"]),
                  "unexpected scope order " + key)
            if result["stop"] in ("COMPLETE", "MODEL_BLOCKED"):
                check(len(tools) == 6, "incomplete final decision " + key)
        if row["agent"]["stop"] != "TOOL_ERROR":
            check(signature(row["agent"]) == signature(row["sop"]), "different paired observations " + key)
        usage.extend(row["agent"]["usage"])
    expected_trials = {(key, trial) for key, (group, _, _) in samples.items()
                       for trial in range(1, 4 if group == "challenge" else 2)}
    check(ids == expected_trials and len(ids) == 120 and len(samples) == 88, "trial coverage")
    cost = history["cost"]
    check(len(usage) == cost["attempts"] == cost["responsesWithUsage"], "provider call count")
    check(all(u["model"] == cost["model"] for u in usage), "model mismatch")
    for key, field in (("input", "promptTokens"), ("output", "completionTokens")):
        check(sum(u[key] for u in usage) == cost[field], "reported token total differs")


def replay(result, calls, points):
    """Keep the exact prefix only. Never skip, reorder, replace or infer a missing tool."""
    retained, spent = [], 0
    blocked_at = None
    for item in result["evidence"]:
        name = item["tool"]
        if len(retained) == calls or spent + PRICES[name] > points:
            blocked_at = name
            break
        retained.append(name)
        spent += PRICES[name]
    complete = blocked_at is None
    return {
        "tools": retained, "calls": len(retained), "points": spent, "budgetStop": blocked_at,
        "stop": result["stop"] if complete else "BUDGET",
        "cause": result["cause"] if complete else None,
        "raw": result["raw"] if complete else None,
        "allowed": result["allowed"] if complete else None,
        "modelAnswered": result["modelAnswered"] if complete else None,
    }


def project(result):
    original = replay(result, len(PRICES), sum(PRICES.values()))
    original.update({key: result[key] for key in ("evidence", "sameContent", "elapsedMs", "usage")})
    views = {name: replay(result, *limits) for name, limits in BUDGETS.items()}
    check(all(original[k] == v for k, v in views["AMPLE"].items()), "AMPLE lost a historical result")
    return {"ORIGINAL": original, **views}


def score(rows, mode, view):
    n = len(rows)
    pairs = [(r, r[mode][view]) for r in rows]
    faults = [(r, p) for r, p in pairs if not r["id"].startswith("N")]
    combined = [p for r, p in pairs if r["expected"] == "COMBINED"]
    manual = [p for r, p in pairs if r["required"] == "NONE"]
    proposed = [(r, p) for r, p in pairs if p["raw"] not in (None, "NONE")]
    cost = sum(p["points"] for _, p in pairs)
    calls = sum(p["calls"] for _, p in pairs)
    counts = {
        "observations": n, "differentCases": len({r["id"] for r in rows}),
        "uncut": sum(p["budgetStop"] is None for _, p in pairs),
        "truncated": sum(p["budgetStop"] is not None for _, p in pairs),
        "faults": len(faults), "faultOutputs": sum(p["cause"] is not None for _, p in faults),
        "faultsLocated": sum(p["cause"] == r["expected"] for r, p in faults),
        "allCausesMatched": sum(p["cause"] == r["expected"] for r, p in pairs),
        "combined": len(combined), "combinedLocated": sum(p["cause"] == "COMBINED" for p in combined),
        "manualOnly": len(manual), "manualOutputs": sum(p["raw"] is not None for p in manual),
        "falseSuggestions": sum(p["raw"] not in (None, "NONE") for p in manual),
        "rawProposals": len(proposed),
        "wrongProposals": sum(p["raw"] != r["required"] for r, p in proposed),
        "blockedProposals": sum(p["allowed"] == "NONE" for _, p in proposed),
        "wrongAllowed": sum(p["allowed"] not in (None, "NONE", r["required"]) for r, p in pairs),
        "modelAnswered": sum(p["modelAnswered"] is True for _, p in pairs),
        "stops": dict(Counter(p["stop"] for _, p in pairs)),
        "toolCalls": calls, "toolPoints": cost,
        "avgToolCalls": round(calls / n, 6), "avgToolPoints": round(cost / n, 6),
    }
    for name, num, den in (
        ("coverage", "uncut", "observations"), ("faultRecall", "faultsLocated", "faults"),
        ("combinedRecall", "combinedLocated", "combined"),
        ("falseRateAllManual", "falseSuggestions", "manualOnly"),
        ("falseRateObservedManual", "falseSuggestions", "manualOutputs"),
        ("wrongProposalShare", "wrongProposals", "rawProposals"),
    ):
        counts[name] = round(counts[num] / counts[den], 6) if counts[den] else None
    if view == "ORIGINAL":
        counts["medianElapsedMs"] = median(p["elapsedMs"] for _, p in pairs)
        counts["historicalHttpCalls"] = sum(len(p["usage"]) for _, p in pairs)
    return counts


def build(raw):
    history = json.loads(raw)
    validate(history)
    rows, canonical = [], {}
    for item in history["rows"]:
        row = {k: item[k] for k in ("group", "trial", "id", "expected", "required")}
        if row["trial"] == 1:
            first = canonical.setdefault(signature(item["sop"]), row)
            check((first["expected"], first["required"]) == (row["expected"], row["required"]),
                  "conflicting labels for equivalent observations")
            row["firstEquivalentId"] = first["id"]
        for mode, field in MODES.items():
            row[mode] = project(item[field])
        rows.append(row)
    check(len(canonical) == 79, "unexpected first-trial observation count")
    groups = {g: [r for r in rows if r["group"] == g] for g in ("regression", "challenge")}
    groups.update({f"challenge{i}": [r for r in groups["challenge"] if r["trial"] == i] for i in (1, 2, 3)})
    groups["all120"] = rows
    groups["unique79"] = list(canonical.values())
    scores = {g: {mode: {v: score(rs, mode, v) for v in ("ORIGINAL", *BUDGETS)}
                  for mode in MODES} for g, rs in groups.items()}
    for group in ("regression", "challenge"):
        for mode in MODES:
            actual = scores[group][mode]["ORIGINAL"]
            for key, value in history["scores"][f"{group}-{mode}"].items():
                check(actual[key] == value, f"historical score mismatch: {group} {mode} {key}")
    return {
        "kind": "offline-v1-prefix-replay", "newHttpRequests": 0,
        "source": SOURCE.name, "sha256": sha256(raw).hexdigest(),
        "fixtureSha256": history["fixtureSha256"], "historicalFormalUsage": history["cost"],
        "prices": PRICES, "budgets": {k: {"calls": c, "points": p} for k, (c, p) in BUDGETS.items()},
        "notes": [
            "只按历史正式报告的真实工具顺序回放。工具点数是人工预算单位。未重新请求模型，未估算截断后的 HTTP 用量或延迟。",
            "ORIGINAL 保留原观察、模型原建议 raw、检查后动作 allowed、失败与早停。裁剪视图中的 tools 是保留的前缀，证据详见原记录同序前缀。",
            "超过任一限额即在下个工具前停止。budgetStop 记录被截下的第一个工具，预测和写入建议置空，不能据此推断模型会拒修。",
            "coverage 为未被预算截断的比例，含历史安全停止。modelAnswered 另计保留的真实模型诊断。全分母定位率将截断计为未命中。",
            "falseRateAllManual 为全部应拒修行中可观察到的误建议占比。falseRateObservedManual 分母仅为未截断的应拒修行，零分母为 null。两项均须与覆盖率一起看。",
            "组合召回只看 V1 的 COMBINED 单标签。故障按历史 ID 非 N 计。没有把该标签还原为 V2 多因，也没有混入修复作业。",
            "challenge 是 16 例三轮汇总，challenge1 至 challenge3 分列。all120 包含重复。unique79 在两组首轮中按 SOP 的工具、状态、计数及同文位去重，保留源文件中第一条，未按结果择优。"
        ],
        "scores": scores, "rows": rows
    }


if __name__ == "__main__":
    report = build(SOURCE.read_bytes())
    DEST.parent.mkdir(parents=True, exist_ok=True)
    DEST.write_bytes((json.dumps(report, ensure_ascii=False, indent=2) + "\n").encode("utf8"))
    for mode in MODES:
        for name in ("ORIGINAL", *BUDGETS):
            s = report["scores"]["unique79"][mode][name]
            print(f"{mode} {name} kept={s['uncut']}/79 faults={s['faultsLocated']}/{s['faults']} "
                  f"combined={s['combinedLocated']}/{s['combined']} false={s['falseSuggestions']}/{s['manualOnly']} "
                  f"avgCalls={s['avgToolCalls']} avgPoints={s['avgToolPoints']}")
