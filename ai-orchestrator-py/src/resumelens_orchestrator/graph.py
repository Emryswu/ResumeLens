"""Stateful self-healing LangGraph orchestration workflow for ResumeLens."""

from __future__ import annotations

from collections.abc import AsyncIterator
import operator
from typing import Annotated, Any, Literal, TypedDict

from langgraph.graph import END, START, StateGraph

from resumelens_orchestrator.llm_client import BaseLLMClient, LLMDiagnosisDraft, resolve_llm_client
from resumelens_orchestrator.reranker import async_hybrid_rerank_and_gate
from resumelens_orchestrator.schemas import (
    CitationEvidence,
    CitationVerificationSummary,
    DiagnosisReport,
    HardSkillSummary,
    NodeTrace,
    OrchestrateRequest,
    RedactionStats,
    RerankedChunk,
    ResumeChunk,
    SsePhaseType,
    SseStepEvent,
    VerdictType,
)
from resumelens_orchestrator.security import EvidenceQuoteValidator, PromptRedactor, log_safe_boundary, trace_node

GRAPH_TOPOLOGY: tuple[str, ...] = (
    "parse_and_redact",
    "hybrid_rerank_gate",
    "short_circuit_report",
    "generate_diagnosis",
    "verify_citations",
    "repair_diagnosis",
    "finalize_report",
)


class DiagnosisGraphState(TypedDict, total=False):
    """Shared typed state passed across LangGraph nodes."""

    request: OrchestrateRequest
    raw_chunks_by_id: dict[str, ResumeChunk]
    redacted_chunks_by_id: dict[str, ResumeChunk]
    redaction_stats: RedactionStats
    kept_chunks: list[RerankedChunk]
    filtered_chunks: list[RerankedChunk]
    redacted_kept_chunks: list[RerankedChunk]
    hard_skills: HardSkillSummary
    short_circuited: bool
    llm_calls: int
    repair_attempts: int
    draft: LLMDiagnosisDraft | None
    verified_citations: list[CitationEvidence]
    rejected_citations: list[CitationEvidence]
    rejected_reasons: list[str]
    all_citations_valid: bool
    degraded: bool
    report: DiagnosisReport | None
    trace: Annotated[list[NodeTrace], operator.add]


