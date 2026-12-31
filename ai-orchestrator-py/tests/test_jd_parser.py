"""Tests for HardSkillRequirements全半角/斜杠 rules & HardSkillCoverage parity."""

from __future__ import annotations

from resumelens_orchestrator.jd_parser import (
    HardSkillRequirements,
    assess_hard_skills,
    compute_score_cap,
)
from resumelens_orchestrator.schemas import JdInput, RerankedChunk


def test_halfwidth_comma_adjacent_to_chinese_splits_clauses() -> None:
    req = HardSkillRequirements.parse(["熟悉Java,有Kafka经验者优先"])

    assert req.required == (("Java",),)
    assert req.preferred == ("Kafka",)


def test_slash_without_any_one_marker_is_and_enumeration() -> None:
    # Both half-width "/" and full-width "／" list AND requirements when no any-one marker is present.
    req = HardSkillRequirements.parse(["任职要求：熟悉 MySQL/Redis／Kafka，具备高并发调优经验"])

    assert req.required == (("MySQL",), ("Redis",), ("Kafka",))
    assert req.preferred == ()


def test_slash_with_any_one_marker_becomes_or_group() -> None:
    req_cn = HardSkillRequirements.parse(["任职要求：熟悉 Java/Go 任选其一，熟练掌握 MySQL/Redis"])
    assert req_cn.required == (("Java", "Go"), ("MySQL",), ("Redis",))

    req_fullwidth = HardSkillRequirements.parse(["要求：至少掌握一种 Python／Go 语言，熟悉 FastAPI"])
    assert req_fullwidth.required == (("Python", "Go"), ("FastAPI",))

    req_two_choose_one = HardSkillRequirements.parse(["Spring Boot/FastAPI 二选一，熟悉 Docker"])
    assert req_two_choose_one.required == (("Spring Boot", "FastAPI"), ("Docker",))


def test_preferred_section_heading_and_section_reset() -> None:
    jd_text = """
    加分项：
    了解 Kubernetes、Elasticsearch
    任职要求：
    熟练掌握 Python 与 FastAPI
    """
    req = HardSkillRequirements.parse([jd_text])

    assert req.required == (("Python",), ("FastAPI",))
    assert req.preferred == ("Kubernetes", "Elasticsearch")


def test_ascii_boundaries_prevent_java_matching_javascript() -> None:
    jd = JdInput(
        title="Java 后端工程师",
        requirements="必须熟悉 Java 与 Spring Boot",
    )
    js_only_chunk = RerankedChunk(
        chunk_id="chunk-js",
        section="skills",
        text="精通 JavaScript、TypeScript 与 React 前端架构开发",
        raw_score=0.80,
        boosted_score=0.80,
        kept=True,
        status="kept",
    )

    summary = assess_hard_skills(jd, [js_only_chunk])
    assert summary.required == ["Java", "Spring Boot"]
    assert summary.matched == []
    assert summary.missing == ["Java", "Spring Boot"]
    assert summary.score_cap == 50.0


def test_any_of_group_satisfied_by_single_member_and_score_cap_matches_java() -> None:
    jd = JdInput(
        title="AI 应用研发工程师",
        requirements="熟悉 Java/Go 任选其一；熟悉 Python/FastAPI/LangGraph；有 RAG 经验优先",
    )
    kept_chunks = [
        RerankedChunk(
            chunk_id="chunk-1",
            section="projects",
            text="使用 Java 与 Spring Boot 搭建主后端，同时使用 Python 与 FastAPI 实现 AI 推理网关",
            raw_score=0.86,
            boosted_score=0.91,
            kept=True,
            status="kept",
        )
    ]

    summary = assess_hard_skills(jd, kept_chunks)
    assert summary.required == ["Java / Go（任选其一）", "Python", "FastAPI", "LangGraph"]
    assert summary.matched == ["Java / Go（任选其一）", "Python", "FastAPI"]
    assert summary.missing == ["LangGraph"]
    assert summary.preferred == ["RAG"]
    # 3 / 4 matched => 50 + 50 * 0.75 = 87.5
    assert summary.score_cap == 87.5
    assert compute_score_cap(3, 1) == 66.67
    assert compute_score_cap(0, 0) == 100.0
