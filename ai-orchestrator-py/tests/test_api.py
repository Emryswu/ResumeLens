"""End-to-end tests for FastAPI endpoints: /health, /v1/rerank, /v1/diagnose, /v1/diagnose/stream, /v1/batch-evaluate."""

from __future__ import annotations

import asyncio
from collections.abc import Sequence
import json

import httpx
import pytest

from resumelens_orchestrator.app import create_app
from resumelens_orchestrator.llm_client import BaseLLMClient, LLMDiagnosisDraft, MockLLMClient
from resumelens_orchestrator.schemas import (
    DiagnosisReport,
    HardSkillSummary,
    JdInput,
    LlmMode,
    RerankedChunk,
)


def _parse_sse_frames(raw_body: str) -> list[tuple[str, dict[str, object]]]:
    frames: list[tuple[str, dict[str, object]]] = []
    for block in raw_body.strip().split("\n\n"):
        if not block.strip():
            continue
        event_name = ""
        data_line = ""
        for line in block.splitlines():
            if line.startswith("event:"):
                event_name = line.removeprefix("event:").strip()
            elif line.startswith("data:"):
                data_line = line.removeprefix("data:").strip()
        if event_name and data_line:
            frames.append((event_name, json.loads(data_line)))
    return frames


def _sample_payload(*, high_score: bool = True) -> dict[str, object]:
    return {
        "jd": {
            "title": "Python AI 应用工程师",
            "description": "构建智能简历诊断与工作流编排服务",
            "requirements": "熟悉 Python/FastAPI/LangGraph；熟悉 MySQL/Redis；有 RAG 经验优先",
        },
        "chunks": [
            {
                "chunk_id": "chunk-1",
                "section": "projects",
                "text": "使用 Python、FastAPI、LangGraph 和 Redis 实现流式简历诊断与重排服务，支持 0.72 阈值门控。",
                "raw_score": 0.86 if high_score else 0.48,
            },
            {
                "chunk_id": "chunk-2",
                "section": "skills",
                "text": "熟练掌握 Pydantic v2 类型校验与 asyncio 并发控制。",
                "raw_score": 0.77 if high_score else 0.51,
            },
        ],
        "semantic_threshold": 0.72,
        "top_k": 5,
        "llm_mode": "mock",
    }


@pytest.mark.asyncio
async def test_health_and_rerank_and_diagnose_endpoints() -> None:
    app = create_app()
    transport = httpx.ASGITransport(app=app)
    async with httpx.AsyncClient(transport=transport, base_url="http://testserver") as client:
        health_resp = await client.get("/health")
        assert health_resp.status_code == 200
        health = health_resp.json()
        assert health["status"] == "ok"
        assert health["defaults"]["semantic_threshold"] == 0.72
        assert "verify_citations" in health["graph_nodes"]

        rerank_resp = await client.post("/v1/rerank", json=_sample_payload(high_score=True))
        assert rerank_resp.status_code == 200
        rerank = rerank_resp.json()
        assert rerank["kept_count"] == 2
        assert rerank["short_circuited"] is False
        assert "MySQL" in rerank["hard_skills"]["missing"]

        diagnose_resp = await client.post("/v1/diagnose", json=_sample_payload(high_score=True))
        assert diagnose_resp.status_code == 200
        report = DiagnosisReport.model_validate(diagnose_resp.json())
        assert report.short_circuited is False
        assert report.llm_calls == 1
        assert len(report.citations) >= 1
        assert all(c.verified for c in report.citations)


@pytest.mark.asyncio
async def test_pydantic_rejects_duplicate_chunk_ids_and_empty_jd() -> None:
    app = create_app()
    transport = httpx.ASGITransport(app=app)
    async with httpx.AsyncClient(transport=transport, base_url="http://testserver") as client:
        dup_payload = _sample_payload()
        dup_payload["chunks"] = [
            {"chunk_id": "dup-1", "section": "projects", "text": "A", "raw_score": 0.8},
            {"chunk_id": "dup-1", "section": "projects", "text": "B", "raw_score": 0.8},
        ]
        assert (await client.post("/v1/diagnose", json=dup_payload)).status_code == 422

        empty_jd_payload = _sample_payload()
        empty_jd_payload["jd"] = {"title": "", "description": "", "requirements": ""}
        assert (await client.post("/v1/diagnose", json=empty_jd_payload)).status_code == 422