def build_diagnosis_graph(llm_client: BaseLLMClient | None = None) -> Any:
    """Compile the ResumeLens LangGraph StateGraph with zero-evidence short-circuit & citation self-repair."""

    @trace_node("parse_and_redact")
    @log_safe_boundary
    async def parse_and_redact(state: DiagnosisGraphState) -> dict[str, Any]:
        request = state["request"]
        # Outbound redaction ONLY modifies copies sent to LLM; original chunks remain intact.
        redacted_copies, redaction_stats = PromptRedactor.redact_chunks(request.chunks)
        raw_by_id = {chunk.chunk_id: chunk for chunk in request.chunks}
        redacted_by_id = {chunk.chunk_id: chunk for chunk in redacted_copies}
        return {
            "raw_chunks_by_id": raw_by_id,
            "redacted_chunks_by_id": redacted_by_id,
            "redaction_stats": redaction_stats,
            "llm_calls": 0,
            "repair_attempts": 0,
            "degraded": False,
            "_trace_detail": {
                "input_chunks": len(request.chunks),
                "redacted_chunks": redaction_stats.redacted_chunks,
                "total_masked": redaction_stats.total_masked,
            },
        }

    @trace_node("hybrid_rerank_gate")
    @log_safe_boundary
    async def hybrid_rerank_gate(state: DiagnosisGraphState) -> dict[str, Any]:
        request = state["request"]
        rerank_result = await async_hybrid_rerank_and_gate(
            request.jd,
            request.chunks,
            semantic_threshold=request.semantic_threshold,
            top_k=request.top_k,
            hybrid_enabled=request.hybrid_enabled,
            keyword_boost=request.keyword_boost,
            max_keyword_boosts=request.max_keyword_boosts,
        )
        kept = [chunk for chunk in rerank_result.chunks if chunk.kept]
        filtered = [chunk for chunk in rerank_result.chunks if not chunk.kept]

        redacted_by_id = state["redacted_chunks_by_id"]
        redacted_kept = [
            chunk.model_copy(update={"text": redacted_by_id[chunk.chunk_id].text})
            for chunk in kept
        ]

        return {
            "kept_chunks": kept,
            "filtered_chunks": filtered,
            "redacted_kept_chunks": redacted_kept,
            "hard_skills": rerank_result.hard_skills,
            "short_circuited": rerank_result.short_circuited,
            "_trace_status": "short_circuited" if rerank_result.short_circuited else "ok",
            "_trace_detail": {
                "threshold": rerank_result.semantic_threshold,
                "kept_count": rerank_result.kept_count,
                "filtered_count": rerank_result.filtered_count,
                "over_topk_count": rerank_result.over_topk_count,
                "boost_would_cross_count": rerank_result.boost_would_cross_count,
                "short_circuited": rerank_result.short_circuited,
            },
        }

    def route_after_gate(state: DiagnosisGraphState) -> Literal["short_circuit_report", "generate_diagnosis"]:
        if state.get("short_circuited", False) or not state.get("kept_chunks"):
            return "short_circuit_report"
        return "generate_diagnosis"

    @trace_node("short_circuit_report")
    @log_safe_boundary
    async def short_circuit_report(state: DiagnosisGraphState) -> dict[str, Any]:
        request = state["request"]
        hard_skills = state["hard_skills"]
        filtered = state.get("filtered_chunks", [])
        max_raw = max((chunk.raw_score for chunk in filtered), default=0.0)
        low_score = round(min(25.0, max_raw * 30.0), 2)

        gaps = [
            f"所有 {len(filtered)} 个简历片段的原始语义相似度均低于阈值 {request.semantic_threshold:.2f}（最高 {max_raw:.3f}），已触发零证据短路。"
        ]
        if hard_skills.missing:
            gaps.append(f"规则校验缺失核心技能：{', '.join(hard_skills.missing)}。")

        suggestions = [
            "补充与岗位核心技术栈和业务场景直接相关的项目经历后再重新诊断。",
            "避免仅堆砌关键词；确保项目描述体现真实架构职责与量化结果。",
        ]
        report = DiagnosisReport(
            match_score=low_score,
            verdict="insufficient_evidence",
            short_circuited=True,
            llm_calls=0,
            summary=(
                f"未检出达到语义阈值 {request.semantic_threshold:.2f} 的有效简历证据，"
                "系统已短路跳过大模型调用，防止无中生有并节省 Token。"
            ),
            strengths=[],
            gaps=gaps,
            suggestions=suggestions,
            citations=[],
            hard_skills=hard_skills,
            kept_chunks=[],
            filtered_chunks=filtered,
            redaction_stats=state["redaction_stats"],
            citation_verification=CitationVerificationSummary(
                total_submitted=0,
                verified_count=0,
                rejected_count=0,
                repair_attempts=0,
                degraded=False,
                rejected_reasons=[],
            ),
            trace=[],
        )
        return {
            "report": report,
            "_trace_status": "short_circuited",
            "_trace_detail": {"llm_calls": 0, "max_raw_score": max_raw},
        }

    @trace_node("generate_diagnosis")
    @log_safe_boundary
    async def generate_diagnosis(state: DiagnosisGraphState) -> dict[str, Any]:
        request = state["request"]
        client = resolve_llm_client(request.llm_mode, llm_client)
        # Strictly send ONLY redacted_kept_chunks to the external LLM.
        draft = await client.generate_diagnosis(
            request.jd,
            state["redacted_kept_chunks"],
            state["hard_skills"],
        )
        calls = state.get("llm_calls", 0) + 1
        return {
            "draft": draft,
            "llm_calls": calls,
            "_trace_detail": {
                "llm_mode": request.llm_mode,
                "llm_calls": calls,
                "submitted_citations": len(draft.citations),
            },
        }

    @trace_node("verify_citations")
    @log_safe_boundary
    async def verify_citations(state: DiagnosisGraphState) -> dict[str, Any]:
        draft = state["draft"]
        assert draft is not None
        kept_by_id = {chunk.chunk_id: chunk for chunk in state["kept_chunks"]}
        raw_by_id = state["raw_chunks_by_id"]

        verified: list[CitationEvidence] = []
        rejected: list[CitationEvidence] = []
        reasons: list[str] = []

        for item in draft.citations:
            if item.chunk_id not in kept_by_id:
                reason = f"chunk_id '{item.chunk_id}' is not in kept_chunks"
                rejected.append(
                    CitationEvidence(
                        chunk_id=item.chunk_id,
                        quote=item.quote,
                        claim=item.claim,
                        verified=False,
                        reason=reason,
                    )
                )
                reasons.append(reason)
                continue

            original_text = raw_by_id[item.chunk_id].text
            if not EvidenceQuoteValidator.contains(original_text, item.quote):
                reason = f"quote for '{item.chunk_id}' not found verbatim in redacted visible chunk"
                rejected.append(
                    CitationEvidence(
                        chunk_id=item.chunk_id,
                        quote=item.quote,
                        claim=item.claim,
                        verified=False,
                        reason=reason,
                    )
                )
                reasons.append(reason)
                continue

            verified.append(
                CitationEvidence(
                    chunk_id=item.chunk_id,
                    quote=item.quote,
                    claim=item.claim,
                    verified=True,
                    reason=None,
                )
            )

        if not draft.citations:
            reasons.append("no citations submitted; at least one verified citation is required")
        all_valid = bool(verified) and not rejected
        return {
            "verified_citations": verified,
            "rejected_citations": rejected,
            "rejected_reasons": reasons,
            "all_citations_valid": all_valid,
            "_trace_status": "ok" if all_valid else "degraded",
            "_trace_detail": {
                "verified_count": len(verified),
                "rejected_count": len(rejected),
                "all_valid": all_valid,
            },
        }

    def route_after_verify(state: DiagnosisGraphState) -> Literal["repair_diagnosis", "finalize_report"]:
        if state.get("all_citations_valid", False):
            return "finalize_report"
        request = state["request"]
        if state.get("repair_attempts", 0) < request.max_citation_repairs:
            return "repair_diagnosis"
        return "finalize_report"

    @trace_node("repair_diagnosis")
    @log_safe_boundary
    async def repair_diagnosis(state: DiagnosisGraphState) -> dict[str, Any]:
        request = state["request"]
        draft = state["draft"]
        assert draft is not None
        client = resolve_llm_client(request.llm_mode, llm_client)
        repaired_draft = await client.repair_diagnosis(
            request.jd,
            state["redacted_kept_chunks"],
            state["hard_skills"],
            draft,
            state.get("rejected_reasons", []),
        )
        attempts = state.get("repair_attempts", 0) + 1
        calls = state.get("llm_calls", 0) + 1
        return {
            "draft": repaired_draft,
            "repair_attempts": attempts,
            "llm_calls": calls,
            "_trace_status": "repaired",
            "_trace_detail": {
                "repair_attempt": attempts,
                "error_feedback_count": len(state.get("rejected_reasons", [])),
            },
        }

    @trace_node("finalize_report")
    @log_safe_boundary
    async def finalize_report(state: DiagnosisGraphState) -> dict[str, Any]:
        draft = state["draft"]
        assert draft is not None
        hard_skills = state["hard_skills"]
        verified = state.get("verified_citations", [])
        rejected = state.get("rejected_citations", [])
        rejected_reasons = state.get("rejected_reasons", [])
        repair_attempts = state.get("repair_attempts", 0)

        degraded = not state["all_citations_valid"]
        if degraded:
            # A failed citation check invalidates the entire model assessment, not just the bad quotes.
            # Preserve verified quotes as evidence, but withhold the score and unverified model claims.
            bounded_score = 0.0
            verdict = "insufficient_evidence"
            summary = "安全降级：引用校验未通过，已撤回模型匹配评分及未验证诊断结论。"
            strengths, gaps, suggestions = [], [], []
            visible_citations = [citation.model_copy(update={"claim": ""}) for citation in verified]
        else:
            bounded_score = round(min(draft.match_score, hard_skills.score_cap), 2)
            verdict = _derive_verdict(bounded_score, len(verified))
            summary = draft.summary
            strengths, gaps, suggestions = draft.strengths, draft.gaps, draft.suggestions
            visible_citations = verified

        report = DiagnosisReport(
            match_score=bounded_score,
            verdict=verdict,
            short_circuited=False,
            llm_calls=state.get("llm_calls", 0),
            summary=summary,
            strengths=strengths,
            gaps=gaps,
            suggestions=suggestions,
            # Only programmatically verified quotes may reach the end user.
            citations=visible_citations,
            hard_skills=hard_skills,
            kept_chunks=state.get("kept_chunks", []),
            filtered_chunks=state.get("filtered_chunks", []),
            redaction_stats=state["redaction_stats"],
            citation_verification=CitationVerificationSummary(
                total_submitted=len(verified) + len(rejected),
                verified_count=len(verified),
                rejected_count=len(rejected),
                repair_attempts=repair_attempts,
                degraded=degraded,
                rejected_reasons=rejected_reasons,
            ),
            trace=[],
        )
        return {
            "report": report,
            "degraded": degraded,
            "_trace_status": "degraded" if degraded else "ok",
            "_trace_detail": {
                "final_score": bounded_score,
                "verified_citations": len(verified),
                "stripped_citations": len(rejected),
                "degraded": degraded,
            },
        }

    builder: StateGraph[DiagnosisGraphState] = StateGraph(DiagnosisGraphState)
    builder.add_node("parse_and_redact", parse_and_redact)
    builder.add_node("hybrid_rerank_gate", hybrid_rerank_gate)
    builder.add_node("short_circuit_report", short_circuit_report)
    builder.add_node("generate_diagnosis", generate_diagnosis)
    builder.add_node("verify_citations", verify_citations)
    builder.add_node("repair_diagnosis", repair_diagnosis)
    builder.add_node("finalize_report", finalize_report)

    builder.add_edge(START, "parse_and_redact")
    builder.add_edge("parse_and_redact", "hybrid_rerank_gate")
    builder.add_conditional_edges(
        "hybrid_rerank_gate",
        route_after_gate,
        {
            "short_circuit_report": "short_circuit_report",
            "generate_diagnosis": "generate_diagnosis",
        },
    )
    builder.add_edge("short_circuit_report", END)
    builder.add_edge("generate_diagnosis", "verify_citations")
    builder.add_conditional_edges(
        "verify_citations",
        route_after_verify,
        {
            "repair_diagnosis": "repair_diagnosis",
            "finalize_report": "finalize_report",
        },
    )
    builder.add_edge("repair_diagnosis", "verify_citations")
    builder.add_edge("finalize_report", END)

    return builder.compile()


