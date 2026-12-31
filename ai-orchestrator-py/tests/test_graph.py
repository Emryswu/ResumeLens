"""Tests for LangGraph StateGraph: redaction boundary, 0-call short-circuit, self-healing citation loop, and safe degradation."""

from __future__ import annotations

from collections.abc import Sequence

from resumelens_orchestrator.graph import run_diagnosis
from resumelens_orchestrator.llm_client import (
    BaseLLMClient,
    DraftCitation,
    LLMDiagnosisDraft,
    MockLLMClient,
)
from resumelens_orchestrator.schemas import (
    HardSkillSummary,
    JdInput,
    OrchestrateRequest,
    RerankedChunk,
    ResumeChunk,
)


class SpyLLMClient(BaseLLMClient):
    """Spy client that records calls and payloads received from LangGraph."""

    def __init__(self, *, always_hallucinate: bool = False, cite_filtered_chunk_id: str | None = None) -> None:
        self.generate_calls = 0
        self.repair_calls = 0
        self.received_chunk_texts: list[str] = []
        self.always_hallucinate = always_hallucinate
        self.cite_filtered_chunk_id = cite_filtered_chunk_id

    async def generate_diagnosis(
        self,
        jd: JdInput,
        redacted_kept_chunks: Sequence[RerankedChunk],
        hard_skills: HardSkillSummary,
    ) -> LLMDiagnosisDraft:
        self.generate_calls += 1
        self.received_chunk_texts.extend(chunk.text for chunk in redacted_kept_chunks)
        if self.cite_filtered_chunk_id:
            return LLMDiagnosisDraft(
                match_score=82.0,
                summary="引用了被阈值过滤掉的低分片段。",
                strengths=["示例"],
                gaps=[],
                suggestions=[],
                citations=[
                    DraftCitation(
                        chunk_id=self.cite_filtered_chunk_id,
                        quote="这段来自未过阈片段",
                        claim="越权引用未过阈 chunk",
                    )
                ],
            )
        if self.always_hallucinate:
            return LLMDiagnosisDraft(
                match_score=95.0,
                summary="顽固幻觉输出。",
                strengths=["虚构亮点"],
                gaps=[],
                suggestions=[],
                citations=[
                    DraftCitation(
                        chunk_id="chunk-nonexistent",
                        quote="这段话简历里完全不存在",
                        claim="幻觉引用",
                    )
                ],
            )
        return await MockLLMClient().generate_diagnosis(jd, redacted_kept_chunks, hard_skills)

    async def repair_diagnosis(
        self,
        jd: JdInput,
        redacted_kept_chunks: Sequence[RerankedChunk],
        hard_skills: HardSkillSummary,
        previous_draft: LLMDiagnosisDraft,
        validation_errors: Sequence[str],
    ) -> LLMDiagnosisDraft:
        self.repair_calls += 1
        if self.always_hallucinate:
            # Keep returning an invalid citation to test degraded stripping.
            return previous_draft
        return await MockLLMClient().repair_diagnosis(
            jd, redacted_kept_chunks, hard_skills, previous_draft, validation_errors
        )


def _sample_request(*, high_score: bool = True, max_citation_repairs: int = 1) -> OrchestrateRequest:
    return OrchestrateRequest(
        jd=JdInput(
            title="AI 应用开发工程师",
            requirements="熟悉 Python/FastAPI/LangGraph；熟悉 Java/Go 任选其一；有 RAG 落地经验优先",
        ),
        chunks=[
            ResumeChunk(
                chunk_id="chunk-1",
                section="projects",
                text=(
                    "主导 ResumeLens 双栈改造，使用 Python + FastAPI + LangGraph 搭建异步诊断编排服务，"
                    "并保留 Spring Boot 主后端。联系手机 13812345678，邮箱 arthur@example.com。"
                ),
                raw_score=0.88 if high_score else 0.55,
            ),
            ResumeChunk(
                chunk_id="chunk-low",
                section="summary",
                text="这段来自未过阈片段，记录了一些校园社团活动。",
                raw_score=0.45,
            ),
        ],
        semantic_threshold=0.72,
        top_k=5,
        max_citation_repairs=max_citation_repairs,
    )


async def test_graph_zero_evidence_short_circuit_makes_zero_llm_calls() -> None:
    spy = SpyLLMClient()
    request = _sample_request(high_score=False)

    report = await run_diagnosis(request, llm_client=spy)

    assert report.short_circuited is True
    assert report.verdict == "insufficient_evidence"
    assert report.llm_calls == 0
    assert spy.generate_calls == 0
    assert spy.repair_calls == 0
    assert report.kept_chunks == []
    assert len(report.filtered_chunks) == 2

    steps = [entry.step_name for entry in report.trace]
    assert steps == ["parse_and_redact", "hybrid_rerank_gate", "short_circuit_report"]


