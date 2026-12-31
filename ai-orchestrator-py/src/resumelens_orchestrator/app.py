"""FastAPI microservice exposing hybrid rerank, LangGraph diagnosis, SSE streaming, and concurrent batch eval."""

from __future__ import annotations

import asyncio
from collections.abc import AsyncIterator, Callable
import json
import math
import time
from typing import Any

from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse, StreamingResponse
from pydantic import ValidationError

from resumelens_orchestrator.graph import GRAPH_TOPOLOGY, run_diagnosis, stream_diagnosis_events
from resumelens_orchestrator.llm_client import BaseLLMClient, resolve_llm_client
from resumelens_orchestrator.pdf_layout import async_parse_pdf_layout, decode_pdf_base64
from resumelens_orchestrator.reranker import async_hybrid_rerank_and_gate
from resumelens_orchestrator.schemas import (
    DEFAULT_KEYWORD_BOOST,
    DEFAULT_MAX_KEYWORD_BOOSTS,
    DEFAULT_SEMANTIC_THRESHOLD,
    DEFAULT_TOP_K,
    BatchEvaluateItem,
    BatchEvaluateRequest,
    BatchEvaluateResponse,
    BatchItemResult,
    DiagnosisReport,
    LlmMode,
    OrchestrateRequest,
    PdfLayoutRequest,
    PdfLayoutResponse,
    RerankRequest,
    RerankResponse,
    SseStepEvent,
)
from resumelens_orchestrator.security import LogSafe, OrchestratorError

LlmClientFactory = Callable[[LlmMode], BaseLLMClient]


def _default_client_factory(mode: LlmMode) -> BaseLLMClient:
    return resolve_llm_client(mode)


def _format_sse(event: SseStepEvent) -> str:
    data = json.dumps(event.model_dump(mode="json"), ensure_ascii=False)
    return f"event: {event.event}\ndata: {data}\n\n"


def _compute_p95(latencies: list[float]) -> float:
    if not latencies:
        return 0.0
    ordered = sorted(latencies)
    index = max(0, math.ceil(0.95 * len(ordered)) - 1)
    return round(ordered[index], 3)


