#!/usr/bin/env python3
"""Python port of ResumeLens offline retrieval scoring and aggregation.

Mirrors the scoring math in
``jd-rag-resume-backend/src/test/java/com/arthur/jdragresume/rag/ThresholdSweepExperimentTests.java``
using only the Python standard library so Java retrieval outputs
(``retrieve-raw.jsonl``) can be scored and cross-checked item by item without
modifying the existing Java benchmark code.
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
from datetime import datetime, timezone
from decimal import Decimal, ROUND_HALF_UP
import json
import math
from pathlib import Path
from typing import Any, Iterable, Mapping, Sequence

ABLATION_CHUNK_SIZES: tuple[int, ...] = (600, 900, 1200)
ABLATION_TOP_KS: tuple[int, ...] = (1, 3, 5)
ABLATION_THRESHOLDS: tuple[float, ...] = (0.65, 0.70, 0.72, 0.75, 0.80)

PAIR_CSV_COLUMNS: tuple[str, ...] = (
    "pairId",
    "type",
    "shouldMatch",
    "resumeId",
    "jobId",
    "threshold",
    "chunkCount",
    "goldRelevant",
    "returned",
    "pass",
    "kept",
    "overTopk",
    "tp",
    "fp",
    "fn",
    "tn",
    "precision",
    "recall",
    "f1",
    "keptGold",
    "keptPrecision",
    "predictedMatch",
    "maxRaw",
    "maxBoosted",
    "minPassedRaw",
    "boostWouldCross",
    "elapsedSeconds",
)

CHUNK_CSV_COLUMNS: tuple[str, ...] = (
    "pairId",
    "type",
    "threshold",
    "chunkIndex",
    "section",
    "rawSimilarity",
    "boostedSimilarity",
    "kept",
    "status",
    "boostKeywords",
    "goldRelevant",
)

THRESHOLD_CSV_COLUMNS: tuple[str, ...] = (
    "threshold",
    "chunkPrecision",
    "chunkRecall",
    "chunkF1",
    "tp",
    "fp",
    "fn",
    "tn",
    "pairPrecision",
    "pairRecall",
    "pairF1",
    "pairTp",
    "pairFp",
    "pairFn",
    "pairTn",
    "positivePairsWithKept",
    "positivePairs",
    "positiveMeanKept",
    "positiveMeanPass",
    "positiveGoldRecall",
    "positiveKeptPrecision",
    "negativeFalsePassChunks",
    "negativePairsWithKept",
    "negativePairs",
    "hardNegFalsePassChunks",
    "hardNegPairsWithKept",
    "hardNegPairs",
    "boostWouldCrossChunks",
)

ABLATION_PAIR_CSV_COLUMNS: tuple[str, ...] = (
    "strategy",
    "pairId",
    "type",
    "shouldMatch",
    "resumeId",
    "jobId",
    "chunkSize",
    "chunkOverlap",
    "topK",
    "threshold",
    "chunkCount",
    "goldRelevant",
    "selectedChunks",
    "tp",
    "fp",
    "fn",
    "chunkPrecision",
    "chunkRecall",
    "chunkF1",
    "predictedEvidenceGate",
    "pairCorrect",
    "evidenceChars",
    "evidenceUtf8Bytes",
    "fullTextChars",
    "fullTextUtf8Bytes",
)

ABLATION_CONFIG_CSV_COLUMNS: tuple[str, ...] = (
    "strategy",
    "productionConfig",
    "chunkSize",
    "chunkOverlap",
    "topK",
    "threshold",
    "pairs",
    "chunkPrecision",
    "chunkRecall",
    "chunkF1",
    "pairPrecision",
    "pairRecall",
    "pairF1",
    "pairAccuracy",
    "pairTp",
    "pairFp",
    "pairFn",
    "pairTn",
    "llmRequestsTriggered",
    "llmRequestReduction",
    "meanSelectedChunks",
    "positiveMeanSelectedChunks",
    "negativeMeanSelectedChunks",
    "payloadChars",
    "fullTextChars",
    "payloadRatio",
    "payloadReduction",
    "positivePayloadRatio",
    "negativePayloadRatio",
)


@dataclass(frozen=True)
class ResumeSpec:
    id: str
    file: str
    title: str
    candidate_name: str


@dataclass(frozen=True)
class PairSpec:
    id: str
    type: str
    resume_id: str
    job_id: str
    should_match: bool
    gold_phrases: tuple[str, ...] = ()
    notes: str = ""


@dataclass(frozen=True)
class LabeledChunk:
    index: int
    relevant: bool
    content: str


@dataclass(frozen=True)
class RetrievedChunk:
    chunk_index: int
    raw_similarity: float
    boosted_similarity: float
    kept: bool
    status: str
    section: str
    boost_keywords: tuple[str, ...]
    content: str


@dataclass(frozen=True)
class RetrievalRecord:
    pair_id: str
    type: str
    threshold: float
    elapsed_seconds: float
    resume_id: str
    job_id: str
    retrieved: tuple[RetrievedChunk, ...]
    numeric_resume_id: int | None = None
    java_metrics: Mapping[str, Any] | None = None


@dataclass(frozen=True)
class Rates:
    precision: float
    recall: float
    f1: float


def compute_rates(tp: int, fp: int, fn: int) -> Rates:
    precision = 0.0 if (tp + fp) == 0 else tp / (tp + fp)
    recall = 0.0 if (tp + fn) == 0 else tp / (tp + fn)
    f1 = 0.0 if (precision + recall) == 0.0 else 2.0 * precision * recall / (precision + recall)
    return Rates(precision=precision, recall=recall, f1=f1)


def ratio(numerator: int, denominator: int) -> float:
    return 0.0 if denominator == 0 else numerator / denominator


def java_string_length(text: str | None) -> int:
    """Return UTF-16 code unit count matching Java ``String.length()``."""
    if not text:
        return 0
    return len(text.encode("utf-16-le")) // 2


def utf8_bytes(text: str | None) -> int:
    if not text:
        return 0
    return len(text.encode("utf-8"))


def normalize_line_endings(text: str, mode: str) -> str:
    """Normalize text line endings for cross-platform byte/char parity checks.

    Supported modes:
      - ``raw``: leave bytes/text untouched.
      - ``lf``: convert ``\\r\\n`` to ``\\n``.
      - ``crlf``: convert all line breaks to ``\\r\\n`` (matches Windows checkouts
        used when the committed Java ablation baseline was recorded).
    """
    if mode == "raw":
        return text
    if mode == "lf":
        return text.replace("\r\n", "\n")
    if mode == "crlf":
        return text.replace("\r\n", "\n").replace("\n", "\r\n")
    raise ValueError(f"unsupported line ending mode: {mode!r}")


def scaled_overlap(chunk_size: int) -> int:
    # Matches Java: Math.max(0, (int) Math.round(chunkSize * (120.0 / 900.0)))
    scaled = chunk_size * (120.0 / 900.0)
    return max(0, int(math.floor(scaled + 0.5)))


def matching_phrases(content: str | None, phrases: Sequence[str] | None) -> list[str]:
    if not phrases or content is None:
        return []
    haystack = content.lower()
    hits: list[str] = []
    for phrase in phrases:
        if phrase and phrase.strip() and phrase.lower() in haystack:
            hits.append(phrase)
    return hits


def label_chunks_for_pair(
    pair: PairSpec,
    chunks: Sequence[Mapping[str, Any]],
) -> list[LabeledChunk]:
    labeled: list[LabeledChunk] = []
    relevant_count = 0
    for chunk in chunks:
        content = str(chunk["content"])
        hits = matching_phrases(content, pair.gold_phrases)
        relevant = len(hits) > 0
        if relevant:
            relevant_count += 1
        if pair.type != "positive" and relevant:
            raise ValueError(
                f"negative/hard-negative pair {pair.id} must not have gold phrase hits"
            )
        labeled.append(
            LabeledChunk(
                index=int(chunk["index"]),
                relevant=relevant,
                content=content,
            )
        )
    if pair.type == "positive" and relevant_count == 0:
        raise ValueError(f"positive pair {pair.id} has zero gold-relevant chunks")
    return labeled


def load_dataset(pairs_path: Path) -> tuple[dict[str, ResumeSpec], list[PairSpec]]:
    data = json.loads(pairs_path.read_text(encoding="utf-8"))
    resumes: dict[str, ResumeSpec] = {}
    for item in data.get("resumes", []):
        spec = ResumeSpec(
            id=str(item["id"]),
            file=str(item["file"]),
            title=str(item.get("title", "")),
            candidate_name=str(item.get("candidateName", "")),
        )
        resumes[spec.id] = spec

    pairs: list[PairSpec] = []
    for item in data.get("pairs", []):
        pairs.append(
            PairSpec(
                id=str(item["id"]),
                type=str(item["type"]),
                resume_id=str(item["resumeId"]),
                job_id=str(item["jobId"]),
                should_match=bool(item["shouldMatch"]),
                gold_phrases=tuple(item.get("goldPhrases") or ()),
                notes=str(item.get("notes", "")),
            )
        )
    return resumes, pairs


def load_labeled_chunks(labeled_path: Path) -> dict[str, list[LabeledChunk]]:
    data = json.loads(labeled_path.read_text(encoding="utf-8"))
    out: dict[str, list[LabeledChunk]] = {}
    for pair_entry in data.get("pairs", []):
        pair_id = str(pair_entry["pairId"])
        labeled = [
            LabeledChunk(
                index=int(chunk["index"]),
                relevant=bool(chunk["relevant"]),
                content=str(chunk["content"]),
            )
            for chunk in pair_entry.get("chunks", [])
        ]
        out[pair_id] = labeled
    return out


def load_retrieve_raw(jsonl_path: Path) -> list[RetrievalRecord]:
    records: list[RetrievalRecord] = []
    with jsonl_path.open("r", encoding="utf-8") as handle:
        for line in handle:
            stripped = line.strip()
            if not stripped:
                continue
            item = json.loads(stripped)
            retrieved = tuple(
                RetrievedChunk(
                    chunk_index=int(chunk["chunkIndex"]),
                    raw_similarity=float(chunk["rawSimilarity"]),
                    boosted_similarity=float(chunk["boostedSimilarity"]),
                    kept=bool(chunk["kept"]),
                    status=str(chunk["status"]),
                    section=str(chunk.get("section", "")),
                    boost_keywords=tuple(str(kw) for kw in chunk.get("boostKeywords", [])),
                    content=str(chunk.get("content", "")),
                )
                for chunk in item.get("retrieved", [])
            )
            java_metrics = item.get("metrics")
            numeric_resume_id = None
            if isinstance(java_metrics, Mapping) and "numericResumeId" in java_metrics:
                numeric_resume_id = int(java_metrics["numericResumeId"])
            records.append(
                RetrievalRecord(
                    pair_id=str(item["pairId"]),
                    type=str(item["type"]),
                    threshold=float(item["threshold"]),
                    elapsed_seconds=float(item["elapsedSeconds"]),
                    resume_id=str(item["resumeId"]),
                    job_id=str(item["jobId"]),
                    retrieved=retrieved,
                    numeric_resume_id=numeric_resume_id,
                    java_metrics=java_metrics if isinstance(java_metrics, Mapping) else None,
                )
            )
    return records


def score_pair(
    pair: PairSpec,
    labeled: Sequence[LabeledChunk],
    retrieved: Sequence[RetrievedChunk],
    threshold: float,
    *,
    numeric_resume_id: int | None = None,
    elapsed_seconds: float = 0.0,
) -> dict[str, Any]:
    """Port of ``ThresholdSweepExperimentTests#scorePair`` and ``PairThresholdMetrics#toRow``."""
    by_index: dict[int, RetrievedChunk] = {}
    for chunk in retrieved:
        by_index[chunk.chunk_index] = chunk

    chunk_count = len(labeled)
    returned = len(retrieved)
    gold_relevant = sum(1 for item in labeled if item.relevant)
    max_raw = max((chunk.raw_similarity for chunk in retrieved), default=0.0)
    max_boosted = max((chunk.boosted_similarity for chunk in retrieved), default=0.0)
    min_passed_raw: float | None = None

    pass_count = 0
    kept_count = 0
    over_topk = 0
    tp = 0
    fp = 0
    fn = 0
    tn = 0
    kept_gold = 0
    boost_would_cross = 0

    for gold in labeled:
        hit = by_index.get(gold.index)
        passed = hit is not None and hit.raw_similarity >= threshold
        kept = hit is not None and hit.kept
        if hit is not None and hit.status == "over-topk":
            over_topk += 1
        if passed:
            pass_count += 1
            if min_passed_raw is None or hit.raw_similarity < min_passed_raw:
                min_passed_raw = hit.raw_similarity
        if kept:
            kept_count += 1
            if gold.relevant:
                kept_gold += 1

        if gold.relevant and passed:
            tp += 1
        elif not gold.relevant and passed:
            fp += 1
        elif gold.relevant:
            fn += 1
        else:
            tn += 1

        if hit is not None and hit.raw_similarity < threshold and hit.boosted_similarity >= threshold:
            boost_would_cross += 1

    rates = compute_rates(tp, fp, fn)
    kept_precision = 0.0 if kept_count == 0 else kept_gold / kept_count
    predicted_match = kept_count > 0

    row: dict[str, Any] = {
        "pairId": pair.id,
        "type": pair.type,
        "shouldMatch": pair.should_match,
        "resumeId": pair.resume_id,
        "jobId": pair.job_id,
    }
    if numeric_resume_id is not None:
        row["numericResumeId"] = numeric_resume_id
    row.update(
        {
            "threshold": threshold,
            "chunkCount": chunk_count,
            "goldRelevant": gold_relevant,
            "returned": returned,
            "pass": pass_count,
            "kept": kept_count,
            "overTopk": over_topk,
            "tp": tp,
            "fp": fp,
            "fn": fn,
            "tn": tn,
            "precision": rates.precision,
            "recall": rates.recall,
            "f1": rates.f1,
            "keptGold": kept_gold,
            "keptPrecision": kept_precision,
            "predictedMatch": predicted_match,
            "maxRaw": max_raw,
            "maxBoosted": max_boosted,
            "minPassedRaw": "" if min_passed_raw is None else min_passed_raw,
            "boostWouldCross": boost_would_cross,
            "elapsedSeconds": elapsed_seconds,
        }
    )
    return row


