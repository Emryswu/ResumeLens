"""JD hard-skill parser and coverage evaluator aligned with Java HardSkillRequirements & HardSkillCoverage."""

from __future__ import annotations

from collections.abc import Mapping, Sequence
from dataclasses import dataclass
from decimal import Decimal, ROUND_HALF_UP
from functools import lru_cache
import re

from resumelens_orchestrator.schemas import HardSkillSummary, JdInput, RerankedChunk, SkillGapItem

# Deterministic insertion order mirrors Java ResumeRagService#hardSkillAliases (never randomized),
# extended with Python/AI ecosystem skills for dual-stack job descriptions.
HARD_SKILL_ALIASES: dict[str, tuple[str, ...]] = {
    "Java": ("java",),
    "Spring Boot": ("spring boot", "springboot"),
    "Spring Cloud": ("spring cloud", "springcloud"),
    "MySQL": ("mysql",),
    "PostgreSQL": ("postgresql", "postgres"),
    "Redis": ("redis",),
    "Kafka": ("kafka",),
    "RabbitMQ": ("rabbitmq", "rabbit mq"),
    "Docker": ("docker",),
    "Kubernetes": ("kubernetes", "k8s"),
    "Python": ("python",),
    "Go": ("golang", "go"),
    "FastAPI": ("fastapi",),
    "Pydantic": ("pydantic",),
    "LangGraph": ("langgraph",),
    "LangChain": ("langchain",),
    "PyTorch": ("pytorch",),
    "JavaScript": ("javascript", "js"),
    "TypeScript": ("typescript", "ts"),
    "Vue": ("vue", "vue.js", "vue3"),
    "React": ("react", "react.js", "reactjs"),
    "Linux": ("linux",),
    "Git": ("git",),
    "Elasticsearch": ("elasticsearch", "elastic search", "es"),
    "RAG": ("rag", "retrieval augmented generation", "检索增强生成"),
    "LLM": ("llm", "大语言模型", "大模型"),
}

_PREFERRED_RE = re.compile(
    r"优先|加分|优选|更佳|更好|\b(?:nice\s+to\s+have|preferred|a\s+plus|bonus|optional)\b",
    re.IGNORECASE,
)
_REQUIRED_RE = re.compile(
    r"必须|必需|必备|要求|需要|熟悉|熟练|精通|掌握|了解|\b(?:required|must|proficient)\b",
    re.IGNORECASE,
)
_ANY_ONE_RE = re.compile(
    r"任意|任一|任选|其一|至少(?:掌握|熟悉|精通|了解|具备)?一(?:种|项|门|个)|[二三四]选一|\b(?:one|any)\s+of\b",
    re.IGNORECASE,
)
# A slash alone lists AND skills in Chinese JDs ("熟悉 MySQL/Redis/Kafka");
# only when paired with _ANY_ONE_RE does _ENUMERATION_RE turn "/" or "／" into an OR group.
_OR_RE = re.compile(r"\s*(?:语言)?\s*(?:或(?:者|是)?|or)\s*", re.IGNORECASE)
_ENUMERATION_RE = re.compile(r"\s*(?:[,、/／]|和|与|及|或(?:者|是)?|and|or)\s*", re.IGNORECASE)

# Half-width comma touching CJK Han characters splits clauses, e.g. "熟悉Java,有Kafka经验者优先".
_CLAUSE_SEPARATOR_RE = re.compile(
    r"[，;；。!?！？]+|\.(?=\s|$)|(?<=required),|(?<=preferred),|,(?=\s*(?:must\b|required\b))"
    r"|(?<=[\u4e00-\u9fff])\s{0,3},|,(?=\s*[\u4e00-\u9fff])",
    re.IGNORECASE,
)
_PREFERRED_HEADING_RE = re.compile(
    r"^\s*(?:加分项|优先技能|优先条件|优先项|nice\s+to\s+have|bonus|preferred(?:\s+skills)?)(?:\s*[:：]|\s*$)",
    re.IGNORECASE,
)
_SECTION_HEADING_RE = re.compile(
    r"^\s*(?:任职要求|任职资格|岗位要求|职位要求|必备技能|必须|岗位职责|工作职责|职位描述|岗位描述|工作内容"
    r"|requirements|required(?:\s+skills)?|qualifications|responsibilities|job\s+description)(?:\s*[:：]|\s*$)",
    re.IGNORECASE,
)


@dataclass(frozen=True)
class _Mention:
    skill: str
    alias: str
    start: int
    end: int