@pytest.mark.asyncio
async def test_diagnose_stream_sse_emits_step_timeline_and_done_report() -> None:
    app = create_app(lambda _: MockLLMClient(inject_hallucination_once=True))
    transport = httpx.ASGITransport(app=app)
    async with httpx.AsyncClient(transport=transport, base_url="http://testserver") as client:
        resp = await client.post("/v1/diagnose/stream", json=_sample_payload(high_score=True))
        assert resp.status_code == 200
        assert resp.headers["content-type"].startswith("text/event-stream")

        frames = _parse_sse_frames(resp.text)
        events = [name for name, _ in frames]
        steps = [payload["step"] for _, payload in frames]

        assert events[0] == "step"
        assert events[-1] == "done"
        assert "parse_and_redact" in steps
        assert "hybrid_rerank_gate" in steps
        assert "repair_diagnosis" in steps
        assert "verify_citations" in steps

        done_payload = frames[-1][1]["payload"]
        assert isinstance(done_payload, dict)
        final_report = DiagnosisReport.model_validate(done_payload["report"])
        assert final_report.citation_verification.repair_attempts == 1
        assert all(c.verified for c in final_report.citations)


@pytest.mark.asyncio
async def test_batch_evaluate_enforces_concurrency_limit_and_aggregates_metrics() -> None:
    active = 0
    peak_active = 0
    lock = asyncio.Lock()

    class ConcurrencyTrackingLLM(BaseLLMClient):
        async def generate_diagnosis(
            self,
            jd: JdInput,
            redacted_kept_chunks: Sequence[RerankedChunk],
            hard_skills: HardSkillSummary,
        ) -> LLMDiagnosisDraft:
            nonlocal active, peak_active
            async with lock:
                active += 1
                peak_active = max(peak_active, active)
            try:
                await asyncio.sleep(0.02)
                return await MockLLMClient().generate_diagnosis(jd, redacted_kept_chunks, hard_skills)
            finally:
                async with lock:
                    active -= 1

        async def repair_diagnosis(
            self,
            jd: JdInput,
            redacted_kept_chunks: Sequence[RerankedChunk],
            hard_skills: HardSkillSummary,
            previous_draft: LLMDiagnosisDraft,
            validation_errors: Sequence[str],
        ) -> LLMDiagnosisDraft:
            return previous_draft

    def factory(_: LlmMode) -> BaseLLMClient:
        return ConcurrencyTrackingLLM()

    app = create_app(factory)
    transport = httpx.ASGITransport(app=app)
    batch_payload = {
        "max_concurrency": 2,
        "items": [
            {"pair_id": "pair-pos-1", "request": _sample_payload(high_score=True)},
            {"pair_id": "pair-pos-2", "request": _sample_payload(high_score=True)},
            {"pair_id": "pair-pos-3", "request": _sample_payload(high_score=True)},
            {"pair_id": "pair-neg-1", "request": _sample_payload(high_score=False)},
        ],
    }

    async with httpx.AsyncClient(transport=transport, base_url="http://testserver") as client:
        resp = await client.post("/v1/batch-evaluate", json=batch_payload)
        assert resp.status_code == 200
        body = resp.json()

        assert body["total"] == 4
        assert body["succeeded"] == 4
        assert body["short_circuited_count"] == 1
        assert body["short_circuit_rate"] == 0.25
        assert body["first_pass_citation_rate"] == 1.0
        assert body["p95_latency_ms"] >= body["mean_latency_ms"] or body["p95_latency_ms"] > 0
        assert peak_active <= 2
        assert peak_active >= 1