def build_chunk_score_rows(
    record: RetrievalRecord,
    labeled: Sequence[LabeledChunk],
) -> list[dict[str, Any]]:
    gold_relevant_indexes = {item.index for item in labeled if item.relevant}
    rows: list[dict[str, Any]] = []
    for chunk in record.retrieved:
        rows.append(
            {
                "pairId": record.pair_id,
                "type": record.type,
                "threshold": record.threshold,
                "chunkIndex": chunk.chunk_index,
                "section": chunk.section,
                "rawSimilarity": chunk.raw_similarity,
                "boostedSimilarity": chunk.boosted_similarity,
                "kept": chunk.kept,
                "status": chunk.status,
                "boostKeywords": "|".join(chunk.boost_keywords),
                "goldRelevant": chunk.chunk_index in gold_relevant_indexes,
            }
        )
    return rows


def aggregate_threshold(
    pair_rows: Sequence[Mapping[str, Any]],
    threshold: float,
) -> dict[str, Any]:
    """Port of ``ThresholdSweepExperimentTests#aggregate``."""
    rows = [row for row in pair_rows if float(row["threshold"]) == float(threshold)]

    tp = sum(int(row["tp"]) for row in rows)
    fp = sum(int(row["fp"]) for row in rows)
    fn = sum(int(row["fn"]) for row in rows)
    tn = sum(int(row["tn"]) for row in rows)
    chunk_rates = compute_rates(tp, fp, fn)

    pair_tp = 0
    pair_fp = 0
    pair_fn = 0
    pair_tn = 0
    positive_pairs = 0
    positive_with_kept = 0
    positive_kept_sum = 0
    positive_pass_sum = 0
    positive_gold = 0
    positive_gold_tp = 0
    positive_kept = 0
    positive_kept_gold = 0
    negative_pairs = 0
    negative_with_kept = 0
    negative_fp = 0
    hard_pairs = 0
    hard_with_kept = 0
    hard_fp = 0
    boost_would_cross = sum(int(row["boostWouldCross"]) for row in rows)

    for row in rows:
        row_type = str(row["type"])
        should_match = bool(row["shouldMatch"])
        predicted = bool(row["predictedMatch"])
        if should_match and predicted:
            pair_tp += 1
        elif not should_match and predicted:
            pair_fp += 1
        elif should_match:
            pair_fn += 1
        else:
            pair_tn += 1

        if row_type == "positive":
            positive_pairs += 1
            positive_kept_sum += int(row["kept"])
            positive_pass_sum += int(row["pass"])
            positive_gold += int(row["goldRelevant"])
            positive_gold_tp += int(row["tp"])
            positive_kept += int(row["kept"])
            positive_kept_gold += int(row["keptGold"])
            if predicted:
                positive_with_kept += 1
        elif row_type == "negative":
            negative_pairs += 1
            negative_fp += int(row["fp"])
            if predicted:
                negative_with_kept += 1
        elif row_type == "hard_negative":
            hard_pairs += 1
            hard_fp += int(row["fp"])
            if predicted:
                hard_with_kept += 1

    pair_rates = compute_rates(pair_tp, pair_fp, pair_fn)
    positive_recall = compute_rates(positive_gold_tp, 0, positive_gold - positive_gold_tp)
    kept_precision = 0.0 if positive_kept == 0 else positive_kept_gold / positive_kept

    return {
        "threshold": threshold,
        "chunkPrecision": chunk_rates.precision,
        "chunkRecall": chunk_rates.recall,
        "chunkF1": chunk_rates.f1,
        "tp": tp,
        "fp": fp,
        "fn": fn,
        "tn": tn,
        "pairPrecision": pair_rates.precision,
        "pairRecall": pair_rates.recall,
        "pairF1": pair_rates.f1,
        "pairTp": pair_tp,
        "pairFp": pair_fp,
        "pairFn": pair_fn,
        "pairTn": pair_tn,
        "positivePairsWithKept": positive_with_kept,
        "positivePairs": positive_pairs,
        "positiveMeanKept": 0.0 if positive_pairs == 0 else positive_kept_sum / positive_pairs,
        "positiveMeanPass": 0.0 if positive_pairs == 0 else positive_pass_sum / positive_pairs,
        "positiveGoldRecall": positive_recall.recall,
        "positiveKeptPrecision": kept_precision,
        "negativeFalsePassChunks": negative_fp,
        "negativePairsWithKept": negative_with_kept,
        "negativePairs": negative_pairs,
        "hardNegFalsePassChunks": hard_fp,
        "hardNegPairsWithKept": hard_with_kept,
        "hardNegPairs": hard_pairs,
        "boostWouldCrossChunks": boost_would_cross,
    }