def create_app(llm_client_factory: LlmClientFactory | None = None) -> FastAPI:
    """Application factory supporting clean LLM dependency injection for tests."""
    factory = llm_client_factory or _default_client_factory

    app = FastAPI(
        title="ResumeLens AI Orchestrator",
        version="0.1.0",
        description=(
            "Python AI orchestration layer paired with ResumeLens Spring Boot backend: "
            "hybrid rerank + 0.72 gating, LangGraph self-healing citations, SSE streaming, and batch concurrency."
        ),
    )

    @app.exception_handler(OrchestratorError)
    async def handle_orchestrator_error(_: Any, exc: OrchestratorError) -> JSONResponse:
        # Never echo raw exception message back to clients; return bounded error code + safe summary.
        return JSONResponse(
            status_code=502 if exc.code.startswith("LLM_") else 400,
            content={"error_code": exc.code, "detail": LogSafe.describe(exc)},
        )

    @app.get("/health")
    async def health() -> dict[str, Any]:
        return {
            "status": "ok",
            "service": "resumelens-ai-orchestrator",
            "capabilities": [
                "pdf_layout_xy_cut",
                "sklearn_cross_interaction_rerank",
                "langgraph_citation_self_repair",
                "sse_diagnosis_stream",
            ],
            "graph_nodes": list(GRAPH_TOPOLOGY),
            "defaults": {
                "semantic_threshold": DEFAULT_SEMANTIC_THRESHOLD,
                "top_k": DEFAULT_TOP_K,
                "keyword_boost": DEFAULT_KEYWORD_BOOST,
                "max_keyword_boosts": DEFAULT_MAX_KEYWORD_BOOSTS,
            },
        }

    @app.post("/v1/parse/pdf-layout", response_model=PdfLayoutResponse)
    async def parse_pdf_layout_endpoint(request: Request) -> PdfLayoutResponse:
        content_type = (request.headers.get("content-type") or "").lower()
        if "application/pdf" in content_type or "application/octet-stream" in content_type:
            raw_bytes = await request.body()
            return await async_parse_pdf_layout(raw_bytes)

        try:
            body = await request.json()
            parsed_req = PdfLayoutRequest.model_validate(body)
        except (ValueError, ValidationError) as exc:
            raise OrchestratorError("INVALID_PDF_REQUEST", "invalid pdf layout request payload") from exc

        pdf_bytes = decode_pdf_base64(parsed_req.pdf_base64)
        return await async_parse_pdf_layout(
            pdf_bytes,
            max_pages=parsed_req.max_pages,
            strip_header_footer=parsed_req.strip_header_footer,
        )

    @app.post("/v1/rerank", response_model=RerankResponse)
    async def rerank(request: RerankRequest) -> RerankResponse:
        return await async_hybrid_rerank_and_gate(
            request.jd,
            request.chunks,
            semantic_threshold=request.semantic_threshold,
            top_k=request.top_k,
            hybrid_enabled=request.hybrid_enabled,
            keyword_boost=request.keyword_boost,
            max_keyword_boosts=request.max_keyword_boosts,
        )

    @app.post("/v1/diagnose", response_model=DiagnosisReport)
    async def diagnose(request: OrchestrateRequest) -> DiagnosisReport:
        client = factory(request.llm_mode)
        return await run_diagnosis(request, llm_client=client)

    @app.post("/v1/diagnose/stream")
    async def diagnose_stream(request: OrchestrateRequest) -> StreamingResponse:
        client = factory(request.llm_mode)

        async def event_generator() -> AsyncIterator[str]:
            try:
                async for step_event in stream_diagnosis_events(request, llm_client=client):
                    yield _format_sse(step_event)
            except BaseException as exc:
                error_event = SseStepEvent(
                    event="error",
                    step="workflow",
                    phase="error",
                    payload={"error_code": getattr(exc, "code", "STREAM_FAILED"), "safe_summary": LogSafe.describe(exc)},
                )
                yield _format_sse(error_event)

        return StreamingResponse(
            event_generator(),
            media_type="text/event-stream",
            headers={
                "Cache-Control": "no-cache",
                "Connection": "keep-alive",
                "X-Accel-Buffering": "no",
            },
        )

    @app.post("/v1/batch-evaluate", response_model=BatchEvaluateResponse)
    async def batch_evaluate(request: BatchEvaluateRequest) -> BatchEvaluateResponse:
        semaphore = asyncio.Semaphore(request.max_concurrency)

        async def evaluate_one(item: BatchEvaluateItem) -> BatchItemResult:
            async with semaphore:
                started = time.perf_counter()
                client = factory(item.request.llm_mode)
                report = await run_diagnosis(item.request, llm_client=client)
                latency_ms = round((time.perf_counter() - started) * 1000.0, 3)
                first_pass = (
                    (not report.short_circuited)
                    and report.citation_verification.repair_attempts == 0
                    and report.citation_verification.rejected_count == 0
                    and report.citation_verification.verified_count > 0
                )
                return BatchItemResult(
                    pair_id=item.pair_id,
                    latency_ms=latency_ms,
                    first_pass_verified=first_pass,
                    report=report,
                )

        results = list(await asyncio.gather(*(evaluate_one(item) for item in request.items)))
        total = len(results)
        short_circuited_count = sum(1 for r in results if r.report.short_circuited)
        llm_evaluated = [r for r in results if not r.report.short_circuited]
        first_pass_count = sum(1 for r in llm_evaluated if r.first_pass_verified)
        latencies = [r.latency_ms for r in results]

        return BatchEvaluateResponse(
            total=total,
            succeeded=total,
            short_circuited_count=short_circuited_count,
            short_circuit_rate=round(short_circuited_count / total, 4) if total else 0.0,
            first_pass_citation_rate=(
                round(first_pass_count / len(llm_evaluated), 4) if llm_evaluated else 1.0
            ),
            mean_latency_ms=round(sum(latencies) / total, 3) if total else 0.0,
            p95_latency_ms=_compute_p95(latencies),
            results=results,
        )

    return app


app = create_app()
