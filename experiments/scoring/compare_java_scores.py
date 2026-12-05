#!/usr/bin/env python3
"""Compare Python retrieval scoring against the committed Java benchmark outputs.

Feeds the exact same retrieval output batch (``experiments/threshold-sweep/logs/retrieve-raw.jsonl``)
into the Python scorer and checks every row and every field against:
  1. Threshold-sweep per-pair scores (``pair-by-threshold.json`` & embedded JSONL ``metrics``)
  2. Threshold-sweep aggregated threshold metrics (``threshold-metrics.json``)
  3. Threshold-sweep per-chunk score rows (``chunk-scores.csv``)
  4. Threshold-sweep CSV serialization parity (``pair-by-threshold.csv``, ``threshold-metrics.csv``)
  5. RAG ablation (chunkSize=900 slice) per-pair and config metrics (``experiments/rag-ablation/results/``)
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass, field
import json
import math
from pathlib import Path
from typing import Any, Mapping, Sequence

from retrieval_scoring import (
    CHUNK_CSV_COLUMNS,
    PAIR_CSV_COLUMNS,
    THRESHOLD_CSV_COLUMNS,
    format_csv,
    load_dataset,
    load_labeled_chunks,
    load_retrieve_raw,
    normalize_line_endings,
    score_ablation_for_chunk_size,
    score_threshold_sweep,
)


@dataclass
class SectionComparison:
    name: str
    rows_compared: int = 0
    fields_compared: int = 0
    mismatches: list[dict[str, Any]] = field(default_factory=list)
    max_abs_diff: float = 0.0

    @property
    def passed(self) -> bool:
        return len(self.mismatches) == 0


def values_match(
    java_val: Any,
    py_val: Any,
    *,
    abs_tol: float,
) -> tuple[bool, float]:
    # bool is a subclass of int in Python, so check bool explicitly first.
    if isinstance(java_val, bool) or isinstance(py_val, bool):
        return (type(java_val) is type(py_val) and java_val == py_val), 0.0
    if isinstance(java_val, (int, float)) and isinstance(py_val, (int, float)):
        diff = abs(float(java_val) - float(py_val))
        return diff <= abs_tol, diff
    return java_val == py_val, 0.0


def compare_record_lists(
    name: str,
    java_rows: Sequence[Mapping[str, Any]],
    py_rows: Sequence[Mapping[str, Any]],
    key_fields: Sequence[str],
    *,
    abs_tol: float,
    ignore_fields: Sequence[str] = (),
) -> SectionComparison:
    report = SectionComparison(name=name)
    if len(java_rows) != len(py_rows):
        report.mismatches.append(
            {
                "key": "__row_count__",
                "field": "length",
                "java": len(java_rows),
                "python": len(py_rows),
            }
        )
        return report

    ignored = set(ignore_fields)
    for idx, (j_row, p_row) in enumerate(zip(java_rows, py_rows)):
        report.rows_compared += 1
        row_key = {k: j_row.get(k) for k in key_fields}
        all_keys = list(dict.fromkeys([*j_row.keys(), *p_row.keys()]))
        for col in all_keys:
            if col in ignored:
                continue
            report.fields_compared += 1
            if col not in j_row or col not in p_row:
                report.mismatches.append(
                    {
                        "rowIndex": idx,
                        "key": row_key,
                        "field": col,
                        "java": j_row.get(col, "<MISSING>"),
                        "python": p_row.get(col, "<MISSING>"),
                    }
                )
                continue
            ok, diff = values_match(j_row[col], p_row[col], abs_tol=abs_tol)
            if diff > report.max_abs_diff:
                report.max_abs_diff = diff
            if not ok:
                report.mismatches.append(
                    {
                        "rowIndex": idx,
                        "key": row_key,
                        "field": col,
                        "java": j_row[col],
                        "python": p_row[col],
                        "absDiff": diff,
                    }
                )
    return report


def compare_csv_text(name: str, java_csv_path: Path, py_csv_text: str) -> SectionComparison:
    report = SectionComparison(name=name)
    java_lines = java_csv_path.read_text(encoding="utf-8").splitlines()
    py_lines = py_csv_text.splitlines()
    if len(java_lines) != len(py_lines):
        report.mismatches.append(
            {
                "line": 0,
                "field": "line_count",
                "java": len(java_lines),
                "python": len(py_lines),
            }
        )
        return report

    for line_no, (j_line, p_line) in enumerate(zip(java_lines, py_lines), start=1):
        report.rows_compared += 1
        report.fields_compared += 1
        if j_line != p_line:
            report.mismatches.append(
                {
                    "line": line_no,
                    "java": j_line,
                    "python": p_line,
                }
            )
    return report


def run_comparison(
    experiments_dir: Path,
    *,
    abs_tol: float = 1e-12,
    include_ablation: bool = True,
    ablation_line_ending: str = "crlf",
) -> list[SectionComparison]:
    sweep_dir = experiments_dir / "threshold-sweep"
    pairs_path = sweep_dir / "dataset" / "pairs.json"
    labeled_path = sweep_dir / "dataset" / "labeled-chunks.json"
    raw_jsonl_path = sweep_dir / "logs" / "retrieve-raw.jsonl"

    resumes, pairs = load_dataset(pairs_path)
    pairs_by_id = {pair.id: pair for pair in pairs}
    labeled_by_pair = load_labeled_chunks(labeled_path)
    records = load_retrieve_raw(raw_jsonl_path)

    py_pair_rows, py_threshold_rows, py_chunk_rows = score_threshold_sweep(
        records, pairs_by_id, labeled_by_pair
    )

    java_pair_rows = json.loads(
        (sweep_dir / "results" / "pair-by-threshold.json").read_text(encoding="utf-8")
    )
    java_threshold_rows = json.loads(
        (sweep_dir / "results" / "threshold-metrics.json").read_text(encoding="utf-8")
    )
    java_embedded_metrics = [record.java_metrics for record in records if record.java_metrics is not None]

    comparisons: list[SectionComparison] = [
        compare_record_lists(
            "threshold-sweep: pair-by-threshold.json",
            java_pair_rows,
            py_pair_rows,
            ("pairId", "threshold"),
            abs_tol=abs_tol,
        ),
        compare_record_lists(
            "threshold-sweep: retrieve-raw.jsonl embedded metrics",
            java_embedded_metrics,
            py_pair_rows,
            ("pairId", "threshold"),
            abs_tol=abs_tol,
        ),
        compare_record_lists(
            "threshold-sweep: threshold-metrics.json",
            java_threshold_rows,
            py_threshold_rows,
            ("threshold",),
            abs_tol=abs_tol,
        ),
        compare_csv_text(
            "threshold-sweep: chunk-scores.csv (exact text)",
            sweep_dir / "results" / "chunk-scores.csv",
            format_csv(py_chunk_rows, CHUNK_CSV_COLUMNS),
        ),
        compare_csv_text(
            "threshold-sweep: pair-by-threshold.csv (exact text)",
            sweep_dir / "results" / "pair-by-threshold.csv",
            format_csv(py_pair_rows, PAIR_CSV_COLUMNS),
        ),
        compare_csv_text(
            "threshold-sweep: threshold-metrics.csv (exact text)",
            sweep_dir / "results" / "threshold-metrics.csv",
            format_csv(py_threshold_rows, THRESHOLD_CSV_COLUMNS),
        ),
    ]

    if include_ablation:
        ablation_results = experiments_dir / "rag-ablation" / "results"
        if (ablation_results / "pair-metrics.json").is_file():
            # Reuse the exact same retrieval batch at chunkSize=900 (first record per pair has all chunks).
            ranked_by_pair = {}
            for record in records:
                if record.pair_id not in ranked_by_pair:
                    ranked_by_pair[record.pair_id] = record.retrieved

            # Committed rag-ablation baselines were recorded by Java Files.readString on a
            # Windows CRLF checkout. Normalize explicitly so Linux/CI LF checkouts stay bit-exact.
            resume_texts = {
                spec.id: normalize_line_endings(
                    (sweep_dir / "dataset" / spec.file).read_bytes().decode("utf-8"),
                    ablation_line_ending,
                )
                for spec in resumes.values()
            }

            py_ablation_pairs, py_ablation_configs = score_ablation_for_chunk_size(
                pairs,
                labeled_by_pair,
                ranked_by_pair,
                resume_texts,
                chunk_size=900,
                chunk_overlap=120,
            )

            java_ablation_pairs = [
                row
                for row in json.loads(
                    (ablation_results / "pair-metrics.json").read_text(encoding="utf-8")
                )
                if int(row["chunkSize"]) == 900
            ]
            java_ablation_configs = [
                row
                for row in json.loads(
                    (ablation_results / "config-metrics.json").read_text(encoding="utf-8")
                )
                if int(row["chunkSize"]) == 900
            ]

            comparisons.append(
                compare_record_lists(
                    "rag-ablation (chunkSize=900): pair-metrics.json",
                    java_ablation_pairs,
                    py_ablation_pairs,
                    ("strategy", "pairId", "topK", "threshold"),
                    abs_tol=abs_tol,
                )
            )
            comparisons.append(
                compare_record_lists(
                    "rag-ablation (chunkSize=900): config-metrics.json",
                    java_ablation_configs,
                    py_ablation_configs,
                    ("strategy", "topK", "threshold"),
                    abs_tol=abs_tol,
                )
            )

    return comparisons


def parse_args(argv: Sequence[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Compare Python retrieval scores item-by-item against Java benchmark outputs."
    )
    parser.add_argument(
        "--experiments-dir",
        type=Path,
        default=Path(__file__).resolve().parent.parent,
        help="Path to ResumeLens experiments/ directory (default: %(default)s)",
    )
    parser.add_argument(
        "--abs-tol",
        type=float,
        default=1e-12,
        help="Absolute tolerance for floating-point field comparison (default: %(default)g)",
    )
    parser.add_argument(
        "--skip-ablation",
        action="store_true",
        help="Skip the rag-ablation chunkSize=900 cross-check.",
    )
    parser.add_argument(
        "--ablation-line-ending",
        choices=("crlf", "lf", "raw"),
        default="crlf",
        help=(
            "Line-ending mode for raw resume text in rag-ablation char/byte parity "
            "(default: %(default)s, matching the Windows checkout of the committed Java baseline)."
        ),
    )
    parser.add_argument(
        "--report-json",
        type=Path,
        default=None,
        help="Optional path to save detailed comparison summary JSON.",
    )
    return parser.parse_args(argv)


def main(argv: Sequence[str] | None = None) -> int:
    args = parse_args(argv)
    comparisons = run_comparison(
        args.experiments_dir.resolve(),
        abs_tol=args.abs_tol,
        include_ablation=not args.skip_ablation,
        ablation_line_ending=args.ablation_line_ending,
    )

    all_passed = True
    summary_payload = []
    for section in comparisons:
        status = "PASS" if section.passed else "FAIL"
        if not section.passed:
            all_passed = False
        diff_text = "0" if math.isclose(section.max_abs_diff, 0.0, abs_tol=0.0) else f"{section.max_abs_diff:.3e}"
        print(
            f"[{status}] {section.name}: "
            f"rows={section.rows_compared}, fields={section.fields_compared}, "
            f"mismatches={len(section.mismatches)}, max_abs_diff={diff_text}"
        )
        for mismatch in section.mismatches[:5]:
            print(f"   DIFF: {mismatch}")
        if len(section.mismatches) > 5:
            print(f"   ... and {len(section.mismatches) - 5} more mismatches")
        summary_payload.append(
            {
                "name": section.name,
                "passed": section.passed,
                "rowsCompared": section.rows_compared,
                "fieldsCompared": section.fields_compared,
                "mismatchCount": len(section.mismatches),
                "maxAbsDiff": section.max_abs_diff,
                "mismatches": section.mismatches[:20],
            }
        )

    if args.report_json is not None:
        args.report_json.parent.mkdir(parents=True, exist_ok=True)
        args.report_json.write_text(
            json.dumps(
                {"allPassed": all_passed, "absTol": args.abs_tol, "sections": summary_payload},
                ensure_ascii=False,
                indent=2,
            )
            + "\n",
            encoding="utf-8",
            newline="\n",
        )

    return 0 if all_passed else 1


if __name__ == "__main__":
    raise SystemExit(main())
