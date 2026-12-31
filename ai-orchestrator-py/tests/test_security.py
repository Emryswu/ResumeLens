"""Tests for PromptRedactor, EvidenceQuoteValidator, LogSafe, and sync/async decorators."""

from __future__ import annotations

import logging

import pytest

from resumelens_orchestrator.schemas import ResumeChunk
from resumelens_orchestrator.security import (
    EvidenceQuoteValidator,
    LogSafe,
    OrchestratorError,
    PromptRedactor,
    log_safe_boundary,
    trace_node,
)


def test_prompt_redactor_masks_pii_and_preserves_ssh_and_original_chunks() -> None:
    original_text = (
        "联系人 Arthur，手机 +86 138-1234-5678，邮箱 arthur.wu@example.com，"
        "身份证 44030119980512341X，微信：arthur_dev99，"
        "主页 https://github.com/arthur-dev，代码库 git@github.com:arthur-dev/ResumeLens.git "
        "以及 https://github.com/arthur-dev/ResumeLens"
    )
    chunk = ResumeChunk(chunk_id="chunk-1", section="summary", text=original_text, raw_score=0.85)

    redacted_chunks, stats = PromptRedactor.redact_chunks([chunk])

    # Original chunk must never be mutated.
    assert chunk.text == original_text
    assert "138-1234-5678" in chunk.text
    assert "arthur.wu@example.com" in chunk.text

    # Outbound copy must have all PII masked while keeping git SSH & repo links intact.
    redacted_text = redacted_chunks[0].text
    assert "[REDACTED_PHONE]" in redacted_text
    assert "[REDACTED_EMAIL]" in redacted_text
    assert "[REDACTED_ID_CARD]" in redacted_text
    assert "[REDACTED_WECHAT]" in redacted_text
    assert "[REDACTED_GITHUB_PROFILE]" in redacted_text
    assert "138-1234-5678" not in redacted_text
    assert "arthur.wu@example.com" not in redacted_text
    assert "44030119980512341X" not in redacted_text
    assert "arthur_dev99" not in redacted_text
    assert "git@github.com:arthur-dev/ResumeLens.git" in redacted_text
    assert "https://github.com/arthur-dev/ResumeLens" in redacted_text

    assert stats.redacted_chunks == 1
    assert stats.phones_masked == 1
    assert stats.emails_masked == 1
    assert stats.id_cards_masked == 1
    assert stats.wechats_masked == 1
    assert stats.github_profiles_masked == 1
    assert stats.total_masked == 5


def test_evidence_quote_validator_handles_punctuation_and_blocks_raw_pii() -> None:
    stored = "主导 Spring Boot 后端重构，P99 延迟从 480ms 降至 85ms。联系 13900001111 获取详情。"

    # Fullwidth/halfwidth punctuation & whitespace tolerance.
    assert EvidenceQuoteValidator.contains(stored, "主导Spring Boot后端重构,P99延迟从480ms降至85ms.")
    # Model quoting the redacted placeholder is allowed because that is what it saw.
    assert EvidenceQuoteValidator.contains(stored, "联系 [REDACTED_PHONE] 获取详情")
    # Model attempting to emit raw phone number must fail verification.
    assert not EvidenceQuoteValidator.contains(stored, "联系 13900001111 获取详情")
    # Fabricated quote must fail.
    assert not EvidenceQuoteValidator.contains(stored, "主导 Kubernetes 万节点调度")


def test_log_safe_boundary_sync_and_async_never_leak_exception_message(
    caplog: pytest.LogCaptureFixture,
) -> None:
    secret_resume_line = "SECRET_RESUME_CONTENT_13899998888_arthur@secret.cn"
    test_logger = logging.getLogger("resumelens_orchestrator.test_log_safe")

    @log_safe_boundary(logger=test_logger)
    def failing_sync() -> None:
        try:
            raise ValueError(f"inner leak {secret_resume_line}")
        except ValueError as err:
            raise OrchestratorError("LLM_PARSE_ERROR", f"outer leak {secret_resume_line}") from err

    @log_safe_boundary(logger=test_logger)
    async def failing_async() -> None:
        raise OrchestratorError("ASYNC_FAIL", f"async leak {secret_resume_line}")

    with caplog.at_level(logging.ERROR, logger="resumelens_orchestrator.test_log_safe"):
        with pytest.raises(OrchestratorError):
            failing_sync()

    assert len(caplog.records) == 1
    sync_log = caplog.records[0].getMessage()
    assert "type=OrchestratorError" in sync_log
    assert "code=LLM_PARSE_ERROR" in sync_log
    assert "cause=ValueError" in sync_log
    assert secret_resume_line not in sync_log
    assert "13899998888" not in sync_log

    caplog.clear()

    import asyncio

    with caplog.at_level(logging.ERROR, logger="resumelens_orchestrator.test_log_safe"):
        with pytest.raises(OrchestratorError):
            asyncio.run(failing_async())

    assert len(caplog.records) == 1
    async_log = caplog.records[0].getMessage()
    assert "type=OrchestratorError" in async_log
    assert "code=ASYNC_FAIL" in async_log
    assert secret_resume_line not in async_log
    assert LogSafe.describe(None) == "type=None"


async def test_trace_node_decorator_records_sync_and_async_steps() -> None:
    @trace_node("sync_step")
    def sync_node(state: dict[str, object]) -> dict[str, object]:
        return {"value": 1, "_trace_detail": {"mode": "sync"}}

    @trace_node("async_step")
    async def async_node(state: dict[str, object]) -> dict[str, object]:
        return {"value": 2, "_trace_status": "repaired", "_trace_detail": {"mode": "async"}}

    sync_res = sync_node({})
    assert sync_res["trace"][0].step_name == "sync_step"
    assert sync_res["trace"][0].status == "ok"
    assert sync_res["trace"][0].detail == {"mode": "sync"}

    async_res = await async_node({})
    assert async_res["trace"][0].step_name == "async_step"
    assert async_res["trace"][0].status == "repaired"
    assert async_res["trace"][0].detail == {"mode": "async"}
