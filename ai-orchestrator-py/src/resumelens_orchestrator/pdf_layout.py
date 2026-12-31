"""Geometric PDF layout reconstruction powered by PyMuPDF (fitz) + NumPy XY-Cut projection.

Solves a classic Java Apache Tika failure mode: two-column resumes (narrow left sidebar for
skills/education + wide right pane for projects/experience) get merged horizontally line-by-line
by stream-based parsers. This module extracts exact span bounding boxes, detects vertical
column gutters via NumPy X-axis projection histograms, and reconstructs natural reading order:
    top full-width banner -> left column (top-to-bottom) -> right column (top-to-bottom) -> footer.
"""

from __future__ import annotations

import asyncio
import base64
import binascii
from dataclasses import dataclass
import re
import time

import pymupdf  # PyMuPDF (fitz)
import numpy as np

from resumelens_orchestrator.schemas import LayoutType, PdfLayoutResponse
from resumelens_orchestrator.security import OrchestratorError, log_safe_boundary

_PDF_MAGIC = b"%PDF-"
_MAX_PDF_BYTES = 20 * 1024 * 1024  # 20 MB, aligned with Spring multipart limit
_HISTOGRAM_BINS = 200

_PAGE_NUMBER_RE = re.compile(
    r"^(?:第\s*\d+\s*页(?:\s*/\s*共\s*\d+\s*页)?|page\s*\d+(?:\s*(?:of|/)\s*\d+)?|\d+\s*/\s*\d+|-\s*\d+\s*-)$",
    re.IGNORECASE,
)

_SECTION_PATTERNS: tuple[tuple[str, re.Pattern[str]], ...] = (
    ("个人信息", re.compile(r"^(?:个人信息|基本信息|联系方式|personal\s+info|contact)$", re.IGNORECASE)),
    ("个人总结", re.compile(r"^(?:个人总结|个人优势|自我评价|求职意向|职业目标|summary|profile|objective)$", re.IGNORECASE)),
    ("教育背景", re.compile(r"^(?:教育背景|教育经历|学历背景|education)$", re.IGNORECASE)),
    ("专业技能", re.compile(r"^(?:专业技能|技术栈|核心技能|技能清单|技能特长|技能|skills|technical\s+skills)$", re.IGNORECASE)),
    ("工作经历", re.compile(r"^(?:工作经历|工作经验|职业经历|work\s+experience|experience)$", re.IGNORECASE)),
    ("实习经历", re.compile(r"^(?:实习经历|实习经验|internship|internships)$", re.IGNORECASE)),
    ("项目经历", re.compile(r"^(?:项目经历|项目经验|核心项目|代表项目|projects|project\s+experience)$", re.IGNORECASE)),
    ("获奖与证书", re.compile(r"^(?:获奖情况|荣誉奖项|资格证书|证书|awards|honors|certifications)$", re.IGNORECASE)),
    ("开源与论文", re.compile(r"^(?:开源贡献|论文发表|开源项目|publications|open\s+source)$", re.IGNORECASE)),
)


@dataclass(frozen=True)
class _TextSegment:
    x0: float
    y0: float
    x1: float
    y1: float
    text: str

    @property
    def width(self) -> float:
        return max(0.0, self.x1 - self.x0)

    @property
    def height(self) -> float:
        return max(1.0, self.y1 - self.y0)

    @property
    def center_x(self) -> float:
        return (self.x0 + self.x1) / 2.0

    @property
    def center_y(self) -> float:
        return (self.y0 + self.y1) / 2.0


def decode_pdf_base64(pdf_base64: str) -> bytes:
    """Decode base64 PDF payload and enforce size & %PDF- magic checks."""
    cleaned = "".join(pdf_base64.split())
    try:
        raw = base64.b64decode(cleaned, validate=True)
    except (binascii.Error, ValueError) as exc:
        raise OrchestratorError("INVALID_PDF_BASE64", "pdf_base64 is not valid base64") from exc
    _validate_pdf_bytes(raw)
    return raw


def _validate_pdf_bytes(pdf_bytes: bytes) -> None:
    if not pdf_bytes:
        raise OrchestratorError("EMPTY_PDF", "pdf payload is empty")
    if len(pdf_bytes) > _MAX_PDF_BYTES:
        raise OrchestratorError("PDF_TOO_LARGE", "pdf payload exceeds 20MB limit")
    if not pdf_bytes.startswith(_PDF_MAGIC):
        raise OrchestratorError("INVALID_PDF_MAGIC", "payload does not start with %PDF- header")