def score_threshold_sweep(
    records: Sequence[RetrievalRecord],
    pairs_by_id: Mapping[str, PairSpec],
    labeled_by_pair: Mapping[str, Sequence[LabeledChunk]],
    thresholds: Sequence[float] | None = None,
) -> tuple[list[dict[str, Any]], list[dict[str, Any]], list[dict[str, Any]]]:
    pair_rows: list[dict[str, Any]] = []
    chunk_rows: list[dict[str, Any]] = []
    seen_thresholds: list[float] = []

    for record in records:
        pair = pairs_by_id.get(record.pair_id)
        if pair is None:
            raise KeyError(f"unknown pairId in retrieval log: {record.pair_id}")
        labeled = labeled_by_pair.get(record.pair_id, ())
        pair_rows.append(
            score_pair(
                pair,
                labeled,
                record.retrieved,
                record.threshold,
                numeric_resume_id=record.numeric_resume_id,
                elapsed_seconds=record.elapsed_seconds,
            )
        )
        chunk_rows.extend(build_chunk_score_rows(record, labeled))
        if record.threshold not in seen_thresholds:
            seen_thresholds.append(record.threshold)

    ordered_thresholds = list(thresholds) if thresholds is not None else seen_thresholds
    threshold_rows = [aggregate_threshold(pair_rows, threshold) for threshold in ordered_thresholds]
    return pair_rows, threshold_rows, chunk_rows


