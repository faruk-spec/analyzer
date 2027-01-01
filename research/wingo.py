"""Offline Big/Small research on completed WinGo periods."""
import argparse
import csv
from datetime import datetime
from itertools import combinations
from pathlib import Path

import numpy as np
from lightgbm import LGBMClassifier
from scipy.stats import binomtest, fisher_exact
from sklearn.ensemble import RandomForestClassifier
from sklearn.linear_model import LogisticRegression
from xgboost import XGBClassifier

ROOMS = {"30S": ("10005", 30), "1M": ("10001", 60),
         "3M": ("10002", 180), "5M": ("10003", 300)}
# Retain the original four-room statistical corrections for comparability.
PREDICTION_ROOMS = ("30S", "1M")
WINDOW = 12
MIN_ROWS = 2000
MIN_CALLS = 200


def load(path):
    rooms = {name: {} for name in PREDICTION_ROOMS}
    with path.open(encoding="utf-8-sig", newline="") as f:
        reader = csv.DictReader(f)
        fields = set(reader.fieldnames or [])
        if not {"room", "period_id", "size"} <= fields or not fields & {"digit", "number"}:
            raise ValueError("Expected room, period_id, size and digit or number")
        for row in reader:
            room, pid = row["room"], row["period_id"]
            if room in ROOMS and room not in rooms:
                continue
            digit = row.get("digit", row.get("number"))
            error = f"Invalid result at CSV line {reader.line_num}"
            if room not in ROOMS or not pid or len(pid) != 17 or not pid.isascii() or not pid.isdigit():
                raise ValueError(error)
            code, seconds = ROOMS[room]
            datetime.strptime(pid[:8], "%Y%m%d")
            if pid[8:13] != code or not 1 <= int(pid[-4:]) <= 86400 // seconds:
                raise ValueError(error)
            if digit not in list("0123456789") or row["size"] != ("BIG" if int(digit) >= 5 else "SMALL"):
                raise ValueError(error)
            if rooms[room].setdefault(pid, int(digit)) != int(digit):
                raise ValueError(f"Conflicting results for {pid}")
    return rooms


def features(history):
    digits = history[-WINDOW:]
    sizes = [int(d >= 5) for d in digits]
    switches = sum(a != b for a, b in zip(sizes, sizes[1:]))
    streak = next((i for i, v in enumerate(reversed(sizes)) if v != sizes[-1]), WINDOW)
    return digits + sizes + [sum(sizes[-k:]) for k in (3, 6, WINDOW)] + [switches, streak]


def examples(records):
    x, y, history, repeats = [], [], [], []
    previous = None
    for pid in sorted(records):
        if previous is None or pid[:8] != previous[:8] or int(pid) != int(previous) + 1:
            history = []
        digit = records[pid]
        if history:
            repeats.append((history[-1] >= 5) == (digit >= 5))
        if len(history) >= WINDOW:
            x.append(features(history))
            y.append(int(digit >= 5))
        history.append(digit)
        previous = pid
    return np.asarray(x), np.asarray(y), history, repeats


def correlations(rooms):
    aligned = {}
    for room, data in rooms.items():
        seconds = ROOMS[room][1]
        aligned[room] = {(p[:8], int(p[-4:]) * seconds): d >= 5 for p, d in data.items()}
    yield "Same scheduled end time, descriptive only (phi correlation)"
    for a, b in combinations(rooms, 2):
        keys = sorted(aligned[a].keys() & aligned[b].keys())
        values = [[aligned[r][k] for k in keys] for r in (a, b)]
        stats = "insufficient pairs or variation"
        if len(keys) >= 100 and all(len(set(v)) == 2 for v in values):
            first, second = np.asarray(values, dtype=int)
            table = np.bincount(2 * first + second, minlength=4).reshape(2, 2)
            adjusted = min(1, fisher_exact(table).pvalue * 6)
            stats = f"phi={np.corrcoef(values)[0, 1]:+.3f} adjusted p={adjusted:.4g}"
        yield f"{a}/{b} pairs={len(keys)} {stats}"


def candidates():
    common = dict(n_estimators=80, random_state=42, n_jobs=1)
    return {
        "RandomForest": RandomForestClassifier(**common, max_depth=5, min_samples_leaf=20),
        "XGBoost": XGBClassifier(**common, max_depth=3, learning_rate=.05),
        "LightGBM": LGBMClassifier(**common, num_leaves=8, learning_rate=.05, verbosity=-1),
    }


def logits(model, x):
    if isinstance(model, LGBMClassifier):
        p = model.booster_.predict(x, num_threads=1)
    else:
        p = model.predict_proba(x)[:, 1]
    p = np.clip(p, 1e-6, 1 - 1e-6)
    return np.log(p / (1 - p)).reshape(-1, 1)


def brier(p, y):
    return np.mean((p - y) ** 2)


def beats(hits, baseline):
    wins = int(sum(hits & ~baseline))
    losses = int(sum(~hits & baseline))
    return wins > losses and binomtest(wins, wins + losses, .5, alternative="greater").pvalue < .05 / len(ROOMS)


