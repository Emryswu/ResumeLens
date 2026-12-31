"""Async LLM clients: OpenAI-compatible HTTP client and deterministic MockLLMClient."""

from __future__ import annotations

from abc import ABC, abstractmethod
from collections.abc import Sequence
import json
import os
import re

import httpx
from pydantic import BaseModel, Field

from resumelens_orchestrator.schemas import HardSkillSummary, JdInput, LlmMode, RerankedChunk
from resumelens_orchestrator.security import OrchestratorError, log_safe_boundary

_SENTENCE_SPLIT_RE = re.compile(r"[。\n；;!?！？]+")


class DraftCitation(BaseModel):
    """Unverified citation proposed by the LLM prior to programmatic validation."""

    chunk_id: str
    quote: str
    claim: str = ""


class LLMDiagnosisDraft(BaseModel):
    """Structured JSON draft produced by an LLM client."""

    match_score: float = Field(ge=0.0, le=100.0)
    summary: str
    strengths: list[str] = Field(default_factory=list)
    gaps: list[str] = Field(default_factory=list)
    suggestions: list[str] = Field(default_factory=list)
    citations: list[DraftCitation] = Field(default_factory=list)


class BaseLLMClient(ABC):
    """Async protocol for ResumeLens diagnosis generation and citation self-repair."""

    @abstractmethod
    async def generate_diagnosis(
        self,
        jd: JdInput,
        redacted_kept_chunks: Sequence[RerankedChunk],
        hard_skills: HardSkillSummary,
    ) -> LLMDiagnosisDraft:
        """Generate structured diagnosis grounded ONLY in redacted kept chunks."""

    @abstractmethod
    async def repair_diagnosis(
        self,
        jd: JdInput,
        redacted_kept_chunks: Sequence[RerankedChunk],
        hard_skills: HardSkillSummary,
        previous_draft: LLMDiagnosisDraft,
        validation_errors: Sequence[str],
    ) -> LLMDiagnosisDraft:
        """Repair invalid citations given programmatic verification error feedback."""