def select_rag_evidence(
    ranked: Sequence[RetrievedChunk],
    top_k: int,
    threshold: float,
) -> list[RetrievedChunk]:
    """Port of ``ThresholdSweepExperimentTests#selectRagEvidence``."""
    selected: list[RetrievedChunk] = []
    for chunk in ranked:
        if chunk.raw_similarity >= threshold and len(selected) < top_k:
            selected.append(chunk)
    return selected


def score_ablation_pair(
    strategy: str,
    pair: PairSpec,
    labeled: Sequence[LabeledChunk],
    selected: Sequence[RetrievedChunk],
    chunk_size: int,
    chunk_overlap: int,
    top_k: int,
    threshold: float,
    evidence_chars: int,
    evidence_utf8_bytes: int,
    full_text_chars: int,
    full_text_utf8_bytes: int,
) -> dict[str, Any]:
    """Port of ``ThresholdSweepExperimentTests#scoreAblationPair``."""
    selected_indexes = {chunk.chunk_index for chunk in selected}
    gold_relevant = 0
    tp = 0
    fp = 0
    fn = 0
    for chunk in labeled:
        if chunk.relevant:
            gold_relevant += 1
        picked = chunk.index in selected_indexes
        if picked and chunk.relevant:
            tp += 1
        elif picked:
            fp += 1
        elif chunk.relevant:
            fn += 1

    rates = compute_rates(tp, fp, fn)
    predicted_evidence_gate = len(selected) > 0

    return {
        "strategy": strategy,
        "pairId": pair.id,
        "type": pair.type,
        "shouldMatch": pair.should_match,
        "resumeId": pair.resume_id,
        "jobId": pair.job_id,
        "chunkSize": chunk_size,
        "chunkOverlap": chunk_overlap,
        "topK": top_k,
        "threshold": threshold,
        "chunkCount": len(labeled),
        "goldRelevant": gold_relevant,
        "selectedChunks": len(selected),
        "tp": tp,
        "fp": fp,
        "fn": fn,
        "chunkPrecision": rates.precision,
        "chunkRecall": rates.recall,
        "chunkF1": rates.f1,
        "predictedEvidenceGate": predicted_evidence_gate,
        "pairCorrect": predicted_evidence_gate == pair.should_match,
        "evidenceChars": evidence_chars,
        "evidenceUtf8Bytes": evidence_utf8_bytes,
        "fullTextChars": full_text_chars,
        "fullTextUtf8Bytes": full_text_utf8_bytes,
    }