@dataclass(frozen=True)
class HardSkillRequirements:
    """Parsed required skill groups (single skill or any-of alternatives) and preferred skills."""

    required: tuple[tuple[str, ...], ...]
    preferred: tuple[str, ...]

    @classmethod
    def parse(
        cls,
        fields: Sequence[str],
        aliases: Mapping[str, Sequence[str]] = HARD_SKILL_ALIASES,
    ) -> HardSkillRequirements:
        mandatory: dict[str, None] = {}
        implicit: dict[str, None] = {}
        preferred: dict[str, None] = {}
        alternatives: dict[tuple[str, ...], None] = {}

        for field in fields:
            if not field:
                continue
            preferred_section = False
            for line in field.splitlines():
                if _PREFERRED_HEADING_RE.search(line):
                    preferred_section = True
                if _SECTION_HEADING_RE.search(line):
                    preferred_section = False

                for clause in _CLAUSE_SEPARATOR_RE.split(line):
                    mentions = _extract_mentions(clause, aliases)
                    if not mentions:
                        continue
                    if preferred_section or _PREFERRED_RE.search(clause):
                        for mention in mentions:
                            preferred[mention.skill] = None
                        continue

                    connector = _ENUMERATION_RE if _ANY_ONE_RE.search(clause) else _OR_RE
                    start = 0
                    while start < len(mentions):
                        end = start + 1
                        while end < len(mentions) and connector.fullmatch(
                            clause[mentions[end - 1].end : mentions[end].start]
                        ):
                            end += 1
                        group_skills = [m.skill for m in mentions[start:end]]
                        unique_group = _dictionary_order(group_skills, aliases)
                        if len(unique_group) > 1:
                            alternatives[tuple(unique_group)] = None
                        elif _REQUIRED_RE.search(clause):
                            mandatory[unique_group[0]] = None
                        else:
                            implicit[unique_group[0]] = None
                        start = end

        alternative_members = {skill for group in alternatives for skill in group}
        for skill in list(implicit):
            if skill in preferred or skill in alternative_members:
                implicit.pop(skill, None)
        for skill in implicit:
            mandatory[skill] = None
        for skill in list(preferred):
            if skill in mandatory:
                preferred.pop(skill, None)

        required_groups: list[tuple[str, ...]] = []
        for skill in aliases:
            if skill in mandatory:
                required_groups.append((skill,))
            for group in alternatives:
                if group[0] == skill:
                    required_groups.append(group)

        return cls(
            required=tuple(required_groups),
            preferred=tuple(_dictionary_order(preferred.keys(), aliases)),
        )

    @staticmethod
    def label(group: Sequence[str]) -> str:
        if len(group) == 1:
            return group[0]
        return " / ".join(group) + "（任选其一）"


@lru_cache(maxsize=256)
def alias_pattern(alias: str) -> re.Pattern[str]:
    """Compile ASCII-boundary-aware skill alias pattern (prevents Java matching JavaScript)."""
    normalized = alias.lower()
    escaped = re.escape(normalized)
    if normalized.isascii():
        regex = rf"(?<![A-Za-z0-9]){escaped}(?![A-Za-z0-9])"
    else:
        regex = escaped
    return re.compile(regex, re.IGNORECASE)


def find_matching_aliases(text: str, aliases: Sequence[str]) -> list[str]:
    """Return every canonical alias matched in text."""
    hits: list[str] = []
    for alias in aliases:
        if alias_pattern(alias).search(text):
            hits.append(alias)
    return hits


def compute_score_cap(required_count: int, matched_count: int) -> float:
    """Exact mirror of Java HardSkillCoverage#scoreCap: 50 + 50 * coverage, HALF_UP to 2 decimals."""
    if required_count <= 0:
        return 100.0
    coverage = Decimal(matched_count) / Decimal(required_count)
    capped = (Decimal("50") + Decimal("50") * coverage).quantize(Decimal("0.01"), rounding=ROUND_HALF_UP)
    return float(capped)


def assess_hard_skills(
    jd: JdInput,
    kept_chunks: Sequence[RerankedChunk],
    aliases: Mapping[str, Sequence[str]] = HARD_SKILL_ALIASES,
) -> HardSkillSummary:
    """Evaluate JD hard skills against kept resume chunks only."""
    requirements = HardSkillRequirements.parse(jd.as_fields(), aliases)
    active_chunks = [chunk for chunk in kept_chunks if chunk.kept and chunk.text.strip()]

    required_labels: list[str] = []
    matched_labels: list[str] = []
    missing_labels: list[str] = []
    items: list[SkillGapItem] = []

    for group in requirements.required:
        label = HardSkillRequirements.label(group)
        required_labels.append(label)

        matched_aliases_seen: dict[str, None] = {}
        evidence_chunk_ids: list[str] = []
        for chunk in active_chunks:
            chunk_hit = False
            for skill in group:
                skill_hits = find_matching_aliases(chunk.text, aliases.get(skill, ()))
                if skill_hits:
                    chunk_hit = True
                    for hit in skill_hits:
                        matched_aliases_seen[hit] = None
            if chunk_hit:
                evidence_chunk_ids.append(chunk.chunk_id)

        is_matched = len(evidence_chunk_ids) > 0
        if is_matched:
            matched_labels.append(label)
        else:
            missing_labels.append(label)

        items.append(
            SkillGapItem(
                skill_label=label,
                alternatives=list(group),
                required_mode="any_of" if len(group) > 1 else "single",
                matched=is_matched,
                matched_aliases=list(matched_aliases_seen.keys()),
                evidence_chunk_ids=evidence_chunk_ids,
            )
        )

    score_cap = compute_score_cap(len(required_labels), len(matched_labels))
    return HardSkillSummary(
        required=required_labels,
        matched=matched_labels,
        missing=missing_labels,
        preferred=list(requirements.preferred),
        score_cap=score_cap,
        items=items,
    )


def _extract_mentions(text: str, aliases: Mapping[str, Sequence[str]]) -> list[_Mention]:
    raw_mentions: list[_Mention] = []
    for canonical, names in aliases.items():
        for alias in names:
            for match in alias_pattern(alias).finditer(text):
                raw_mentions.append(_Mention(skill=canonical, alias=alias, start=match.start(), end=match.end()))

    # Keep the longest mention when aliases overlap (e.g. "vue.js" beats "vue").
    raw_mentions.sort(key=lambda item: (item.start, -item.end))
    deduped: list[_Mention] = []
    for mention in raw_mentions:
        if not deduped or mention.start >= deduped[-1].end:
            deduped.append(mention)
    return deduped


def _dictionary_order(skills: Sequence[str] | set[str] | Mapping[str, None] | object, aliases: Mapping[str, Sequence[str]]) -> list[str]:
    skill_set = set(skills)  # type: ignore[arg-type]
    return [canonical for canonical in aliases if canonical in skill_set]