def _extract_page_segments(page: pymupdf.Page, *, strip_header_footer: bool) -> list[_TextSegment]:
    """Extract horizontal text segments at span/line level, splitting wide horizontal gaps."""
    page_width = float(page.rect.width)
    page_height = float(page.rect.height)
    if page_width <= 0 or page_height <= 0:
        return []

    raw_dict = page.get_text("dict", flags=pymupdf.TEXTFLAGS_TEXT)
    segments: list[_TextSegment] = []

    for block in raw_dict.get("blocks", []):
        if block.get("type") != 0:
            continue
        for line in block.get("lines", []):
            spans = [
                span
                for span in line.get("spans", [])
                if isinstance(span.get("text"), str) and span["text"].strip()
            ]
            if not spans:
                continue
            spans.sort(key=lambda sp: sp["bbox"][0])

            # Group adjacent spans into a single segment; split whenever a large horizontal gutter appears.
            current_spans = [spans[0]]
            for span in spans[1:]:
                prev = current_spans[-1]
                prev_bbox = prev["bbox"]
                curr_bbox = span["bbox"]
                line_height = max(prev_bbox[3] - prev_bbox[1], curr_bbox[3] - curr_bbox[1], 8.0)
                gap = curr_bbox[0] - prev_bbox[2]
                gutter_threshold = max(page_width * 0.042, line_height * 2.1)
                if gap > gutter_threshold:
                    seg = _merge_spans(current_spans)
                    if seg is not None:
                        segments.append(seg)
                    current_spans = [span]
                else:
                    current_spans.append(span)

            seg = _merge_spans(current_spans)
            if seg is not None:
                segments.append(seg)

    if strip_header_footer:
        segments = [
            seg
            for seg in segments
            if not _is_header_or_footer_noise(seg, page_height=page_height)
        ]

    return segments


def _merge_spans(spans: list[dict[str, object]]) -> _TextSegment | None:
    parts: list[str] = []
    x0 = float("inf")
    y0 = float("inf")
    x1 = float("-inf")
    y1 = float("-inf")
    prev_x1: float | None = None

    for span in spans:
        text = str(span.get("text", "")).strip()
        if not text:
            continue
        bbox = span["bbox"]
        assert isinstance(bbox, (list, tuple))
        sx0, sy0, sx1, sy1 = float(bbox[0]), float(bbox[1]), float(bbox[2]), float(bbox[3])
        if prev_x1 is not None and (sx0 - prev_x1) > 2.0 and parts:
            parts.append(" ")
        parts.append(text)
        x0 = min(x0, sx0)
        y0 = min(y0, sy0)
        x1 = max(x1, sx1)
        y1 = max(y1, sy1)
        prev_x1 = sx1

    merged = "".join(parts).strip()
    if not merged:
        return None
    return _TextSegment(x0=x0, y0=y0, x1=x1, y1=y1, text=merged)


def _is_header_or_footer_noise(seg: _TextSegment, *, page_height: float) -> bool:
    in_extreme_margin = (seg.y1 <= page_height * 0.045) or (seg.y0 >= page_height * 0.955)
    if not in_extreme_margin:
        return False
    return bool(_PAGE_NUMBER_RE.match(seg.text.strip()))