def aggregate_ablation_rows(
    rows: Sequence[Mapping[str, Any]],
    strategy: str,
    chunk_size: int,
    chunk_overlap: int,
    top_k: int,
    threshold: float,
) -> dict[str, Any]:
    """Port of ``ThresholdSweepExperimentTests#aggregateAblationRows``."""
    if not rows:
        raise ValueError(f"missing ablation rows for {strategy} chunkSize={chunk_size}")

    tp = sum(int(row["tp"]) for row in rows)
    fp = sum(int(row["fp"]) for row in rows)
    fn = sum(int(row["fn"]) for row in rows)
    chunk_rates = compute_rates(tp, fp, fn)

    pair_tp = 0
    pair_fp = 0
    pair_fn = 0
    pair_tn = 0
    selected = 0
    positive_selected = 0
    negative_selected = 0
    positive_count = 0
    negative_count = 0
    payload_chars = 0
    full_text_chars = 0
    positive_payload_chars = 0
    positive_full_text_chars = 0
    negative_payload_chars = 0
    negative_full_text_chars = 0

    for row in rows:
        should_match = bool(row["shouldMatch"])
        predicted = bool(row["predictedEvidenceGate"])
        if should_match and predicted:
            pair_tp += 1
        elif not should_match and predicted:
            pair_fp += 1
        elif should_match:
            pair_fn += 1
        else:
            pair_tn += 1

        row_selected = int(row["selectedChunks"])
        row_payload = int(row["evidenceChars"])
        row_full_text = int(row["fullTextChars"])
        selected += row_selected
        payload_chars += row_payload
        full_text_chars += row_full_text
        if should_match:
            positive_count += 1
            positive_selected += row_selected
            positive_payload_chars += row_payload
            positive_full_text_chars += row_full_text
        else:
            negative_count += 1
            negative_selected += row_selected
            negative_payload_chars += row_payload
            negative_full_text_chars += row_full_text

    pair_rates = compute_rates(pair_tp, pair_fp, pair_fn)
    payload_ratio = ratio(payload_chars, full_text_chars)
    total_pairs = len(rows)

    return {
        "strategy": strategy,
        "productionConfig": (
            strategy == "rag"
            and chunk_size == 900
            and top_k == 5
            and float(threshold) == 0.72
        ),
        "chunkSize": chunk_size,
        "chunkOverlap": chunk_overlap,
        "topK": top_k,
        "threshold": threshold,
        "pairs": total_pairs,
        "chunkPrecision": chunk_rates.precision,
        "chunkRecall": chunk_rates.recall,
        "chunkF1": chunk_rates.f1,
        "pairPrecision": pair_rates.precision,
        "pairRecall": pair_rates.recall,
        "pairF1": pair_rates.f1,
        "pairAccuracy": ratio(pair_tp + pair_tn, total_pairs),
        "pairTp": pair_tp,
        "pairFp": pair_fp,
        "pairFn": pair_fn,
        "pairTn": pair_tn,
        "llmRequestsTriggered": pair_tp + pair_fp,
        "llmRequestReduction": 1.0 - ratio(pair_tp + pair_fp, total_pairs),
        "meanSelectedChunks": ratio(selected, total_pairs),
        "positiveMeanSelectedChunks": ratio(positive_selected, positive_count),
        "negativeMeanSelectedChunks": ratio(negative_selected, negative_count),
        "payloadChars": payload_chars,
        "fullTextChars": full_text_chars,
        "payloadRatio": payload_ratio,
        "payloadReduction": 1.0 - payload_ratio,
        "positivePayloadRatio": ratio(positive_payload_chars, positive_full_text_chars),
        "negativePayloadRatio": ratio(negative_payload_chars, negative_full_text_chars),
    }


