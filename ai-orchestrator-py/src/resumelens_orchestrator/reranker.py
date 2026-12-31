"""Hybrid reranking and 0.72 semantic threshold gating powered by scikit-learn & NumPy.

Combines Java ONNX bi-encoder raw cosine similarity with Python-only vectorized cross-interaction
signals:
1. BM25F field-weighted saturated term-frequency interaction (NumPy matrix arithmetic).
2. Character 2/3-gram + word-level joint TF-IDF local phrase alignment (scikit-learn sparse matrices).
3. Hard-skill coverage Shannon entropy (NumPy information-theoretic diversity score).

Strict invariant mirrored from Java ResumeRagService:
No lexical boost, section prior, or cross-interaction score may EVER promote a chunk with
raw_score < semantic_threshold (0.72) across the evidence gate.
"""

from __future__ import annotations

import asyncio
from collections.abc import Sequence
import math
import re

import numpy as np
from sklearn.feature_extraction.text import TfidfVectorizer

from resumelens_orchestrator.jd_parser import (
    HARD_SKILL_ALIASES,
    HardSkillRequirements,
    assess_hard_skills,
    find_matching_aliases,
)
from resumelens_orchestrator.schemas import (
    DEFAULT_KEYWORD_BOOST,
    DEFAULT_MAX_KEYWORD_BOOSTS,
    DEFAULT_SEMANTIC_THRESHOLD,
    DEFAULT_TOP_K,
    ChunkStatus,
    JdInput,
    RerankedChunk,
    RerankFeatureBreakdown,
    RerankResponse,
    ResumeChunk,
)

_TOKEN_RE = re.compile(r"[A-Za-z0-9\u4e00-\u9fff][A-Za-z0-9\u4e00-\u9fff+#./_-]{1,40}")

_STOP_WORDS: frozenset[str] = frozenset(
    {
        "and",
        "or",
        "the",
        "with",
        "for",
        "from",
        "this",
        "that",
        "your",
        "our",
        "以及",
        "或者",
        "相关",
        "工作",
        "经验",
        "熟悉",
        "负责",
        "岗位",
        "任职",
        "要求",
        "能力",
        "优先",
        "以上",
        "具有",
        "良好",
        "进行",
        "使用",
        "开发",
        "公司",
    }
)

# Subtle section prior for reordering semantically passing chunks only.
_SECTION_WEIGHTS: dict[str, float] = {
    "projects": 0.015,
    "project": 0.015,
    "项目经历": 0.015,
    "项目": 0.015,
    "experience": 0.015,
    "work": 0.015,
    "工作经历": 0.015,
    "实习经历": 0.012,
    "skills": 0.010,
    "专业技能": 0.010,
    "技术栈": 0.010,
    "技能": 0.010,
    "summary": 0.005,
    "个人总结": 0.005,
    "education": 0.003,
    "教育背景": 0.003,
}

# Field boost multipliers used by BM25F saturated interaction scoring.
_SECTION_FIELD_WEIGHTS: dict[str, float] = {
    "projects": 1.25,
    "project": 1.25,
    "项目经历": 1.25,
    "项目": 1.25,
    "experience": 1.25,
    "work": 1.25,
    "工作经历": 1.25,
    "实习经历": 1.20,
    "skills": 1.15,
    "专业技能": 1.15,
    "技术栈": 1.15,
    "技能": 1.15,
    "summary": 1.05,
    "education": 0.95,
    "教育背景": 0.95,
}


def extract_jd_keywords(jd: JdInput, max_keywords: int = 48) -> list[str]:
    """Extract deduplicated lexical tokens from JD fields (mirrors ResumeRagService#extractKeywords)."""
    blob = "\n".join(jd.as_fields())
    keywords: dict[str, str] = {}
    for match in _TOKEN_RE.finditer(blob):
        token = match.group(0).strip()
        if len(token) < 2:
            continue
        lower = token.lower()
        if lower in _STOP_WORDS or lower in keywords:
            continue
        keywords[lower] = token
        if len(keywords) >= max_keywords:
            break
    return list(keywords.values())


def _is_ascii_alnum(ch: str) -> bool:
    return ("a" <= ch <= "z") or ("A" <= ch <= "Z") or ("0" <= ch <= "9")