@pytest.mark.asyncio
async def test_diagnose_stream_short_circuit_emits_short_circuit_phase() -> None:
    app = create_app()
    transport = httpx.ASGITransport(app=app)
    async with httpx.AsyncClient(transport=transport, base_url="http://testserver") as client:
        resp = await client.post("/v1/diagnose/stream", json=_sample_payload(high_score=False))
        assert resp.status_code == 200
        frames = _parse_sse_frames(resp.text)
        phases = [payload["phase"] for _, payload in frames]
        assert "short_circuit" in phases
        assert frames[-1][0] == "done"
        report = DiagnosisReport.model_validate(frames[-1][1]["payload"]["report"])
        assert report.short_circuited is True
        assert report.llm_calls == 0


@pytest.mark.asyncio
async def test_openai_compat_missing_key_returns_log_safe_502(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("LLM_API_KEY", raising=False)
    app = create_app()
    transport = httpx.ASGITransport(app=app)
    payload = _sample_payload(high_score=True)
    payload["llm_mode"] = "openai_compat"
    async with httpx.AsyncClient(transport=transport, base_url="http://testserver") as client:
        resp = await client.post("/v1/diagnose", json=payload)
        assert resp.status_code == 502
        body = resp.json()
        assert body["error_code"] == "LLM_API_KEY_MISSING"
        assert "type=OrchestratorError" in body["detail"]
        assert "LLM_API_KEY is required" not in body["detail"]



class NeverCitesLLM(MockLLMClient):
    async def generate_diagnosis(self, jd, redacted_kept_chunks, hard_skills):
        return LLMDiagnosisDraft(
            match_score=99.0,
            summary="Unverified summary",
            strengths=["Unverified strength"],
            gaps=["Unverified gap"],
            suggestions=["Unverified suggestion"],
            citations=[],
        )

    async def repair_diagnosis(self, jd, redacted_kept_chunks, hard_skills, previous_draft, validation_errors):
        assert any("no citations" in reason for reason in validation_errors)
        return previous_draft


@pytest.mark.asyncio
@pytest.mark.parametrize("repair_budget", [0, 1])
async def test_empty_citation_diagnosis_degrades_in_all_endpoints(repair_budget: int) -> None:
    app = create_app(lambda _: NeverCitesLLM())
    transport = httpx.ASGITransport(app=app)
    payload = _sample_payload()
    payload["max_citation_repairs"] = repair_budget

    def assert_degraded(raw_report):
        report = DiagnosisReport.model_validate(raw_report)
        assert report.match_score == 0.0
        assert report.verdict == "insufficient_evidence"
        assert report.short_circuited is False
        assert report.llm_calls == 1 + repair_budget
        assert report.strengths == report.gaps == report.suggestions == report.citations == []
        assert "Unverified" not in report.summary
        verification = report.citation_verification
        assert verification.degraded is True
        assert verification.total_submitted == verification.verified_count == verification.rejected_count == 0
        assert verification.repair_attempts == repair_budget
        assert any("no citations" in reason for reason in verification.rejected_reasons)

    async with httpx.AsyncClient(transport=transport, base_url="http://testserver") as client:
        resp = await client.post("/v1/diagnose", json=payload)
        assert resp.status_code == 200
        assert_degraded(resp.json())

        resp = await client.post("/v1/diagnose/stream", json=payload)
        assert resp.status_code == 200
        frames = _parse_sse_frames(resp.text)
        assert frames[-1][0] == "done"
        assert_degraded(frames[-1][1]["payload"]["report"])

        resp = await client.post("/v1/batch-evaluate", json={
            "items": [{"pair_id": "empty-citations", "request": payload}],
        })
        assert resp.status_code == 200
        batch = resp.json()
        assert batch["first_pass_citation_rate"] == 0.0
        assert batch["results"][0]["first_pass_verified"] is False
        assert_degraded(batch["results"][0]["report"])