def _detect_column_split(
    segments: list[_TextSegment],
    *,
    page_width: float,
    page_height: float,
) -> float | None:
    """Detect a two-column vertical gutter via NumPy horizontal X-axis projection histogram."""
    if len(segments) < 4 or page_width <= 0:
        return None

    # Ignore wide top banner lines and full-width spanning lines when projecting column density.
    body_candidates: list[_TextSegment] = []
    for seg in segments:
        width_ratio = seg.width / page_width
        is_top_banner = (
            seg.y0 < page_height * 0.24
            and width_ratio >= 0.50
            and seg.x0 < page_width * 0.35
            and seg.x1 > page_width * 0.65
        )
        if is_top_banner or width_ratio > 0.65:
            continue
        body_candidates.append(seg)

    if len(body_candidates) < 4:
        return None

    hist = np.zeros(_HISTOGRAM_BINS, dtype=np.float64)
    for seg in body_candidates:
        b0 = int(np.clip(np.floor((seg.x0 / page_width) * _HISTOGRAM_BINS), 0, _HISTOGRAM_BINS - 1))
        b1 = int(np.clip(np.ceil((seg.x1 / page_width) * _HISTOGRAM_BINS), b0 + 1, _HISTOGRAM_BINS))
        hist[b0:b1] += seg.height

    peak = float(hist.max())
    if peak <= 0.0:
        return None

    search_lo = int(_HISTOGRAM_BINS * 0.22)
    search_hi = int(_HISTOGRAM_BINS * 0.78)
    min_valley_bins = max(3, int(_HISTOGRAM_BINS * 0.015))

    def find_valleys(threshold: float) -> list[tuple[int, int]]:
        valleys: list[tuple[int, int]] = []
        in_valley = False
        start = search_lo
        for idx in range(search_lo, search_hi):
            if hist[idx] <= threshold:
                if not in_valley:
                    in_valley = True
                    start = idx
            else:
                if in_valley:
                    if idx - start >= min_valley_bins:
                        valleys.append((start, idx))
                    in_valley = False
        if in_valley and (search_hi - start >= min_valley_bins):
            valleys.append((start, search_hi))
        return valleys

    # Prefer strictly empty white-space gutters first; fall back to near-zero density valleys.
    valleys = find_valleys(0.0) or find_valleys(peak * 0.08)
    if not valleys:
        return None

    best_split_x: float | None = None
    best_score = -1.0
    tol = page_width * 0.015

    for start_bin, end_bin in valleys:
        left_mass = float(hist[:start_bin].sum())
        right_mass = float(hist[end_bin:].sum())
        if left_mass <= 0.0 or right_mass <= 0.0:
            continue

        mid_bin = (start_bin + end_bin) / 2.0
        candidate_x = (mid_bin / _HISTOGRAM_BINS) * page_width

        left_segs = [s for s in body_candidates if s.center_x < candidate_x and s.x1 <= candidate_x + tol]
        right_segs = [s for s in body_candidates if s.center_x > candidate_x and s.x0 >= candidate_x - tol]
        if len(left_segs) < 2 or len(right_segs) < 2:
            continue

        left_chars = sum(len(s.text.replace(" ", "")) for s in left_segs)
        right_chars = sum(len(s.text.replace(" ", "")) for s in right_segs)
        if left_chars < 8 or right_chars < 8:
            continue

        # Confirm vertical Y-overlap so two-column layouts are never confused with indented single-column lists.
        left_y0 = min(s.y0 for s in left_segs)
        left_y1 = max(s.y1 for s in left_segs)
        right_y0 = min(s.y0 for s in right_segs)
        right_y1 = max(s.y1 for s in right_segs)
        overlap_y = min(left_y1, right_y1) - max(left_y0, right_y0)
        min_col_height = max(1.0, min(left_y1 - left_y0, right_y1 - right_y0))
        overlap_ratio = overlap_y / min_col_height
        if overlap_y <= 0.0 or overlap_ratio < 0.20:
            continue

        valley_width_ratio = (end_bin - start_bin) / _HISTOGRAM_BINS
        valley_density = float(hist[start_bin:end_bin].mean()) / peak
        balance = min(left_mass, right_mass) / max(left_mass, right_mass)
        score = valley_width_ratio * 2.5 + overlap_ratio * 1.5 + balance * 0.8 - valley_density * 3.0
        if score > best_score:
            best_score = score
            best_split_x = candidate_x

    return best_split_x


def _assemble_column_text(segments: list[_TextSegment]) -> str:
    """Sort segments top-to-bottom, merge same-row fragments, and preserve paragraph breaks."""
    if not segments:
        return ""

    heights = np.array([seg.height for seg in segments], dtype=np.float64)
    median_height = float(np.median(heights)) if heights.size > 0 else 12.0
    row_tolerance = max(3.0, median_height * 0.55)
    paragraph_gap = max(6.0, median_height * 1.15)

    ordered = sorted(segments, key=lambda s: (round(s.y0, 1), round(s.x0, 1)))
    rows: list[list[_TextSegment]] = []
    for seg in ordered:
        if not rows:
            rows.append([seg])
            continue
        prev_row = rows[-1]
        prev_cy = sum(item.center_y for item in prev_row) / len(prev_row)
        if abs(seg.center_y - prev_cy) <= row_tolerance:
            prev_row.append(seg)
        else:
            rows.append([seg])

    lines: list[str] = []
    prev_y1: float | None = None
    for row in rows:
        row.sort(key=lambda s: s.x0)
        row_y0 = min(s.y0 for s in row)
        row_y1 = max(s.y1 for s in row)
        line_text = " ".join(s.text for s in row if s.text).strip()
        if not line_text:
            continue
        if prev_y1 is not None and (row_y0 - prev_y1) > paragraph_gap:
            lines.append("")
        lines.append(line_text)
        prev_y1 = row_y1

    return "\n".join(lines).strip()


