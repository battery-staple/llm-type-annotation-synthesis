"""Histogram of LLM token usage per run for the 79-benchmark negative-examples frame.

Tokens are summed from the per-turn `tokens in=N out=N` lines in the batch stdout logs,
which tag every line with `[run:<id>]`. The per-run files under runs/ are truncated for
33 of the 79 runs, so they are not used. Stages served from cache (ingestion/triage in
45 runs) consumed no tokens in that run and are not counted; resilience4j-b288 was
served entirely from cache (0 agent sessions) and is left out of the histogram.

Sized for one column of the ACM sigconf report; the PDF is also written to
report/figures/ for \\includegraphics. Title and caveats live in the LaTeX caption.
"""
import json
import re
import statistics
import sys
from pathlib import Path

import matplotlib.pyplot as plt
from matplotlib.ticker import MaxNLocator

ROOT = Path(__file__).resolve().parents[2]
LOG_DIR = ROOT / "logs" / "negatives-2026-12-14"
REPORT = LOG_DIR / "report-final-pass2.json"
OUT_DIR = Path(__file__).parent
REPORT_FIG_DIR = ROOT / "report" / "figures"
BATCH_LOGS = ["batch.log", "restart1.log", "restart2.log", "v2.log", "v3.log", "v3b.log"]
TURN = re.compile(r"\[run:([0-9a-f-]{36})\].* turn \d+/\d+ done tools=\d+ "
                  r"tokens in=(\d+) out=(\d+)")

BAR = "#257de0"
INK = "#191919"
MUTED = "#666666"


def tokens_by_run(run_ids):
    totals = {rid: [0, 0] for rid in run_ids}
    for name in BATCH_LOGS:
        with (LOG_DIR / name).open(errors="replace") as f:
            for line in f:
                m = TURN.search(line)
                if m and m.group(1) in totals:
                    totals[m.group(1)][0] += int(m.group(2))
                    totals[m.group(1)][1] += int(m.group(3))
    return totals


def panel(ax, values, title, unit_div, unit):
    scaled = [v / unit_div for v in values]
    ax.hist(scaled, bins=20, color=BAR, edgecolor="white", linewidth=1)
    med = statistics.median(scaled)
    ax.axvline(med, color=INK, linewidth=0.8, linestyle="--")
    ax.set_title(f"{title} (dashed: median {med:,.{2 if unit_div == 1e6 else 1}f}{unit})",
                 fontsize=8, color=INK)
    ax.set_xlabel(f"{title} per run ({unit.strip()})", color=INK, fontsize=7)
    ax.set_ylabel("Runs", color=INK, fontsize=7)
    ax.grid(axis="y", color="#e5e5e5", linewidth=0.5)
    ax.set_axisbelow(True)
    for side in ("top", "right"):
        ax.spines[side].set_visible(False)
    for side in ("left", "bottom"):
        ax.spines[side].set_color("#bbbbbb")
    ax.tick_params(colors=MUTED, labelsize=7)
    ax.yaxis.set_major_locator(MaxNLocator(nbins=5, integer=True))


def main():
    runs = json.loads(REPORT.read_text())["runs"]
    totals = tokens_by_run([r["run_id"] for r in runs])
    rows = [(r["opaque_id"], r["run_id"], *totals[r["run_id"]], bool(r["cache_hits"]))
            for r in runs]
    plotted = [x for x in rows if x[2] + x[3] > 0]
    tins = [x[2] for x in plotted]
    touts = [x[3] for x in plotted]

    fig, axes = plt.subplots(2, 1, figsize=(3.33, 3.6), dpi=300)
    panel(axes[0], tins, "Input tokens", 1e6, "M")
    panel(axes[1], touts, "Output tokens", 1e3, "k")
    fig.tight_layout(h_pad=1.2)
    REPORT_FIG_DIR.mkdir(exist_ok=True)
    for path in (OUT_DIR / "token_cost_histogram.png",
                 OUT_DIR / "token_cost_histogram.pdf",
                 REPORT_FIG_DIR / "token_cost_histogram.pdf"):
        fig.savefig(path, bbox_inches="tight")
        print(path)
    print(f"plotted {len(plotted)} of {len(rows)} runs; "
          f"{sum(x[4] for x in plotted)} with cached stages; omitted: "
          + ", ".join(x[0] for x in rows if x[2] + x[3] == 0), file=sys.stderr)

    csv = OUT_DIR / "token_cost_per_run.csv"
    with csv.open("w") as f:
        f.write("opaque_id,run_id,input_tokens,output_tokens,cached_stages\n")
        for row in sorted(rows, key=lambda x: -(x[2] + x[3])):
            f.write(",".join(str(v) for v in row) + "\n")
    print(csv)

    for name, vals in (("input", tins), ("output", touts)):
        print(f"{name}: total={sum(vals):,} median={statistics.median(vals):,.0f} "
              f"mean={statistics.mean(vals):,.0f} min={min(vals):,} max={max(vals):,}",
              file=sys.stderr)


if __name__ == "__main__":
    main()