def _count_keyword_occurrences(haystack: str, keyword: str) -> int:
    """Count ASCII-boundary-aware lexical occurrences matching ResumeRagService semantics."""
    normalized = keyword.lower()
    if not normalized:
        return 0
    all_ascii = normalized.isascii()
    check_left = all_ascii or _is_ascii_alnum(normalized[0])
    check_right = all_ascii or _is_ascii_alnum(normalized[-1])
    if not check_left and not check_right:
        return haystack.count(normalized)

    length = len(normalized)
    start = 0
    count = 0
    while True:
        idx = haystack.find(normalized, start)
        if idx < 0:
            break
        left_ok = (not check_left) or idx == 0 or (not _is_ascii_alnum(haystack[idx - 1]))
        end = idx + length
        right_ok = (not check_right) or end == len(haystack) or (not _is_ascii_alnum(haystack[end]))
        if left_ok and right_ok:
            count += 1
        start = idx + 1
    return count


def _contains_keyword(haystack: str, keyword: str) -> bool:
    return _count_keyword_occurrences(haystack, keyword) > 0


def match_keywords(content: str, keywords: Sequence[str], max_hits: int) -> list[str]:
    if not content.strip() or not keywords:
        return []
    haystack = content.lower()
    hits: list[str] = []
    limit = max(1, max_hits)
    for keyword in keywords:
        if _contains_keyword(haystack, keyword):
            hits.append(keyword)
            if len(hits) >= limit:
                break
    return hits


def resolve_section_bonus(section: str) -> float:
    normalized = section.strip().lower()
    if normalized in _SECTION_WEIGHTS:
        return _SECTION_WEIGHTS[normalized]
    for key, bonus in _SECTION_WEIGHTS.items():
        if key in normalized:
            return bonus
    return 0.0


def _resolve_field_weight(section: str) -> float:
    normalized = section.strip().lower()
    if normalized in _SECTION_FIELD_WEIGHTS:
        return _SECTION_FIELD_WEIGHTS[normalized]
    for key, weight in _SECTION_FIELD_WEIGHTS.items():
        if key in normalized:
            return weight
    return 1.0


def _compute_char_and_word_alignment(jd_blob: str, chunk_texts: Sequence[str]) -> np.ndarray:
    """Compute joint character 2/3-gram + word TF-IDF cosine alignment via scikit-learn."""
    n_chunks = len(chunk_texts)
    if n_chunks == 0 or not jd_blob.strip():
        return np.zeros(n_chunks, dtype=np.float64)

    corpus = [jd_blob, *chunk_texts]

    char_sims = np.zeros(n_chunks, dtype=np.float64)
    try:
        char_vec = TfidfVectorizer(
            analyzer="char_wb",
            ngram_range=(2, 3),
            sublinear_tf=True,
            lowercase=True,
        )
        char_matrix = char_vec.fit_transform(corpus)
        char_sims = np.asarray((char_matrix[1:] @ char_matrix[0].T).toarray(), dtype=np.float64).ravel()
    except ValueError:
        char_sims = np.zeros(n_chunks, dtype=np.float64)

    word_sims = np.zeros(n_chunks, dtype=np.float64)
    try:
        word_vec = TfidfVectorizer(
            token_pattern=r"[A-Za-z0-9+#._-]{2,}|[\u4e00-\u9fff]{2,}",
            sublinear_tf=True,
            lowercase=True,
        )
        word_matrix = word_vec.fit_transform(corpus)
        word_sims = np.asarray((word_matrix[1:] @ word_matrix[0].T).toarray(), dtype=np.float64).ravel()
    except ValueError:
        word_sims = np.zeros(n_chunks, dtype=np.float64)

    combined = 0.60 * char_sims + 0.40 * word_sims
    return np.clip(combined, 0.0, 1.0)


def _compute_bm25f_interaction(
    chunks: Sequence[ResumeChunk],
    keywords: Sequence[str],
    *,
    k1: float = 1.4,
    b: float = 0.65,
) -> np.ndarray:
    """Vectorized BM25F saturated term-frequency interaction across all candidate chunks."""
    n_docs = len(chunks)
    n_terms = len(keywords)
    if n_docs == 0 or n_terms == 0:
        return np.zeros(n_docs, dtype=np.float64)

    tf_matrix = np.zeros((n_docs, n_terms), dtype=np.float64)
    field_weights = np.array([_resolve_field_weight(c.section) for c in chunks], dtype=np.float64)
    doc_lengths = np.array([max(1.0, float(len(c.text))) for c in chunks], dtype=np.float64)

    for doc_idx, chunk in enumerate(chunks):
        haystack = chunk.text.lower()
        for term_idx, kw in enumerate(keywords):
            tf_matrix[doc_idx, term_idx] = _count_keyword_occurrences(haystack, kw)

    weighted_tf = tf_matrix * field_weights[:, np.newaxis]
    df = np.count_nonzero(tf_matrix > 0, axis=0).astype(np.float64)
    # Smooth Robertson-Sparck Jones IDF that stays strictly positive even for small candidate sets.
    idf = np.log1p((n_docs - df + 0.5) / (df + 0.5))

    avg_dl = float(np.mean(doc_lengths))
    length_norm = 1.0 - b + b * (doc_lengths / max(1.0, avg_dl))
    denom = weighted_tf + k1 * length_norm[:, np.newaxis]
    bm25_terms = idf[np.newaxis, :] * (weighted_tf * (k1 + 1.0)) / np.where(denom > 0.0, denom, 1.0)

    raw_bm25 = np.sum(bm25_terms, axis=1)
    # Normalize smoothly into [0, 1] relative to the JD's query-term scale.
    scale = max(1.5, math.sqrt(float(n_terms)) * 1.35)
    return np.tanh(raw_bm25 / scale)


