"""Pydantic v2 data contracts with strict type hints for ResumeLens AI Orchestrator."""

from __future__ import annotations

from typing import Annotated, Any, Literal

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator

DEFAULT_SEMANTIC_THRESHOLD: float = 0.72
DEFAULT_TOP_K: int = 5
DEFAULT_KEYWORD_BOOST: float = 0.035
DEFAULT_MAX_KEYWORD_BOOSTS: int = 3

ChunkStatus = Literal["kept", "over_topk", "filtered_below_threshold"]
LayoutType = Literal["single_column", "two_column"]
LlmMode = Literal["mock", "openai_compat"]
VerdictType = Literal["strong_match", "partial_match", "weak_match", "insufficient_evidence"]
TraceStatus = Literal["ok", "short_circuited", "repaired", "degraded", "error"]
SseEventType = Literal["step", "done", "error"]
SsePhaseType = Literal["start", "complete", "short_circuit", "repair", "done", "error"]


class ResumeChunk(BaseModel):
    """Single retrieved resume evidence segment handed over by the Spring Boot backend."""

    model_config = ConfigDict(str_strip_whitespace=True)

    chunk_id: Annotated[str, Field(min_length=1, max_length=64, description="Unique chunk identifier, e.g. chunk-1")]
    section: Annotated[str, Field(default="general", max_length=64, description="Resume section name")]
    text: Annotated[str, Field(min_length=1, description="Original resume chunk text")]
    raw_score: Annotated[
        float,
        Field(ge=0.0, le=1.0, description="Raw cosine similarity from local vector retrieval"),
    ]

    @field_validator("chunk_id", "text")
    @classmethod
    def ensure_non_blank(cls, value: str) -> str:
        if not value.strip():
            raise ValueError("value must not be blank")
        return value


class JdInput(BaseModel):
    """Job description payload aligned with Java JobDescription fields."""

    model_config = ConfigDict(str_strip_whitespace=True)

    title: Annotated[str, Field(default="", max_length=200)]
    description: Annotated[str, Field(default="")]
    requirements: Annotated[str, Field(default="")]

    @model_validator(mode="after")
    def validate_any_content(self) -> JdInput:
        if not (self.title or self.description or self.requirements):
            raise ValueError("at least one of title, description, or requirements must be non-empty")
        return self

    def as_fields(self) -> list[str]:
        return [self.title, self.description, self.requirements]


class RerankRequest(BaseModel):
    """Low-latency request contract for /v1/rerank."""

    jd: JdInput
    chunks: Annotated[list[ResumeChunk], Field(default_factory=list)]
    semantic_threshold: Annotated[float, Field(default=DEFAULT_SEMANTIC_THRESHOLD, ge=0.0, le=1.0)]
    top_k: Annotated[int, Field(default=DEFAULT_TOP_K, ge=1, le=20)]
    hybrid_enabled: bool = True
    keyword_boost: Annotated[float, Field(default=DEFAULT_KEYWORD_BOOST, ge=0.0, le=0.2)]
    max_keyword_boosts: Annotated[int, Field(default=DEFAULT_MAX_KEYWORD_BOOSTS, ge=1, le=10)]

    @field_validator("chunks")
    @classmethod
    def validate_unique_chunk_ids(cls, chunks: list[ResumeChunk]) -> list[ResumeChunk]:
        seen: set[str] = set()
        for chunk in chunks:
            if chunk.chunk_id in seen:
                raise ValueError(f"duplicate chunk_id detected: {chunk.chunk_id}")
            seen.add(chunk.chunk_id)
        return chunks


class OrchestrateRequest(RerankRequest):
    """Full LangGraph diagnosis orchestration request."""

    llm_mode: LlmMode = "mock"
    max_citation_repairs: Annotated[int, Field(default=1, ge=0, le=3)]


class RerankFeatureBreakdown(BaseModel):
    """Explainable cross-interaction feature breakdown computed by numpy + scikit-learn."""

    raw_semantic: float
    bm25f_interaction: float = 0.0
    char_ngram_alignment: float = 0.0
    skill_coverage_entropy: float = 0.0
    keyword_boost: float = 0.0
    section_bonus: float = 0.0


class RerankedChunk(BaseModel):
    """Resume chunk enriched with hybrid rerank scores and 0.72 gating outcome."""

    chunk_id: str
    section: str
    text: str
    raw_score: float
    boosted_score: float
    rerank_score: float = 0.0
    section_bonus: float = 0.0
    matched_keywords: list[str] = Field(default_factory=list)
    kept: bool
    status: ChunkStatus
    boost_would_cross: bool = False
    feature_breakdown: RerankFeatureBreakdown | None = None


class PdfLayoutRequest(BaseModel):
    """JSON + Base64 request contract for PyMuPDF + NumPy XY-Cut layout reconstruction."""

    model_config = ConfigDict(str_strip_whitespace=True)

    filename: Annotated[str, Field(default="resume.pdf", max_length=255)]
    pdf_base64: Annotated[str, Field(min_length=8, description="Base64-encoded raw PDF bytes")]
    max_pages: Annotated[int, Field(default=12, ge=1, le=50)]
    strip_header_footer: bool = True

    @field_validator("pdf_base64")
    @classmethod
    def ensure_non_blank_base64(cls, value: str) -> str:
        if not value.strip():
            raise ValueError("pdf_base64 must not be blank")
        return value