def _reconstruct_page(page: pymupdf.Page, *, strip_header_footer: bool) -> tuple[str, LayoutType, float | None]:
    segments = _extract_page_segments(page, strip_header_footer=strip_header_footer)
    if not segments:
        return "", "single_column", None

    page_width = float(page.rect.width)
    page_height = float(page.rect.height)
    split_x = _detect_column_split(segments, page_width=page_width, page_height=page_height)

    if split_x is None:
        return _assemble_column_text(segments), "single_column", None

    tol = page_width * 0.015
    left_col: list[_TextSegment] = []
    right_col: list[_TextSegment] = []
    spanning: list[_TextSegment] = []

    for seg in segments:
        crosses_split = (seg.x0 < split_x - tol) and (seg.x1 > split_x + tol)
        if crosses_split:
            spanning.append(seg)
        elif seg.center_x <= split_x:
            left_col.append(seg)
        else:
            right_col.append(seg)

    col_y0 = min((s.y0 for s in left_col + right_col), default=0.0)
    col_y1 = max((s.y1 for s in left_col + right_col), default=page_height)

    top_banner: list[_TextSegment] = []
    bottom_banner: list[_TextSegment] = []
    for seg in spanning:
        if seg.y0 <= col_y0 + 4.0:
            top_banner.append(seg)
        elif seg.y0 >= col_y1 - 4.0:
            bottom_banner.append(seg)
        else:
            # Mid-page spanning line defaults into top banner if near top, else right column.
            if seg.y0 < page_height * 0.25:
                top_banner.append(seg)
            else:
                right_col.append(seg)

    # Also pull narrow centered header lines that sit strictly above the two-column region.
    if top_banner:
        banner_bottom = max(s.y1 for s in top_banner)
        remaining_left: list[_TextSegment] = []
        remaining_right: list[_TextSegment] = []
        for seg in left_col:
            if seg.y1 <= banner_bottom + 2.0:
                top_banner.append(seg)
            else:
                remaining_left.append(seg)
        for seg in right_col:
            if seg.y1 <= banner_bottom + 2.0:
                top_banner.append(seg)
            else:
                remaining_right.append(seg)
        left_col = remaining_left
        right_col = remaining_right

    parts = [
        _assemble_column_text(top_banner),
        _assemble_column_text(left_col),
        _assemble_column_text(right_col),
        _assemble_column_text(bottom_banner),
    ]
    page_text = "\n\n".join(part for part in parts if part)
    return page_text, "two_column", round(split_x / page_width, 4)


def detect_sections(text: str) -> list[str]:
    """Identify ordered resume section headings from reconstructed reading-order text."""
    found: list[str] = []
    seen: set[str] = set()
    for raw_line in text.splitlines():
        candidate = raw_line.strip().strip("#*-•·:：|｜[]【】()（）").strip()
        if not candidate or len(candidate) > 32:
            continue
        for label, pattern in _SECTION_PATTERNS:
            if pattern.match(candidate) and label not in seen:
                seen.add(label)
                found.append(label)
                break
    return found


@log_safe_boundary
def parse_pdf_layout(
    pdf_bytes: bytes,
    *,
    max_pages: int = 12,
    strip_header_footer: bool = True,
) -> PdfLayoutResponse:
    """Reconstruct natural reading-order text from single- or two-column PDF bytes."""
    started = time.perf_counter()
    _validate_pdf_bytes(pdf_bytes)

    try:
        doc = pymupdf.open(stream=pdf_bytes, filetype="pdf")
    except Exception as exc:
        raise OrchestratorError("PDF_OPEN_FAILED", "failed to open pdf stream") from exc

    try:
        total_pages = len(doc)
        if total_pages == 0:
            raise OrchestratorError("EMPTY_PDF_PAGES", "pdf contains no pages")

        pages_to_read = min(total_pages, max(1, max_pages))
        page_texts: list[str] = []
        page_layouts: list[LayoutType] = []
        split_ratios: list[float] = []

        for page_index in range(pages_to_read):
            page_text, layout_type, split_ratio = _reconstruct_page(
                doc[page_index],
                strip_header_footer=strip_header_footer,
            )
            page_layouts.append(layout_type)
            if split_ratio is not None:
                split_ratios.append(split_ratio)
            if page_text:
                page_texts.append(page_text)
    finally:
        doc.close()

    reconstructed_text = "\n\n".join(page_texts).strip()
    detected_layout: LayoutType = "two_column" if "two_column" in page_layouts else "single_column"
    avg_split_ratio = round(float(np.mean(split_ratios)), 4) if split_ratios else None
    elapsed_ms = round((time.perf_counter() - started) * 1000.0, 3)

    return PdfLayoutResponse(
        reconstructed_text=reconstructed_text,
        page_count=pages_to_read,
        detected_layout=detected_layout,
        column_split_ratio=avg_split_ratio,
        detected_sections=detect_sections(reconstructed_text),
        page_layouts=page_layouts,
        elapsed_ms=elapsed_ms,
    )


async def async_parse_pdf_layout(
    pdf_bytes: bytes,
    *,
    max_pages: int = 12,
    strip_header_footer: bool = True,
) -> PdfLayoutResponse:
    """Async entrypoint running CPU-bound PyMuPDF + NumPy work in a worker thread."""
    return await asyncio.to_thread(
        parse_pdf_layout,
        pdf_bytes,
        max_pages=max_pages,
        strip_header_footer=strip_header_footer,
    )
