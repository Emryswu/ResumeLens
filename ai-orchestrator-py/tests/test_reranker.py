"""Tests for hybrid reranking, 0.72 semantic threshold gating, and zero-evidence short-circuit."""

from __future__ import annotations

from resumelens_orchestrator.reranker import hybrid_rerank_and_gate
from resumelens_orchestrator.schemas import JdInput, ResumeChunk


def test_lexical_boost_reorders_passing_chunks_but_never_crosses_072_gate() -> None:
    jd = JdInput(
        title="AI 编排工程师",
        requirements="熟悉 FastAPI、LangGraph、Pydantic、RAG 检索系统",
    )
    chunks = [
        # High raw similarity, fewer keywords, lower section weight -> should be reordered behind chunk-b.
        ResumeChunk(
            chunk_id="chunk-a",
            section="education",
            text="硕士期间研究自然语言处理与检索增强系统基础算法。",
            raw_score=0.78,
        ),
        # Slightly lower raw similarity (still >= 0.72), rich keyword hits + projects section -> boosted above chunk-a.
        ResumeChunk(
            chunk_id="chunk-b",
            section="projects",
            text="主导 FastAPI + LangGraph + Pydantic 多节点 RAG 编排服务落地。",
            raw_score=0.75,
        ),
        # Hard negative below 0.72: even with 3 keyword boosts (+0.105) + section bonus, raw_score < 0.72 MUST be filtered!
        ResumeChunk(
            chunk_id="chunk-low-boosted",
            section="projects",
            text="听说过 FastAPI、LangGraph、Pydantic 和 RAG 概念，未做过实际项目。",
            raw_score=0.69,
        ),
    ]

    result = hybrid_rerank_and_gate(jd, chunks, semantic_threshold=0.72, top_k=5)

    assert result.short_circuited is False
    assert result.kept_count == 2
    assert result.filtered_count == 1
    assert result.boost_would_cross_count == 1

    kept_ids = [item.chunk_id for item in result.chunks if item.kept]
    assert kept_ids == ["chunk-b", "chunk-a"]

    low_item = next(item for item in result.chunks if item.chunk_id == "chunk-low-boosted")
    assert low_item.kept is False
    assert low_item.status == "filtered_below_threshold"
    assert low_item.boosted_score >= 0.72
    assert low_item.boost_would_cross is True


def test_over_topk_status_is_marked_correctly() -> None:
    jd = JdInput(title="后端开发", requirements="熟悉 Python 与 Redis")
    chunks = [
        ResumeChunk(chunk_id=f"chunk-{i}", section="projects", text=f"Python Redis 项目 {i}", raw_score=0.80 + i * 0.02)
        for i in range(4)
    ]

    result = hybrid_rerank_and_gate(jd, chunks, semantic_threshold=0.72, top_k=2)

    assert result.kept_count == 2
    assert result.over_topk_count == 2
    assert result.filtered_count == 0
    statuses = [item.status for item in result.chunks]
    assert statuses.count("kept") == 2
    assert statuses.count("over_topk") == 2


def test_all_chunks_below_threshold_triggers_short_circuit() -> None:
    jd = JdInput(title="Java 架构师", requirements="熟悉 Java/Spring Boot/MySQL/Redis")
    chunks = [
        ResumeChunk(chunk_id="chunk-1", section="experience", text="负责线下门店运营与排班管理。", raw_score=0.41),
        ResumeChunk(chunk_id="chunk-2", section="education", text="市场营销专业本科毕业。", raw_score=0.52),
    ]

    result = hybrid_rerank_and_gate(jd, chunks, semantic_threshold=0.72, top_k=5)

    assert result.short_circuited is True
    assert result.kept_count == 0
    assert result.filtered_count == 2
    assert result.hard_skills.matched == []
    assert result.hard_skills.missing == ["Java", "Spring Boot", "MySQL", "Redis"]


def test_sklearn_cross_interaction_features_separate_equal_raw_score_chunks_and_respect_gate() -> None:
    jd = JdInput(
        title="AI 后端工程师",
        description="负责简历解析与智能匹配精排服务",
        requirements="熟悉 Java、Spring Boot、Python、FastAPI、Redis、RAG",
    )
    chunks = [
        # Equal raw_score=0.76, repeats a single skill only -> lower skill diversity & phrase alignment
        ResumeChunk(
            chunk_id="chunk-spam",
            section="summary",
            text="熟悉 Java、Java、Java，具备一般软件研发与文档整理能力。",
            raw_score=0.76,
        ),
        # Equal raw_score=0.76, rich multi-skill project evidence -> higher BM25F + char n-gram + entropy
        ResumeChunk(
            chunk_id="chunk-rich",
            section="projects",
            text="基于 Java Spring Boot、Python FastAPI 与 Redis 打造简历解析与智能匹配精排 RAG 服务。",
            raw_score=0.76,
        ),
        # Still strictly blocked below 0.72 even with maximum cross-interaction features
        ResumeChunk(
            chunk_id="chunk-below-gate",
            section="projects",
            text="Java Spring Boot Python FastAPI Redis RAG 简历解析与智能匹配精排服务。",
            raw_score=0.71,
        ),
    ]

    result = hybrid_rerank_and_gate(jd, chunks, semantic_threshold=0.72, top_k=5)

    assert result.kept_count == 2
    assert result.filtered_count == 1
    kept_ids = [item.chunk_id for item in result.chunks if item.kept]
    assert kept_ids == ["chunk-rich", "chunk-spam"]

    rich = next(item for item in result.chunks if item.chunk_id == "chunk-rich")
    spam = next(item for item in result.chunks if item.chunk_id == "chunk-spam")
    below = next(item for item in result.chunks if item.chunk_id == "chunk-below-gate")

    assert rich.feature_breakdown is not None
    assert spam.feature_breakdown is not None
    assert rich.rerank_score > spam.rerank_score
    assert rich.feature_breakdown.bm25f_interaction > spam.feature_breakdown.bm25f_interaction
    assert rich.feature_breakdown.char_ngram_alignment > spam.feature_breakdown.char_ngram_alignment
    assert rich.feature_breakdown.skill_coverage_entropy > spam.feature_breakdown.skill_coverage_entropy

    assert below.kept is False
    assert below.status == "filtered_below_threshold"
    assert below.boost_would_cross is True