async def test_graph_redacts_outbound_llm_input_without_mutating_original_chunks() -> None:
    spy = SpyLLMClient()
    request = _sample_request(high_score=True)

    report = await run_diagnosis(request, llm_client=spy)

    assert report.short_circuited is False
    assert report.llm_calls == 1
    assert report.redaction_stats.phones_masked == 1
    assert report.redaction_stats.emails_masked == 1

    # Outbound text sent to LLM must never contain raw phone or email.
    assert spy.received_chunk_texts
    for sent_text in spy.received_chunk_texts:
        assert "13812345678" not in sent_text
        assert "arthur@example.com" not in sent_text
        assert "[REDACTED_PHONE]" in sent_text
        assert "[REDACTED_EMAIL]" in sent_text

    # Original request chunk text remains intact.
    assert "13812345678" in request.chunks[0].text
    assert all(citation.verified for citation in report.citations)


async def test_graph_self_healing_loop_catches_hallucination_and_repairs_it() -> None:
    hallucinating_once = MockLLMClient(inject_hallucination_once=True)
    request = _sample_request(high_score=True, max_citation_repairs=1)

    report = await run_diagnosis(request, llm_client=hallucinating_once)

    steps = [entry.step_name for entry in report.trace]
    assert steps == [
        "parse_and_redact",
        "hybrid_rerank_gate",
        "generate_diagnosis",
        "verify_citations",
        "repair_diagnosis",
        "verify_citations",
        "finalize_report",
    ]
    assert report.llm_calls == 2
    assert report.citation_verification.repair_attempts == 1
    assert report.citation_verification.rejected_count == 0
    assert report.citation_verification.degraded is False
    assert len(report.citations) >= 1
    assert all(citation.verified for citation in report.citations)
    assert all(citation.chunk_id != "chunk-fabricated-999" for citation in report.citations)


async def test_graph_degrades_safely_and_strips_unverified_citations_when_repair_exhausted() -> None:
    stubborn = SpyLLMClient(always_hallucinate=True)
    request = _sample_request(high_score=True, max_citation_repairs=1)

    report = await run_diagnosis(request, llm_client=stubborn)

    assert stubborn.generate_calls == 1
    assert stubborn.repair_calls == 1
    assert report.citation_verification.repair_attempts == 1
    assert report.citation_verification.degraded is True
    assert report.citation_verification.rejected_count == 1
    # Fabricated citation MUST be stripped before reaching the user!
    assert report.citations == []
    assert report.match_score == 0.0
    assert report.verdict == "insufficient_evidence"
    assert report.strengths == report.gaps == report.suggestions == []
    assert "安全降级" in report.summary


async def test_graph_rejects_citation_pointing_to_filtered_chunk() -> None:
    spy = SpyLLMClient(cite_filtered_chunk_id="chunk-low")
    request = _sample_request(high_score=True, max_citation_repairs=1)

    report = await run_diagnosis(request, llm_client=spy)

    # First pass cited chunk-low (filtered below 0.72), triggering repair_diagnosis.
    assert spy.generate_calls == 1
    assert spy.repair_calls == 1
    assert report.citation_verification.repair_attempts == 1
    assert all(citation.chunk_id == "chunk-1" for citation in report.citations)


class MissingCitationsLLM(MockLLMClient):
    async def generate_diagnosis(self, jd, redacted_kept_chunks, hard_skills):
        return LLMDiagnosisDraft(
            match_score=99.0,
            summary="Unverified summary",
            strengths=["Unverified strength"],
            gaps=["Unverified gap"],
            suggestions=["Unverified suggestion"],
            citations=[],
        )


async def test_graph_missing_citations_trigger_repair() -> None:
    report = await run_diagnosis(_sample_request(), llm_client=MissingCitationsLLM())

    assert report.llm_calls == 2
    assert report.citation_verification.repair_attempts == 1
    assert len(report.citations) > 0
    assert all(c.verified for c in report.citations)
    assert report.citation_verification.degraded is False
    assert "Unverified" not in report.summary


class PartlyGroundedLLM(MockLLMClient):
    async def generate_diagnosis(self, jd, redacted_kept_chunks, hard_skills):
        draft = await super().generate_diagnosis(jd, redacted_kept_chunks, hard_skills)
        return draft.model_copy(update={
            "match_score": 99.0,
            "summary": "Unverified summary",
            "strengths": ["Unverified strength"],
            "citations": [
                *draft.citations,
                DraftCitation(chunk_id="chunk-1", quote="fabricated quote", claim="Unverified claim"),
            ],
        })

    async def repair_diagnosis(self, jd, redacted_kept_chunks, hard_skills, previous_draft, validation_errors):
        return previous_draft


async def test_graph_partial_citations_cannot_justify_unverified_assessment() -> None:
    report = await run_diagnosis(_sample_request(), llm_client=PartlyGroundedLLM())

    assert report.citation_verification.repair_attempts == 1
    assert report.citation_verification.degraded is True
    assert report.citation_verification.rejected_count == 1
    assert report.citation_verification.verified_count == len(report.citations) > 0
    assert all(c.verified and not c.claim for c in report.citations)
    assert report.match_score == 0.0
    assert report.verdict == "insufficient_evidence"
    assert report.strengths == report.gaps == report.suggestions == []
    assert "Unverified" not in report.summary