def score_ablation_for_chunk_size(
    pairs: Sequence[PairSpec],
    labeled_by_pair: Mapping[str, Sequence[LabeledChunk]],
    ranked_by_pair: Mapping[str, Sequence[RetrievedChunk]],
    resume_texts_by_id: Mapping[str, str],
    *,
    chunk_size: int = 900,
    chunk_overlap: int | None = None,
    top_ks: Sequence[int] = ABLATION_TOP_KS,
    thresholds: Sequence[float] = ABLATION_THRESHOLDS,
) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    overlap = scaled_overlap(chunk_size) if chunk_overlap is None else chunk_overlap
    pair_rows: list[dict[str, Any]] = []

    for pair in pairs:
        labeled = labeled_by_pair.get(pair.id, ())
        ranked = ranked_by_pair[pair.id]
        if len(ranked) != len(labeled):
            raise ValueError(
                f"expected every chunk in ablation pair={pair.id} chunkSize={chunk_size} "
                f"labeled={len(labeled)} retrieved={len(ranked)}"
            )
        raw_text = resume_texts_by_id[pair.resume_id]
        full_chars = java_string_length(raw_text)
        full_bytes = utf8_bytes(raw_text)

        pair_rows.append(
            score_ablation_pair(
                "full_text",
                pair,
                labeled,
                ranked,
                chunk_size,
                overlap,
                0,
                0.0,
                full_chars,
                full_bytes,
                full_chars,
                full_bytes,
            )
        )

        for top_k in top_ks:
            for threshold in thresholds:
                selected = select_rag_evidence(ranked, top_k, threshold)
                evidence = "\n\n".join(chunk.content for chunk in selected)
                pair_rows.append(
                    score_ablation_pair(
                        "rag",
                        pair,
                        labeled,
                        selected,
                        chunk_size,
                        overlap,
                        top_k,
                        threshold,
                        java_string_length(evidence),
                        utf8_bytes(evidence),
                        full_chars,
                        full_bytes,
                    )
                )

    config_rows: list[dict[str, Any]] = []
    full_rows = [
        row
        for row in pair_rows
        if row["strategy"] == "full_text" and int(row["chunkSize"]) == chunk_size
    ]
    config_rows.append(aggregate_ablation_rows(full_rows, "full_text", chunk_size, overlap, 0, 0.0))

    for top_k in top_ks:
        for threshold in thresholds:
            rows = [
                row
                for row in pair_rows
                if row["strategy"] == "rag"
                and int(row["chunkSize"]) == chunk_size
                and int(row["topK"]) == top_k
                and float(row["threshold"]) == float(threshold)
            ]
            config_rows.append(
                aggregate_ablation_rows(rows, "rag", chunk_size, overlap, top_k, threshold)
            )

    return pair_rows, config_rows


