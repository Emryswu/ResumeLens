#!/usr/bin/env python3
"""Unit and Java-parity regression tests for ResumeLens Python retrieval scoring."""

from __future__ import annotations

from pathlib import Path
import shutil
import sys
import tempfile
import unittest

SCORING_DIR = Path(__file__).resolve().parent
EXPERIMENTS_DIR = SCORING_DIR.parent
if str(SCORING_DIR) not in sys.path:
    sys.path.insert(0, str(SCORING_DIR))

from compare_java_scores import run_comparison
from retrieval_scoring import (
    LabeledChunk,
    PairSpec,
    RetrievedChunk,
    aggregate_ablation_rows,
    aggregate_threshold,
    compute_rates,
    csv_escape,
    format_java_float,
    java_string_length,
    label_chunks_for_pair,
    load_dataset,
    load_labeled_chunks,
    load_retrieve_raw,
    main as scoring_main,
    matching_phrases,
    normalize_line_endings,
    render_auto_report,
    scaled_overlap,
    score_ablation_pair,
    score_pair,
    score_threshold_sweep,
    select_rag_evidence,
)


class RetrievalScoringUnitTests(unittest.TestCase):
    def test_compute_rates_handles_zero_denominators(self) -> None:
        rates = compute_rates(0, 0, 0)
        self.assertEqual((rates.precision, rates.recall, rates.f1), (0.0, 0.0, 0.0))

        rates = compute_rates(2, 1, 1)
        self.assertAlmostEqual(rates.precision, 2 / 3)
        self.assertAlmostEqual(rates.recall, 2 / 3)
        self.assertAlmostEqual(rates.f1, 2 / 3)

    def test_score_pair_handles_over_topk_and_boost_would_cross_and_empty_pass(self) -> None:
        pair = PairSpec(
            id="P-edge",
            type="positive",
            resume_id="r1",
            job_id="j1",
            should_match=True,
            gold_phrases=("Spring Boot",),
        )
        labeled = [
            LabeledChunk(index=0, relevant=True, content="Spring Boot service"),
            LabeledChunk(index=1, relevant=False, content="General intro"),
        ]
        retrieved = [
            RetrievedChunk(
                chunk_index=0,
                raw_similarity=0.71,
                boosted_similarity=0.745,
                kept=False,
                status="below-threshold",
                section="项目",
                boost_keywords=("Spring Boot",),
                content="Spring Boot service",
            ),
            RetrievedChunk(
                chunk_index=1,
                raw_similarity=0.70,
                boosted_similarity=0.70,
                kept=False,
                status="over-topk",
                section="自我评价",
                boost_keywords=(),
                content="General intro",
            ),
        ]

        row = score_pair(pair, labeled, retrieved, threshold=0.72, elapsed_seconds=0.12)
        self.assertEqual(row["pass"], 0)
        self.assertEqual(row["kept"], 0)
        self.assertEqual(row["overTopk"], 1)
        self.assertEqual(row["tp"], 0)
        self.assertEqual(row["fp"], 0)
        self.assertEqual(row["fn"], 1)
        self.assertEqual(row["tn"], 1)
        self.assertEqual(row["boostWouldCross"], 1)
        self.assertEqual(row["minPassedRaw"], "")
        self.assertFalse(row["predictedMatch"])
        self.assertEqual(row["keptPrecision"], 0.0)

    def test_label_chunks_rejects_negative_with_gold_hit_and_positive_without_hit(self) -> None:
        neg_pair = PairSpec(
            id="N1",
            type="negative",
            resume_id="r1",
            job_id="j2",
            should_match=False,
            gold_phrases=("Kafka",),
        )
        with self.assertRaises(ValueError):
            label_chunks_for_pair(neg_pair, [{"index": 0, "content": "Kafka pipeline"}])

        pos_pair = PairSpec(
            id="P1",
            type="positive",
            resume_id="r1",
            job_id="j1",
            should_match=True,
            gold_phrases=("Kafka",),
        )
        with self.assertRaises(ValueError):
            label_chunks_for_pair(pos_pair, [{"index": 0, "content": "Redis cache"}])

    def test_csv_escape_matches_java_half_up_and_lowercase_booleans(self) -> None:
        self.assertEqual(format_java_float(0.1298885, 6), "0.129889")
        self.assertEqual(csv_escape(0.1298885), "0.129889")
        self.assertEqual(csv_escape(True), "true")
        self.assertEqual(csv_escape(False), "false")
        self.assertEqual(csv_escape(None), "")
        self.assertEqual(csv_escape('a,"b"'), '"a,""b"""')

    def test_java_string_length_counts_utf16_code_units(self) -> None:
        self.assertEqual(java_string_length("中文abc"), 5)
        self.assertEqual(java_string_length("😀"), 2)
        self.assertEqual(scaled_overlap(600), 80)
        self.assertEqual(scaled_overlap(900), 120)
        self.assertEqual(scaled_overlap(1200), 160)

    def test_select_rag_evidence_and_ablation_aggregation(self) -> None:
        pair = PairSpec(
            id="P1",
            type="positive",
            resume_id="r1",
            job_id="j1",
            should_match=True,
        )
        labeled = [
            LabeledChunk(index=0, relevant=True, content="chunk0"),
            LabeledChunk(index=1, relevant=True, content="chunk1"),
            LabeledChunk(index=2, relevant=False, content="chunk2"),
        ]
        ranked = [
            RetrievedChunk(0, 0.85, 0.90, True, "kept", "项目", (), "chunk0"),
            RetrievedChunk(2, 0.75, 0.78, True, "kept", "教育", (), "chunk2"),
            RetrievedChunk(1, 0.73, 0.75, True, "kept", "技能", (), "chunk1"),
        ]
        selected = select_rag_evidence(ranked, top_k=2, threshold=0.72)
        self.assertEqual([c.chunk_index for c in selected], [0, 2])

        row = score_ablation_pair(
            "rag",
            pair,
            labeled,
            selected,
            chunk_size=900,
            chunk_overlap=120,
            top_k=2,
            threshold=0.72,
            evidence_chars=14,
            evidence_utf8_bytes=14,
            full_text_chars=28,
            full_text_utf8_bytes=28,
        )
        self.assertEqual((row["tp"], row["fp"], row["fn"]), (1, 1, 1))
        self.assertTrue(row["predictedEvidenceGate"])
        self.assertTrue(row["pairCorrect"])

        agg = aggregate_ablation_rows([row], "rag", 900, 120, 2, 0.72)
        self.assertEqual(agg["pairs"], 1)
        self.assertEqual(agg["llmRequestsTriggered"], 1)
        self.assertAlmostEqual(agg["payloadRatio"], 0.5)

    def test_aggregate_threshold_groups_by_type(self) -> None:
        rows = [
            {
                "threshold": 0.72,
                "type": "positive",
                "shouldMatch": True,
                "predictedMatch": True,
                "tp": 2,
                "fp": 0,
                "fn": 0,
                "tn": 0,
                "kept": 2,
                "pass": 2,
                "goldRelevant": 2,
                "keptGold": 2,
                "boostWouldCross": 0,
            },
            {
                "threshold": 0.72,
                "type": "hard_negative",
                "shouldMatch": False,
                "predictedMatch": False,
                "tp": 0,
                "fp": 0,
                "fn": 0,
                "tn": 2,
                "kept": 0,
                "pass": 0,
                "goldRelevant": 0,
                "keptGold": 0,
                "boostWouldCross": 1,
            },
        ]
        summary = aggregate_threshold(rows, 0.72)
        self.assertEqual(summary["pairF1"], 1.0)
        self.assertEqual(summary["boostWouldCrossChunks"], 1)
        self.assertEqual(summary["hardNegPairs"], 1)
        self.assertEqual(summary["hardNegPairsWithKept"], 0)

    def test_matching_phrases_is_case_insensitive(self) -> None:
        self.assertEqual(matching_phrases("Java 17 & Spring Boot", ["java 17", "Redis"]), ["java 17"])

    def test_normalize_line_endings(self) -> None:
        self.assertEqual(normalize_line_endings("a\r\nb\nc", "raw"), "a\r\nb\nc")
        self.assertEqual(normalize_line_endings("a\r\nb\nc", "lf"), "a\nb\nc")
        self.assertEqual(normalize_line_endings("a\r\nb\nc", "crlf"), "a\r\nb\r\nc")
        with self.assertRaises(ValueError):
            normalize_line_endings("a\nb", "invalid")

    def test_render_auto_report_uses_java_half_up_rounding(self) -> None:
        # Python's default f"{0.0625:.3f}" uses HALF_EVEN -> "0.062",
        # while Java String.format("%.3f", 0.0625) uses HALF_UP -> "0.063".
        row = {
            "threshold": 0.025,
            "chunkPrecision": 0.0625,
            "chunkRecall": 0.1255,
            "chunkF1": 0.0625,
            "pairPrecision": 0.0625,
            "pairRecall": 0.0625,
            "pairF1": 0.0625,
            "positivePairsWithKept": 1,
            "positivePairs": 1,
            "negativePairsWithKept": 0,
            "hardNegPairsWithKept": 0,
            "negativeFalsePassChunks": 0,
            "hardNegFalsePassChunks": 0,
            "boostWouldCrossChunks": 0,
            "positiveMeanKept": 0.0625,
            "positiveMeanPass": 0.0625,
            "positiveGoldRecall": 0.0625,
            "positiveKeptPrecision": 0.0625,
        }
        report = render_auto_report([row], pair_count=1, generated_at="2026-01-01T00:00:00Z")
        self.assertIn("| 0.03 | 0.063 | 0.126 | 0.063 | 0.063 | 0.063 | 0.063 |", report)
        self.assertIn("| 0.03 | 0.063 | 0.063 | 0.063 | 0.063 |", report)