class MockLLMClient(BaseLLMClient):
    """Deterministic zero-key client for local dev, demos, and self-healing tests.

    Set ``inject_hallucination_once=True`` to simulate an initial hallucinated citation
    (invalid chunk_id + fabricated quote) and verify LangGraph's repair loop fixes it.
    """

    def __init__(self, *, inject_hallucination_once: bool = False) -> None:
        self._inject_hallucination_once = inject_hallucination_once
        self._injected = False

    async def generate_diagnosis(
        self,
        jd: JdInput,
        redacted_kept_chunks: Sequence[RerankedChunk],
        hard_skills: HardSkillSummary,
    ) -> LLMDiagnosisDraft:
        draft = self._build_grounded_draft(jd, redacted_kept_chunks, hard_skills)
        if self._inject_hallucination_once and not self._injected:
            self._injected = True
            hallucinated = DraftCitation(
                chunk_id="chunk-fabricated-999",
                quote="主导过千万级 QPS 量子计算分布式集群重构并获国家一等奖",
                claim="模型幻觉示例：编造不存在的 chunk 与原文",
            )
            return draft.model_copy(update={"citations": [hallucinated, *draft.citations]})
        return draft

    async def repair_diagnosis(
        self,
        jd: JdInput,
        redacted_kept_chunks: Sequence[RerankedChunk],
        hard_skills: HardSkillSummary,
        previous_draft: LLMDiagnosisDraft,
        validation_errors: Sequence[str],
    ) -> LLMDiagnosisDraft:
        # Re-ground every citation strictly in the visible redacted kept chunks.
        repaired = self._build_grounded_draft(jd, redacted_kept_chunks, hard_skills)
        return repaired.model_copy(
            update={
                "summary": f"{repaired.summary}（已完成引用自愈校验，修正 {len(validation_errors)} 处异常引用）"
            }
        )

    def _build_grounded_draft(
        self,
        jd: JdInput,
        redacted_kept_chunks: Sequence[RerankedChunk],
        hard_skills: HardSkillSummary,
    ) -> LLMDiagnosisDraft:
        avg_sim = (
            sum(chunk.raw_score for chunk in redacted_kept_chunks) / len(redacted_kept_chunks)
            if redacted_kept_chunks
            else 0.0
        )
        raw_score = min(100.0, round(avg_sim * 100.0, 2))
        bounded_score = round(min(raw_score, hard_skills.score_cap), 2)

        strengths: list[str] = []
        if hard_skills.matched:
            strengths.append(f"已命中岗位核心硬技能：{', '.join(hard_skills.matched)}。")
        for chunk in redacted_kept_chunks[:2]:
            snippet = _extract_clean_quote(chunk.text)
            strengths.append(f"在 [{chunk.chunk_id}]（{chunk.section}）中提供了高相关实战证据：{snippet}")

        gaps: list[str] = []
        if hard_skills.missing:
            gaps.append(f"未在过阈简历片段中检出必备硬技能：{', '.join(hard_skills.missing)}。")
        if hard_skills.preferred:
            gaps.append(f"可补充加分项实践经验以提升竞争力：{', '.join(hard_skills.preferred)}。")
        if not gaps:
            gaps.append("必备硬技能已基本覆盖，建议进一步补充量化业务指标与架构权衡细节。")

        suggestions: list[str] = []
        if hard_skills.missing:
            suggestions.append(f"针对缺失项（{', '.join(hard_skills.missing)}）补充具体项目落地方案或压测数据。")
        suggestions.append("在项目经历开头突出可验证的性能/成本指标，与 JD 核心职责逐条对齐。")

        citations: list[DraftCitation] = []
        for chunk in redacted_kept_chunks[:3]:
            quote = _extract_clean_quote(chunk.text)
            citations.append(
                DraftCitation(
                    chunk_id=chunk.chunk_id,
                    quote=quote,
                    claim=f"证据来自 {chunk.section}，语义相似度 {chunk.raw_score:.3f}",
                )
            )

        title = jd.title or "目标岗位"
        summary = (
            f"针对「{title}」，共筛选出 {len(redacted_kept_chunks)} 条过阈简历证据"
            f"（平均原始语义相似度 {avg_sim:.2f}），综合匹配分 {bounded_score:.1f}。"
        )
        return LLMDiagnosisDraft(
            match_score=bounded_score,
            summary=summary,
            strengths=strengths,
            gaps=gaps,
            suggestions=suggestions,
            citations=citations,
        )


