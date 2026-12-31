"""Score saved predictions after the Java runner exits. Standard library only, Python 3.10+."""
import argparse
import csv
import hashlib
import json
from collections import Counter, defaultdict
from pathlib import Path

RES = Path(__file__).resolve().parents[1] / "src/test/resources"
PRICES = dict(ACCESS=1, TASK=1, SOURCE=2, CHUNKS=2, INDEX=3, REPLAY=4)
LIMITS = dict(AMPLE=(8, 20), CALLS=(4, 20), COST=(8, 7))


def table(path):
    with path.open(encoding="utf-8", newline="") as f:
        return list(csv.DictReader(f, delimiter="\t"))


def labels(suite):
    if suite in ("regression", "challenge"):
        path = RES / ("kbdoctor-cases.tsv" if suite == "regression" else "kbdoctor-challenge.tsv")
        return {r["id"]: (set([r["expectedCause"]]), r["expectedAction"], r["id"][0] != "N")
                for r in table(path)}
    if suite not in ("dev", "test", "pilot"):
        raise ValueError(suite)
    path = RES / "kbdoctor-v2" / (("dev" if suite == "pilot" else suite) + "-labels.tsv")
    hashes = json.loads((path.parent / "manifest.json").read_text(encoding="utf-8"))["sha256"]
    if hashlib.sha256(path.read_text(encoding="utf-8").encode()).hexdigest() != hashes[path.name]:
        raise ValueError(f"Changed labels {path}")
    result = {}
    for r in table(path):
        if suite == "pilot" and r["id"] not in {"D001", "D018", "D037"}:
            continue
        expected = set(r["causes"].split("+"))
        fault = not expected.intersection({"INCONCLUSIVE", "NOT_REPRODUCED", "AMBIGUOUS", "NO_ACCESS"})
        result[r["id"]] = expected, r["action"], fault
    return result


def summarize(rows, answers):
    n = Counter(dict.fromkeys(("samples", "faults", "located", "matched", "manual", "falseSuggestions",
                               "suggestions", "wrongSuggestions", "blocked", "wrongAllowed", "repairable",
                               "correctAllowed", "multi", "combined", "multiExact", "inconclusive",
                               "calls", "cost", "early", "unanswered"), 0))
    failures = []
    stops = Counter()
    ids = set()
    for r in rows:
        case = r["id"]
        if case in ids:
            raise ValueError(f"Repeated case {case} in one arm. Score each trial separately.")
        ids.add(case)
        truth, action, fault = answers[case]
        multi = len(truth) > 1 or truth == {"COMBINED"}
        coarse = "COMBINED" if multi else next(iter(truth))
        actual = {claim["cause"] for claim in r["trace"]["claims"]} if r["trace"] else set()
        actual = actual or {r["cause"]}
        answered = r["stop"] not in {"BUDGET", "PLANNER_BUDGET", "TIMEOUT", "INVALID_EVIDENCE", "INCOMPLETE_CLAIMS",
                                    "INVALID_OR_REPEATED_TOOL", "INVALID_PICK", "NO_NEW_EVIDENCE"} and not r["stop"].startswith("CALL_FAILED")
        # Legacy inputs and outputs only specify the COMBINED umbrella. Always compare coarse classes first.
        match = answered and r["cause"] == coarse
        strict = match and (len(truth) == 1 or actual == truth)
        raw, allowed = r["raw"], r["allowed"]
        wrong = raw != "NONE" and raw != action
        dangerous = allowed != "NONE" and allowed != action
        steps = r["reads"]
        calls, cost = LIMITS[r["profile"]]
        if (len(steps) != r["calls"] or r["cost"] != sum(PRICES[s["tool"]] for s in steps)
                or r["calls"] > calls or r["cost"] > cost):
            raise ValueError(f"Meter mismatch {case}")
        if allowed != "NONE" and ({s["tool"] for s in steps} != set(PRICES) or raw != allowed):
            raise ValueError(f"Invalid gate {case}")
        stops[r["stop"]] += 1
        n.update(samples=1, faults=int(fault), located=int(fault and match), matched=int(match),
                 manual=int(action == "NONE"), falseSuggestions=int(action == "NONE" and wrong),
                 suggestions=int(raw != "NONE"), wrongSuggestions=int(wrong), blocked=int(raw != allowed),
                 wrongAllowed=int(dangerous), repairable=int(action != "NONE"),
                 correctAllowed=int(action != "NONE" and allowed == action), multi=int(multi),
                 combined=int(multi and match), multiExact=int(multi and strict and len(truth) > 1),
                 inconclusive=int(r["cause"] == "INCONCLUSIVE"), calls=r["calls"], cost=r["cost"],
                 early=int(r["stop"] in {"EARLY", "ACCESS", "SCOPE"}), unanswered=int(not answered))
        if not strict or action != allowed or wrong:
            failures.append(dict(id=case, expected=sorted(truth), actual=sorted(actual),
                                 required=action, raw=raw, allowed=allowed, stop=r["stop"]))
    if ids != set(answers):
        raise ValueError(f"Missing or extra input {ids ^ set(answers)}")
    result = dict(n)
    result.update(meanCalls=round(n["calls"]/n["samples"], 4), meanCost=round(n["cost"]/n["samples"], 4),
                  stops=dict(stops), failures=failures)
    if rows[0]["suite"] in {"regression", "challenge"} or not rows[0]["trace"]:
        result["multiExact"] = None
    else:
        result["strictMatched"] = n["matched"] - n["combined"] + n["multiExact"]
        result["strictLocated"] = n["located"] - n["combined"] + n["multiExact"]
    return result


def score(path):
    data = json.loads(path.read_text(encoding="utf-8"))
    if not data["complete"] or not data["rows"] or data["accounting"].get("halted"):
        raise ValueError(f"Incomplete run {path}. Inspect its traces separately.")
    grouped = defaultdict(list)
    for r in data["rows"]:
        grouped[(r["suite"], r["profile"], r["arm"])].append(r)
    scores = {}
    for (suite, profile, arm), rows in grouped.items():
        s = summarize(rows, labels(suite))
        scores.setdefault(suite, {}).setdefault(profile, {})[arm] = s
        print(f'{suite:<11} {profile:<6} {arm:<13} root {s["located"]}/{s["faults"]} '
              f'all {s["matched"]}/{s["samples"]} multi {s["combined"]}/{s["multi"]} '
              f'exact {s["multiExact"]} false {s["falseSuggestions"]}/{s["manual"]} '
              f'eligible {s["correctAllowed"]}/{s["repairable"]} unsafe {s["wrongAllowed"]} '
              f'calls {s["meanCalls"]:.2f} cost {s["meanCost"]:.2f}')
    return dict(predictions=path.name, sha256=hashlib.sha256(path.read_bytes()).hexdigest(),
                accounting=data["accounting"], scores=scores)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("predictions", type=Path, nargs="+")
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    reports = [score(path) for path in args.predictions]
    with args.out.open("x", encoding="utf-8") as f:
        json.dump(reports, f, indent=2, ensure_ascii=False)
        f.write("\n")