class JavaBaselineParityTests(unittest.TestCase):
    def test_zero_diff_against_committed_java_baselines(self) -> None:
        comparisons = run_comparison(EXPERIMENTS_DIR, abs_tol=0.0, include_ablation=True)
        self.assertEqual(len(comparisons), 8)
        for section in comparisons:
            self.assertTrue(
                section.passed,
                msg=f"{section.name} had {len(section.mismatches)} mismatches: {section.mismatches[:3]}",
            )
            self.assertEqual(section.max_abs_diff, 0.0, msg=f"{section.name} non-zero float diff")

    def test_zero_diff_holds_under_linux_lf_checkout(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_exp = Path(tmp) / "experiments"
            shutil.copytree(EXPERIMENTS_DIR / "threshold-sweep", tmp_exp / "threshold-sweep")
            shutil.copytree(EXPERIMENTS_DIR / "rag-ablation", tmp_exp / "rag-ablation")

            # Simulate a Linux/CI checkout where git stores and checks out LF line endings.
            resumes_dir = tmp_exp / "threshold-sweep" / "dataset" / "resumes"
            for txt in resumes_dir.glob("*.txt"):
                lf_bytes = txt.read_bytes().replace(b"\r\n", b"\n")
                txt.write_bytes(lf_bytes)
                self.assertNotIn(b"\r\n", txt.read_bytes())

            comparisons = run_comparison(tmp_exp, abs_tol=0.0, include_ablation=True)
            self.assertEqual(len(comparisons), 8)
            for section in comparisons:
                self.assertTrue(
                    section.passed,
                    msg=f"LF checkout failed {section.name}: {section.mismatches[:3]}",
                )
                self.assertEqual(section.max_abs_diff, 0.0)

    def test_render_auto_report_tables_match_committed_java_auto_report(self) -> None:
        sweep_dir = EXPERIMENTS_DIR / "threshold-sweep"
        _, pairs = load_dataset(sweep_dir / "dataset" / "pairs.json")
        pairs_by_id = {pair.id: pair for pair in pairs}
        labeled_by_pair = load_labeled_chunks(sweep_dir / "dataset" / "labeled-chunks.json")
        records = load_retrieve_raw(sweep_dir / "logs" / "retrieve-raw.jsonl")
        _, threshold_rows, _ = score_threshold_sweep(records, pairs_by_id, labeled_by_pair)

        py_table_lines = [
            line
            for line in render_auto_report(threshold_rows, len(pairs)).splitlines()
            if line.startswith("|")
        ]
        java_table_lines = [
            line
            for line in (sweep_dir / "results" / "auto-report.md")
            .read_text(encoding="utf-8")
            .splitlines()
            if line.startswith("|")
        ]
        self.assertEqual(py_table_lines, java_table_lines)

    def test_derived_gold_labels_match_committed_labeled_chunks(self) -> None:
        sweep_dir = EXPERIMENTS_DIR / "threshold-sweep"
        _, pairs = load_dataset(sweep_dir / "dataset" / "pairs.json")
        labeled_from_json = load_labeled_chunks(sweep_dir / "dataset" / "labeled-chunks.json")
        records = load_retrieve_raw(sweep_dir / "logs" / "retrieve-raw.jsonl")

        first_record_by_pair = {}
        for rec in records:
            first_record_by_pair.setdefault(rec.pair_id, rec)

        for pair in pairs:
            rec = first_record_by_pair[pair.id]
            chunks_sorted = sorted(rec.retrieved, key=lambda item: item.chunk_index)
            derived = label_chunks_for_pair(
                pair,
                [{"index": c.chunk_index, "content": c.content} for c in chunks_sorted],
            )
            self.assertEqual(derived, labeled_from_json[pair.id], msg=f"label mismatch on {pair.id}")

    def test_cli_generates_complete_outputs_in_temp_dir(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_dir = Path(tmp)
            code = scoring_main(["--output-dir", str(out_dir)])
            self.assertEqual(code, 0)
            for filename in (
                "chunk-scores.csv",
                "pair-by-threshold.csv",
                "threshold-metrics.csv",
                "pair-by-threshold.json",
                "threshold-metrics.json",
                "auto-report.md",
            ):
                target = out_dir / filename
                self.assertTrue(target.is_file(), msg=f"missing generated file {filename}")
                self.assertGreater(target.stat().st_size, 0)


if __name__ == "__main__":
    unittest.main()
