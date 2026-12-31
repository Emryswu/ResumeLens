"""Tests for PyMuPDF + NumPy XY-Cut two-column PDF layout reconstruction."""

from __future__ import annotations

import base64

import pymupdf
import httpx
import pytest

from resumelens_orchestrator.app import create_app
from resumelens_orchestrator.pdf_layout import parse_pdf_layout


def _build_two_column_resume_pdf() -> bytes:
    """Render a realistic mixed Chinese/English two-column resume PDF in memory.

    Left sidebar (x=36..195) and right main pane (x=235..560) intentionally occupy
    the EXACT SAME Y-coordinates so naive stream parsers (like Apache Tika) would
    interleave left & right lines horizontally.
    """
    doc = pymupdf.open()
    page = doc.new_page(width=595, height=842)  # A4 portrait

    # Top full-width banner spanning across the column split (x=36..550)
    page.insert_text(
        (40, 56),
        "Arthur Wu  |  Java + Python AI 应用研发工程师  |  意向城市：上海 / 杭州",
        fontsize=14,
        fontname="china-s",
    )
    page.insert_text(
        (40, 78),
        "全栈简历解析与 RAG 检索增强生成系统核心开发者，专注高可用后端与 AI 工作流编排",
        fontsize=10,
        fontname="china-s",
    )

    # Left narrow column (x=36..205): Skills & Education (fontsize=8.5 fits comfortably inside x<=205)
    left_lines = [
        (130, "专业技能"),
        (152, "Java 21 / Spring"),
        (172, "Python / FastAPI"),
        (192, "LangGraph / RAG"),
        (212, "MySQL / Redis"),
        (252, "教育背景"),
        (274, "软件工程 本科"),
        (294, "GPA 3.85 奖学金"),
        (314, "CET-6 开源贡献"),
    ]
    for y, text in left_lines:
        page.insert_text((36, y), text, fontsize=8.5, fontname="china-s")

    # Right wide column (x=245..565): Projects & Experience at the SAME Y rows!
    right_lines = [
        (130, "项目经历"),
        (152, "ResumeLens 智能简历匹配平台"),
        (172, "主导 ONNX 向量检索与 0.72 门控"),
        (192, "基于 FastAPI 与 LangGraph 自愈"),
        (212, "PyMuPDF 投影解决双栏串行顽疾"),
        (252, "实习经历"),
        (274, "某科技公司 后端 AI 研发实习生"),
        (294, "高并发接口 P99 420ms 降至 85ms"),
        (314, "自动化评测支撑 200+ 样本回归"),
    ]
    for y, text in right_lines:
        page.insert_text((245, y), text, fontsize=8.5, fontname="china-s")

    # Footer page number noise
    page.insert_text((280, 828), "1 / 1", fontsize=9, fontname="helv")

    pdf_bytes = doc.tobytes()
    doc.close()
    return pdf_bytes


def _build_single_column_resume_pdf() -> bytes:
    """Render a standard single-column full-width resume PDF in memory."""
    doc = pymupdf.open()
    page = doc.new_page(width=595, height=842)
    lines = [
        (60, "Arthur Wu - Java / Python Backend Engineer"),
        (95, "专业技能"),
        (118, "熟练掌握 Java 21、Spring Boot、MySQL、Redis、Python FastAPI、LangGraph 与 RAG 检索系统。"),
        (155, "项目经历"),
        (178, "主导 ResumeLens 简历匹配平台研发，结合本地 ONNX 向量检索与混合精排提升准确率。"),
        (202, "落地全链路 PII 外发脱敏与程序化引用校验机制，杜绝大模型无中生有幻觉问题。"),
    ]
    for y, text in lines:
        page.insert_text((42, y), text, fontsize=11, fontname="china-s")
    pdf_bytes = doc.tobytes()
    doc.close()
    return pdf_bytes


def test_two_column_pdf_reconstructs_clean_reading_order_without_interleaving() -> None:
    pdf_bytes = _build_two_column_resume_pdf()
    result = parse_pdf_layout(pdf_bytes)

    assert result.page_count == 1
    assert result.detected_layout == "two_column"
    assert result.column_split_ratio is not None
    assert 0.30 <= result.column_split_ratio <= 0.48
    assert "专业技能" in result.detected_sections
    assert "教育背景" in result.detected_sections
    assert "项目经历" in result.detected_sections
    assert "实习经历" in result.detected_sections

    text = result.reconstructed_text
    # Page number noise in bottom margin is stripped.
    assert "1 / 1" not in text

    # Reading order invariant: top banner -> ENTIRE left column -> ENTIRE right column.
    idx_banner = text.index("Arthur Wu")
    idx_left_first = text.index("Java 21 / Spring")
    idx_left_last = text.index("CET-6 开源贡献")
    idx_right_first = text.index("ResumeLens 智能简历匹配")
    idx_right_last = text.index("200+ 样本回归")

    assert idx_banner < idx_left_first < idx_left_last < idx_right_first < idx_right_last

    # Strict non-interleaving invariant: no single line may mix left-column and right-column text!
    for line in text.splitlines():
        has_left = any(token in line for token in ("Java 21 / Spring", "GPA 3.85", "CET-6 开源贡献"))
        has_right = any(token in line for token in ("ResumeLens 智能简历匹配", "P99 420ms", "200+ 样本回归"))
        assert not (has_left and has_right), f"left and right columns interleaved in line: {line!r}"


def test_single_column_pdf_stays_single_column() -> None:
    pdf_bytes = _build_single_column_resume_pdf()
    result = parse_pdf_layout(pdf_bytes)

    assert result.page_count == 1
    assert result.detected_layout == "single_column"
    assert result.column_split_ratio is None
    assert "专业技能" in result.detected_sections
    assert "项目经历" in result.detected_sections
    assert result.reconstructed_text.index("专业技能") < result.reconstructed_text.index("项目经历")


@pytest.mark.asyncio
async def test_pdf_layout_endpoint_accepts_base64_json_and_raw_binary_and_rejects_bad_magic() -> None:
    pdf_bytes = _build_two_column_resume_pdf()
    app = create_app()
    transport = httpx.ASGITransport(app=app)

    async with httpx.AsyncClient(transport=transport, base_url="http://testserver") as client:
        # 1. JSON + base64 contract (used by Java HttpClient)
        resp_json = await client.post(
            "/v1/parse/pdf-layout",
            json={
                "filename": "two-column.pdf",
                "pdf_base64": base64.b64encode(pdf_bytes).decode("ascii"),
            },
        )
        assert resp_json.status_code == 200
        body = resp_json.json()
        assert body["detected_layout"] == "two_column"
        assert body["page_count"] == 1
        assert body["reconstructed_text"].index("CET-6 开源贡献") < body["reconstructed_text"].index("项目经历")

        # 2. Direct application/pdf binary stream
        resp_bin = await client.post(
            "/v1/parse/pdf-layout",
            content=pdf_bytes,
            headers={"Content-Type": "application/pdf"},
        )
        assert resp_bin.status_code == 200
        assert resp_bin.json()["detected_layout"] == "two_column"

        # 3. Invalid non-PDF payload returns safe 400 error without leaking details
        resp_bad = await client.post(
            "/v1/parse/pdf-layout",
            json={
                "filename": "fake.pdf",
                "pdf_base64": base64.b64encode(b"NOT_A_PDF_FILE_CONTENT").decode("ascii"),
            },
        )
        assert resp_bad.status_code == 400
        assert resp_bad.json()["error_code"] == "INVALID_PDF_MAGIC"