class OpenAICompatLLMClient(BaseLLMClient):
    """Async OpenAI-compatible Chat Completions client (DeepSeek / OpenAI / local gateways)."""

    def __init__(
        self,
        *,
        api_key: str | None = None,
        base_url: str | None = None,
        model: str | None = None,
        timeout_seconds: float = 45.0,
        trust_env: bool | None = None,
    ) -> None:
        self.api_key = api_key if api_key is not None else os.getenv("LLM_API_KEY", "")
        self.base_url = (base_url or os.getenv("LLM_BASE_URL", "https://api.deepseek.com/v1")).rstrip("/")
        self.model = model or os.getenv("LLM_MODEL", "deepseek-chat")
        self.timeout_seconds = timeout_seconds
        if trust_env is None:
            self.trust_env = os.getenv("LLM_TRUST_ENV", "false").lower() == "true"
        else:
            self.trust_env = trust_env

    @log_safe_boundary
    async def generate_diagnosis(
        self,
        jd: JdInput,
        redacted_kept_chunks: Sequence[RerankedChunk],
        hard_skills: HardSkillSummary,
    ) -> LLMDiagnosisDraft:
        system_prompt = (
            "You are ResumeLens's strict evidence-grounded recruiter assistant. "
            "Respond ONLY with valid JSON matching keys: "
            "match_score (0-100), summary, strengths (list[str]), gaps (list[str]), "
            "suggestions (list[str]), citations (list[{chunk_id, quote, claim}]). "
            "Provide at least one citation supporting the assessment. Every citation MUST reference "
            "an exact chunk_id from the provided evidence and quote an exact verbatim substring "
            "from that chunk without fabricating text."
        )
        user_payload = {
            "jd": jd.model_dump(),
            "hard_skills": hard_skills.model_dump(),
            "evidence_chunks": [
                {
                    "chunk_id": chunk.chunk_id,
                    "section": chunk.section,
                    "raw_score": chunk.raw_score,
                    "text": chunk.text,
                }
                for chunk in redacted_kept_chunks
            ],
        }
        return await self._call_json_completion(system_prompt, json.dumps(user_payload, ensure_ascii=False))

    @log_safe_boundary
    async def repair_diagnosis(
        self,
        jd: JdInput,
        redacted_kept_chunks: Sequence[RerankedChunk],
        hard_skills: HardSkillSummary,
        previous_draft: LLMDiagnosisDraft,
        validation_errors: Sequence[str],
    ) -> LLMDiagnosisDraft:
        system_prompt = (
            "Your previous JSON diagnosis failed programmatic citation verification. "
            "Return corrected JSON with the exact same schema and at least one supporting citation. "
            "Remove or replace every invalid citation so every chunk_id exists in evidence_chunks "
            "and every quote is a verbatim substring. Correct the score and conclusions to match "
            "the remaining evidence."
        )
        repair_payload = {
            "validation_errors": list(validation_errors),
            "previous_draft": previous_draft.model_dump(),
            "evidence_chunks": [
                {"chunk_id": chunk.chunk_id, "section": chunk.section, "text": chunk.text}
                for chunk in redacted_kept_chunks
            ],
            "hard_skills": hard_skills.model_dump(),
            "jd_title": jd.title,
        }
        return await self._call_json_completion(system_prompt, json.dumps(repair_payload, ensure_ascii=False))

    async def _call_json_completion(self, system_prompt: str, user_content: str) -> LLMDiagnosisDraft:
        if not self.api_key:
            raise OrchestratorError("LLM_API_KEY_MISSING", "LLM_API_KEY is required in openai_compat mode")

        url = f"{self.base_url}/chat/completions"
        headers = {
            "Authorization": f"Bearer {self.api_key}",
            "Content-Type": "application/json",
        }
        body = {
            "model": self.model,
            "temperature": 0.1,
            "response_format": {"type": "json_object"},
            "messages": [
                {"role": "system", "content": system_prompt},
                {"role": "user", "content": user_content},
            ],
        }
        try:
            async with httpx.AsyncClient(timeout=self.timeout_seconds, trust_env=self.trust_env) as client:
                response = await client.post(url, headers=headers, json=body)
                response.raise_for_status()
                data = response.json()
        except httpx.HTTPError as exc:
            raise OrchestratorError("LLM_UPSTREAM_ERROR", "upstream request failed") from exc

        try:
            raw_content = data["choices"][0]["message"]["content"]
            parsed = json.loads(raw_content)
            return LLMDiagnosisDraft.model_validate(parsed)
        except Exception as exc:
            raise OrchestratorError("LLM_INVALID_JSON", "upstream returned invalid diagnosis JSON") from exc


def resolve_llm_client(mode: LlmMode, override: BaseLLMClient | None = None) -> BaseLLMClient:
    if override is not None:
        return override
    if mode == "openai_compat":
        return OpenAICompatLLMClient()
    return MockLLMClient()


def _extract_clean_quote(text: str) -> str:
    """Pick a clean verbatim clause from redacted chunk text for grounded citations."""
    for segment in _SENTENCE_SPLIT_RE.split(text):
        cleaned = segment.strip()
        if len(cleaned) >= 8:
            return cleaned[:80]
    cleaned = text.strip()
    return cleaned[:80]