def _compute_skill_coverage_entropy(jd: JdInput, chunks: Sequence[ResumeChunk]) -> np.ndarray:
    """Measure multi-skill coverage & Shannon entropy per chunk (rewards diverse real evidence)."""
    n_docs = len(chunks)
    if n_docs == 0:
        return np.zeros(0, dtype=np.float64)

    parsed = HardSkillRequirements.parse(jd.as_fields())
    target_skills: list[str] = []
    seen: set[str] = set()
    for group in parsed.required:
        for skill in group:
            if skill not in seen:
                seen.add(skill)
                target_skills.append(skill)
    for skill in parsed.preferred:
        if skill not in seen:
            seen.add(skill)
            target_skills.append(skill)

    if not target_skills:
        return np.zeros(n_docs, dtype=np.float64)

    n_skills = len(target_skills)
    counts = np.zeros((n_docs, n_skills), dtype=np.float64)
    for doc_idx, chunk in enumerate(chunks):
        lower = chunk.text.lower()
        for skill_idx, skill in enumerate(target_skills):
            aliases = HARD_SKILL_ALIASES.get(skill, (skill.lower(),))
            if find_matching_aliases(lower, aliases):
                # Count capped occurrences across aliases so spam cannot dominate entropy.
                occ = sum(_count_keyword_occurrences(lower, alias) for alias in aliases)
                counts[doc_idx, skill_idx] = min(3.0, max(1.0, float(occ)))

    totals = np.sum(counts, axis=1)
    distinct_hits = np.count_nonzero(counts > 0, axis=1).astype(np.float64)
    coverage_ratio = distinct_hits / float(n_skills)

    # Shannon entropy H = -sum(p_i * log2(p_i)) normalized by log2(max(2, n_skills)).
    max_entropy = math.log2(max(2, n_skills))
    normalized_entropy = np.zeros(n_docs, dtype=np.float64)
    for doc_idx in range(n_docs):
        if totals[doc_idx] <= 0.0:
            continue
        probs = counts[doc_idx][counts[doc_idx] > 0] / totals[doc_idx]
        entropy = float(-np.sum(probs * np.log2(probs)))
        normalized_entropy[doc_idx] = min(1.0, entropy / max_entropy)

    return np.clip(0.55 * coverage_ratio + 0.45 * normalized_entropy, 0.0, 1.0)