def _derive_verdict(score: float, verified_citations: int) -> VerdictType:
    if score >= 80.0 and verified_citations > 0:
        return "strong_match"
    if score >= 60.0:
        return "partial_match"
    return "weak_match"


async def run_diagnosis(
    request: OrchestrateRequest,
    *,
    llm_client: BaseLLMClient | None = None,
) -> DiagnosisReport:
    """Execute the full LangGraph state machine and attach accumulated node traces."""
    graph = build_diagnosis_graph(llm_client=llm_client)
    final_state: DiagnosisGraphState = await graph.ainvoke({"request": request, "trace": []})
    report = final_state["report"]
    assert report is not None
    return report.model_copy(update={"trace": list(final_state.get("trace", []))})


async def stream_diagnosis_events(
    request: OrchestrateRequest,
    *,
    llm_client: BaseLLMClient | None = None,
) -> AsyncIterator[SseStepEvent]:
    """Async generator yielding real-time LangGraph step events followed by the final report."""
    graph = build_diagnosis_graph(llm_client=llm_client)
    accumulated_trace: list[NodeTrace] = []
    final_report: DiagnosisReport | None = None

    yield SseStepEvent(
        event="step",
        step="workflow",
        phase="start",
        payload={
            "threshold": request.semantic_threshold,
            "top_k": request.top_k,
            "chunk_count": len(request.chunks),
            "llm_mode": request.llm_mode,
        },
    )

    async for update in graph.astream({"request": request, "trace": []}, stream_mode="updates"):
        for node_name, node_output in update.items():
            if not isinstance(node_output, dict):
                continue
            new_traces: list[NodeTrace] = list(node_output.get("trace", []))
            accumulated_trace.extend(new_traces)
            last_trace = new_traces[-1] if new_traces else None

            if "report" in node_output and node_output["report"] is not None:
                final_report = node_output["report"]

            phase: SsePhaseType = "complete"
            if node_name == "short_circuit_report" or (last_trace and last_trace.status == "short_circuited"):
                phase = "short_circuit"
            elif node_name == "repair_diagnosis":
                phase = "repair"

            yield SseStepEvent(
                event="step",
                step=node_name,
                phase=phase,
                duration_ms=last_trace.duration_ms if last_trace else None,
                payload=last_trace.detail if last_trace else {},
            )

    if final_report is None:
        yield SseStepEvent(
            event="error",
            step="workflow",
            phase="error",
            payload={"code": "REPORT_MISSING"},
        )
        return

    complete_report = final_report.model_copy(update={"trace": accumulated_trace})
    yield SseStepEvent(
        event="done",
        step="workflow",
        phase="done",
        payload={"report": complete_report.model_dump(mode="json")},
    )