def analyze(room, records, *, forward=None):
    if room not in PREDICTION_ROOMS:
        return
    x, y, tail, repeats = examples(records)
    if forward is not None and len(y):
        # The live lookup is a separate model family. Its entire input is
        # recoverable from 12 bits, in oldest-to-newest order.
        x = x[:, WINDOW:]
    n = len(y)
    yield f"\n{room} rounds={len(records)} eligible={n} pairs={len(repeats)}"
    if repeats:
        yield f"Repeat={np.mean(repeats):.1%} reverse={1-np.mean(repeats):.1%}"
    if n < MIN_ROWS:
        yield f"WAIT | Need {MIN_ROWS-n} more eligible rounds"
        return

    a, b, c = n // 2, n * 65 // 100, n * 80 // 100
    if any(len(np.unique(part)) < 2 for part in (y[:a], y[a:b])):
        yield "WAIT | Training and calibration each need both sizes"
        return
    yield f"Train={a} calibration={b-a} selection={c-b} test={n-c}"
    fitted = []
    for name, model in candidates().items():
        model.fit(x[:a], y[:a])
        cal = LogisticRegression().fit(logits(model, x[a:b]), y[a:b])
        p = cal.predict_proba(logits(model, x[b:c]))[:, 1]
        fitted.append((brier(p, y[b:c]), name, model, cal))
    # Freeze the winner before inspecting the final block.
    _, winner, model, cal = min(fitted, key=lambda item: item[0])
    test = y[c:]
    for score, name, candidate, scaler in fitted:
        z = logits(candidate, x[c:])
        raw = 1 / (1 + np.exp(-z[:, 0]))
        prob = scaler.predict_proba(z)[:, 1]
        yield (f"{name} selection Brier={score:.4f} test accuracy={np.mean((prob >= .5) == test):.1%} "
               f"test Brier raw={brier(raw,test):.4f} calibrated={brier(prob,test):.4f}")
    p = cal.predict_proba(logits(model, x[c:]))[:, 1]
    use = (p >= .55) | (p <= .45)
    hits = (p[use] >= .5) == test[use]
    if forward is not None:
        patterns = np.asarray([
            features([5 * int(bit) for bit in format(i, "012b")])[WINDOW:]
            for i in range(1 << WINDOW)
        ])
        forward.update(winner=winner, approved=False, probabilities={
            name: scaler.predict_proba(logits(candidate, patterns))[:, 1].tolist()
            for _, name, candidate, scaler in fitted
        })
    yield f"Selected {winner} calls={len(hits)}/{len(test)} coverage={use.mean():.1%}"
    if forward is not None:
        yield (f"Approval requires {MIN_CALLS} calls, accuracy > 50%, "
               f"p < {.05 / len(ROOMS):.4f}, lower Brier and wins against all baselines")
    if not len(hits):
        yield "WAIT | No qualifying test forecasts"
        return
    result = binomtest(int(hits.sum()), len(hits), .5)
    lo, hi = result.proportion_ci(method="wilson")
    yield f"Call accuracy={hits.mean():.1%} ({hits.sum()}/{len(hits)}) approximate 95% interval={lo:.1%} to {hi:.1%}"
    last = x[c:, WINDOW - 1 if forward is not None else 2 * WINDOW - 1]
    baselines = {"training majority": np.full(len(test), y[:a].mean() >= .5),
                 "repeat": last, "reverse": 1 - last}
    score = brier(p, test)
    limit = min(.25, brier(y[:a].mean(), test))
    checks = {
        "call count": len(hits) >= MIN_CALLS,
        "accuracy": hits.mean() > .5,
        "significance": result.pvalue < .05 / len(ROOMS),
        "Brier": score < limit,
    }
    if forward is not None:
        yield f"Selected test Brier={score:.6f} required < {limit:.6f}, accuracy p={result.pvalue:.6g}"
    for label, pred in baselines.items():
        base = pred[use] == test[use]
        yield f"On called rounds {label}={base.mean():.1%}"
        checks[f"beat {label}"] = beats(hits, base)
    failures = [name for name, ok in checks.items() if not ok]
    if forward is not None:
        yield "Failed checks: " + (", ".join(failures) or "none")
    if failures:
        yield "WAIT | Insufficient evidence against baselines"
        return
    if forward is not None:
        forward["approved"] = True
    latest = max(records)
    if len(tail) < WINDOW or int(latest[-4:]) == 86400 // ROOMS[room][1]:
        yield "WAIT | Need a complete same-day window"
        return
    row = features(tail)
    if forward is not None:
        row = row[WINDOW:]
    next_p = cal.predict_proba(logits(model, np.asarray([row])))[0, 1]
    call = "BIG" if next_p >= .55 else "SMALL" if next_p <= .45 else "WAIT"
    yield f"{call} | Snapshot target={int(latest)+1} estimated BIG probability={next_p:.1%}"


def render(rooms):
    lines = ["Historical simulation only. The next period after the CSV may already be over."]
    for room, records in rooms.items():
        lines.extend(analyze(room, records))
    lines.extend(["", *correlations(rooms)])
    return "\n".join(lines)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("csv", type=Path)
    parser.add_argument("--report", type=Path)
    args = parser.parse_args()
    try:
        report = render(load(args.csv))
        if args.report:
            if args.report.resolve() == args.csv.resolve():
                parser.error("Use a separate report file")
            args.report.write_text(report + "\n", encoding="utf-8")
        print(report)
    except (ValueError, OSError, csv.Error) as exc:
        parser.error(str(exc))


if __name__ == "__main__":
    main()