def format_java_float(value: float, places: int = 6) -> str:
    """Match Java ``String.format(Locale.ROOT, "%.<places>f", value)`` (HALF_UP)."""
    quant = Decimal(1).scaleb(-places)
    # Use str(value) (shortest round-trip decimal representation) to match Java
    # Formatter's decimal-rounding behavior on binary floats like 0.1298885.
    return str(Decimal(str(value)).quantize(quant, rounding=ROUND_HALF_UP))


def csv_escape(value: Any) -> str:
    """Port of ``ThresholdSweepExperimentTests#csvEscape``."""
    if value is None:
        return ""
    if isinstance(value, bool):
        text = "true" if value else "false"
    elif isinstance(value, float):
        text = format_java_float(value, 6)
    else:
        text = str(value)
    if "," in text or '"' in text or "\n" in text:
        return '"' + text.replace('"', '""') + '"'
    return text


def format_csv(rows: Sequence[Mapping[str, Any]], columns: Sequence[str]) -> str:
    lines = [",".join(columns)]
    for row in rows:
        lines.append(",".join(csv_escape(row.get(col)) for col in columns))
    return "\n".join(lines) + "\n"


def write_csv(path: Path, rows: Sequence[Mapping[str, Any]], columns: Sequence[str]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(format_csv(rows, columns), encoding="utf-8", newline="\n")


def write_json(path: Path, payload: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(
        json.dumps(payload, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
        newline="\n",
    )


def render_auto_report(
    threshold_rows: Sequence[Mapping[str, Any]],
    pair_count: int,
    *,
    generated_at: str | None = None,
) -> str:
    timestamp = generated_at or datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")
    lines = [
        "# 阈值扫描自动表（Python 脚本生成，数字来自 retrieve-raw.jsonl）",
        "",
        f"生成时间：{timestamp}",
        "",
        f"配对 {pair_count} 组，阈值 0.35–0.80 步长 0.05。",
        "",
        "## 汇总",
        "",
        "| 阈值 | 块P | 块R | 块F1 | 配对P | 配对R | 配对F1 | 正样本有证据 | 负样本误放行对数 | 难负误放行对数 | 负样本误过阈块 | 难负误过阈块 | boost本可越阈 |",
        "|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|",
    ]
    for row in threshold_rows:
        lines.append(
            f"| {format_java_float(float(row['threshold']), 2)}"
            f" | {format_java_float(float(row['chunkPrecision']), 3)}"
            f" | {format_java_float(float(row['chunkRecall']), 3)}"
            f" | {format_java_float(float(row['chunkF1']), 3)}"
            f" | {format_java_float(float(row['pairPrecision']), 3)}"
            f" | {format_java_float(float(row['pairRecall']), 3)}"
            f" | {format_java_float(float(row['pairF1']), 3)}"
            f" | {row['positivePairsWithKept']}/{row['positivePairs']}"
            f" | {row['negativePairsWithKept']}"
            f" | {row['hardNegPairsWithKept']}"
            f" | {row['negativeFalsePassChunks']}"
            f" | {row['hardNegFalsePassChunks']}"
            f" | {row['boostWouldCrossChunks']} |"
        )
    lines.extend(
        [
            "",
            "## 各阈值正样本均kept / 均pass",
            "",
            "| 阈值 | 正样本均kept | 正样本均pass | 正样本gold召回 | 正样本kept精确率 |",
            "|---:|---:|---:|---:|---:|",
        ]
    )
    for row in threshold_rows:
        lines.append(
            f"| {format_java_float(float(row['threshold']), 2)}"
            f" | {format_java_float(float(row['positiveMeanKept']), 3)}"
            f" | {format_java_float(float(row['positiveMeanPass']), 3)}"
            f" | {format_java_float(float(row['positiveGoldRecall']), 3)}"
            f" | {format_java_float(float(row['positiveKeptPrecision']), 3)} |"
        )
    lines.extend(["", "本文件由 Python 检索打分脚本生成。", ""])
    return "\n".join(lines)


def default_sweep_dir() -> Path:
    return Path(__file__).resolve().parent.parent / "threshold-sweep"


def parse_args(argv: Sequence[str] | None = None) -> argparse.Namespace:
    sweep_dir = default_sweep_dir()
    parser = argparse.ArgumentParser(
        description="Score ResumeLens retrieval outputs (retrieve-raw.jsonl) in Python."
    )
    parser.add_argument(
        "--sweep-dir",
        type=Path,
        default=sweep_dir,
        help="Path to experiments/threshold-sweep (default: %(default)s)",
    )
    parser.add_argument(
        "--raw-jsonl",
        type=Path,
        default=None,
        help="Path to retrieve-raw.jsonl (default: <sweep-dir>/logs/retrieve-raw.jsonl)",
    )
    parser.add_argument(
        "--labeled-json",
        type=Path,
        default=None,
        help="Path to labeled-chunks.json (default: <sweep-dir>/dataset/labeled-chunks.json)",
    )
    parser.add_argument(
        "--output-dir",
        type=Path,
        required=True,
        help="Directory to write Python scoring outputs (kept separate from Java results).",
    )
    return parser.parse_args(argv)


def main(argv: Sequence[str] | None = None) -> int:
    args = parse_args(argv)
    sweep_dir: Path = args.sweep_dir.resolve()
    pairs_path = sweep_dir / "dataset" / "pairs.json"
    labeled_path = (args.labeled_json or (sweep_dir / "dataset" / "labeled-chunks.json")).resolve()
    raw_jsonl_path = (args.raw_jsonl or (sweep_dir / "logs" / "retrieve-raw.jsonl")).resolve()
    output_dir: Path = args.output_dir.resolve()

    _, pairs = load_dataset(pairs_path)
    pairs_by_id = {pair.id: pair for pair in pairs}
    labeled_by_pair = load_labeled_chunks(labeled_path)
    records = load_retrieve_raw(raw_jsonl_path)

    pair_rows, threshold_rows, chunk_rows = score_threshold_sweep(
        records, pairs_by_id, labeled_by_pair
    )

    write_csv(output_dir / "chunk-scores.csv", chunk_rows, CHUNK_CSV_COLUMNS)
    write_csv(output_dir / "pair-by-threshold.csv", pair_rows, PAIR_CSV_COLUMNS)
    write_csv(output_dir / "threshold-metrics.csv", threshold_rows, THRESHOLD_CSV_COLUMNS)
    write_json(output_dir / "pair-by-threshold.json", pair_rows)
    write_json(output_dir / "threshold-metrics.json", threshold_rows)
    (output_dir / "auto-report.md").write_text(
        render_auto_report(threshold_rows, len(pairs)),
        encoding="utf-8",
        newline="\n",
    )

    print(
        f"Scored {len(pair_rows)} pair-threshold rows, {len(threshold_rows)} thresholds, "
        f"{len(chunk_rows)} chunk rows -> {output_dir}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