class PdfLayoutResponse(BaseModel):
    """Structured output of geometric PDF layout reconstruction."""

    reconstructed_text: str
    page_count: int
    detected_layout: LayoutType
    column_split_ratio: float | None = None
    detected_sections: list[str] = Field(default_factory=list)
    page_layouts: list[LayoutType] = Field(default_factory=list)
    elapsed_ms: float = 0.0


class SkillGapItem(BaseModel):
    """Rule-level evaluation for a single required skill or any-of skill group."""

    skill_label: str
    alternatives: list[str]
    required_mode: Literal["single", "any_of"]
    matched: bool
    matched_aliases: list[str] = Field(default_factory=list)
    evidence_chunk_ids: list[str] = Field(default_factory=list)


class HardSkillSummary(BaseModel):
    """Mirror of Java HardSkillCoverage including deterministic score cap."""

    required: list[str] = Field(default_factory=list)
    matched: list[str] = Field(default_factory=list)
    missing: list[str] = Field(default_factory=list)
    preferred: list[str] = Field(default_factory=list)
    score_cap: Annotated[float, Field(default=100.0, ge=0.0, le=100.0)]
    items: list[SkillGapItem] = Field(default_factory=list)


class RerankResponse(BaseModel):
    """Output of hybrid reranking, 0.72 gating, and hard-skill gap inspection."""

    semantic_threshold: float
    top_k: int
    short_circuited: bool
    kept_count: int
    over_topk_count: int
    filtered_count: int
    boost_would_cross_count: int
    chunks: list[RerankedChunk]
    hard_skills: HardSkillSummary


class CitationEvidence(BaseModel):
    """Model-produced citation paired with programmatic verification result."""

    chunk_id: str
    quote: str
    claim: str = ""
    verified: bool = False
    reason: str | None = None


class NodeTrace(BaseModel):
    """Structured timing and status snapshot emitted by @trace_node."""

    step_name: str
    status: TraceStatus = "ok"
    duration_ms: float
    detail: dict[str, Any] = Field(default_factory=dict)


class RedactionStats(BaseModel):
    """Summary of PII masked on outbound LLM copies (never mutating stored chunks)."""

    redacted_chunks: int = 0
    phones_masked: int = 0
    emails_masked: int = 0
    id_cards_masked: int = 0
    wechats_masked: int = 0
    github_profiles_masked: int = 0

    @property
    def total_masked(self) -> int:
        return (
            self.phones_masked
            + self.emails_masked
            + self.id_cards_masked
            + self.wechats_masked
            + self.github_profiles_masked
        )


class CitationVerificationSummary(BaseModel):
    """Audit trail of programmatic quote & chunk_id validation."""

    total_submitted: int = 0
    verified_count: int = 0
    rejected_count: int = 0
    repair_attempts: int = 0
    degraded: bool = False
    rejected_reasons: list[str] = Field(default_factory=list)


class DiagnosisReport(BaseModel):
    """Final structured diagnosis report returned by LangGraph orchestration."""

    match_score: Annotated[float, Field(ge=0.0, le=100.0)]
    verdict: VerdictType
    short_circuited: bool
    llm_calls: Annotated[int, Field(ge=0)]
    summary: str
    strengths: list[str] = Field(default_factory=list)
    gaps: list[str] = Field(default_factory=list)
    suggestions: list[str] = Field(default_factory=list)
    citations: list[CitationEvidence] = Field(default_factory=list)
    hard_skills: HardSkillSummary
    kept_chunks: list[RerankedChunk] = Field(default_factory=list)
    filtered_chunks: list[RerankedChunk] = Field(default_factory=list)
    redaction_stats: RedactionStats = Field(default_factory=RedactionStats)
    citation_verification: CitationVerificationSummary = Field(default_factory=CitationVerificationSummary)
    trace: list[NodeTrace] = Field(default_factory=list)


class SseStepEvent(BaseModel):
    """Server-Sent Event payload streamed by /v1/diagnose/stream."""

    event: SseEventType
    step: str
    phase: SsePhaseType
    duration_ms: float | None = None
    payload: dict[str, Any] = Field(default_factory=dict)


class BatchEvaluateItem(BaseModel):
    """Single resume-JD evaluation task inside a concurrent batch."""

    pair_id: Annotated[str, Field(min_length=1, max_length=64)]
    request: OrchestrateRequest


class BatchEvaluateRequest(BaseModel):
    """Batch evaluation payload with bounded asyncio concurrency."""

    items: Annotated[list[BatchEvaluateItem], Field(min_length=1, max_length=100)]
    max_concurrency: Annotated[int, Field(default=4, ge=1, le=20)]

    @field_validator("items")
    @classmethod
    def validate_unique_pair_ids(cls, items: list[BatchEvaluateItem]) -> list[BatchEvaluateItem]:
        seen: set[str] = set()
        for item in items:
            if item.pair_id in seen:
                raise ValueError(f"duplicate pair_id detected: {item.pair_id}")
            seen.add(item.pair_id)
        return items


class BatchItemResult(BaseModel):
    """Per-pair result inside a concurrent batch evaluation."""

    pair_id: str
    latency_ms: float
    first_pass_verified: bool
    report: DiagnosisReport


class BatchEvaluateResponse(BaseModel):
    """Aggregated concurrent batch evaluation summary."""

    total: int
    succeeded: int
    short_circuited_count: int
    short_circuit_rate: float
    first_pass_citation_rate: float
    mean_latency_ms: float
    p95_latency_ms: float
    results: list[BatchItemResult]