def hybrid_rerank_and_gate(
    jd: JdInput,
    chunks: Sequence[ResumeChunk],
    *,
    semantic_threshold: float = DEFAULT_SEMANTIC_THRESHOLD,
    top_k: int = DEFAULT_TOP_K,
    hybrid_enabled: bool = True,
    keyword_boost: float = DEFAULT_KEYWORD_BOOST,
    max_keyword_boosts: int = DEFAULT_MAX_KEYWORD_BOOSTS,
) -> RerankResponse:
    """Execute hybrid + scikit-learn cross-interaction rerank + strict 0.72 raw-score gating.

    Invariant mirrored from Java ResumeRagService:
    Lexical boosts, section priors, and scikit-learn interaction features may reorder
    semantically relevant chunks, but MUST NEVER promote a chunk with raw_score < semantic_threshold.
    """
    threshold = max(0.0, min(1.0, semantic_threshold))
    effective_top_k = max(1, top_k)
    keywords = extract_jd_keywords(jd) if hybrid_enabled else []

    jd_blob = "\n".join(part for part in jd.as_fields() if part)
    chunk_texts = [chunk.text for chunk in chunks]

    if hybrid_enabled and chunks:
        bm25f_scores = _compute_bm25f_interaction(chunks, keywords)
        ngram_scores = _compute_char_and_word_alignment(jd_blob, chunk_texts)
        entropy_scores = _compute_skill_coverage_entropy(jd, chunks)
    else:
        zeros = np.zeros(len(chunks), dtype=np.float64)
        bm25f_scores = zeros
        ngram_scores = zeros
        entropy_scores = zeros

    preliminary: list[tuple[ResumeChunk, float, float, float, list[str], RerankFeatureBreakdown]] = []
    for idx, chunk in enumerate(chunks):
        hits = match_keywords(chunk.text, keywords, max_keyword_boosts) if hybrid_enabled else []
        kw_boost = round(keyword_boost * len(hits), 6) if hybrid_enabled else 0.0
        section_bonus = resolve_section_bonus(chunk.section) if hybrid_enabled else 0.0
        boosted = min(0.999, chunk.raw_score + kw_boost + section_bonus) if hybrid_enabled else chunk.raw_score

        bm25f_val = round(float(bm25f_scores[idx]), 6)
        ngram_val = round(float(ngram_scores[idx]), 6)
        entropy_val = round(float(entropy_scores[idx]), 6)
        cross_interaction_bonus = (
            (0.045 * bm25f_val + 0.040 * ngram_val + 0.025 * entropy_val) if hybrid_enabled else 0.0
        )
        rerank_score = min(0.999, boosted + cross_interaction_bonus) if hybrid_enabled else chunk.raw_score

        breakdown = RerankFeatureBreakdown(
            raw_semantic=round(chunk.raw_score, 6),
            bm25f_interaction=bm25f_val,
            char_ngram_alignment=ngram_val,
            skill_coverage_entropy=entropy_val,
            keyword_boost=kw_boost,
            section_bonus=round(section_bonus, 6),
        )
        preliminary.append(
            (chunk, round(boosted, 6), round(rerank_score, 6), section_bonus, hits, breakdown)
        )

    preliminary.sort(key=lambda item: (item[2], item[1], item[0].raw_score), reverse=True)

    reranked: list[RerankedChunk] = []
    kept_count = 0
    over_topk_count = 0
    filtered_count = 0
    boost_would_cross_count = 0

    for chunk, boosted_score, rerank_score, section_bonus, hits, breakdown in preliminary:
        pass_threshold = chunk.raw_score >= threshold
        kept = pass_threshold and kept_count < effective_top_k
        status: ChunkStatus
        if kept:
            status = "kept"
            kept_count += 1
        elif pass_threshold:
            status = "over_topk"
            over_topk_count += 1
        else:
            status = "filtered_below_threshold"
            filtered_count += 1

        boost_would_cross = (not pass_threshold) and (max(boosted_score, rerank_score) >= threshold)
        if boost_would_cross:
            boost_would_cross_count += 1

        reranked.append(
            RerankedChunk(
                chunk_id=chunk.chunk_id,
                section=chunk.section,
                text=chunk.text,
                raw_score=chunk.raw_score,
                boosted_score=boosted_score,
                rerank_score=rerank_score,
                section_bonus=section_bonus,
                matched_keywords=hits,
                kept=kept,
                status=status,
                boost_would_cross=boost_would_cross,
                feature_breakdown=breakdown,
            )
        )

    kept_chunks = [item for item in reranked if item.kept]
    hard_skills = assess_hard_skills(jd, kept_chunks)
    short_circuited = len(kept_chunks) == 0

    return RerankResponse(
        semantic_threshold=threshold,
        top_k=effective_top_k,
        short_circuited=short_circuited,
        kept_count=kept_count,
        over_topk_count=over_topk_count,
        filtered_count=filtered_count,
        boost_would_cross_count=boost_would_cross_count,
        chunks=reranked,
        hard_skills=hard_skills,
    )


async def async_hybrid_rerank_and_gate(
    jd: JdInput,
    chunks: Sequence[ResumeChunk],
    *,
    semantic_threshold: float = DEFAULT_SEMANTIC_THRESHOLD,
    top_k: int = DEFAULT_TOP_K,
    hybrid_enabled: bool = True,
    keyword_boost: float = DEFAULT_KEYWORD_BOOST,
    max_keyword_boosts: int = DEFAULT_MAX_KEYWORD_BOOSTS,
) -> RerankResponse:
    """Async entrypoint offloading CPU-bound reranking without blocking FastAPI's event loop."""
    return await asyncio.to_thread(
        hybrid_rerank_and_gate,
        jd,
        chunks,
        semantic_threshold=semantic_threshold,
        top_k=top_k,
        hybrid_enabled=hybrid_enabled,
        keyword_boost=keyword_boost,
        max_keyword_boosts=max_keyword_boosts,
    )
