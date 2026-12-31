"""Security primitives aligned with ResumeLens Java backend:
- PromptRedactor: outbound-only PII masking (never mutating stored chunks).
- EvidenceQuoteValidator: exact/normalized citation verification against redacted visible text.
- LogSafe: structured exception summary that NEVER prints exception messages.
- Custom sync/async decorators: @log_safe_boundary and @trace_node.
"""

from __future__ import annotations

from collections.abc import Awaitable, Callable, Mapping, Sequence
import functools
import inspect
import logging
import re
import time
import traceback
from typing import Any, ParamSpec, TypeVar, overload

from resumelens_orchestrator.schemas import NodeTrace, RedactionStats, ResumeChunk, TraceStatus

P = ParamSpec("P")
R = TypeVar("R")

_OWN_PACKAGE_MARKER = "resumelens_orchestrator"
_MAX_CAUSE_DEPTH = 3


class OrchestratorError(Exception):
    """Domain error with a bounded machine-readable error code (mirror of Java BusinessException)."""

    def __init__(self, code: str, message: str = "") -> None:
        super().__init__(message)
        self.code = code


class PromptRedactor:
    """Outbound-only PII redactor mirroring Java PromptRedactor plus extended CN PII patterns."""

    # Preserve scp-style SSH URLs such as git@github.com:org/repo.git (same rule as Java PromptRedactor).
    _EMAIL_RE = re.compile(
        r"(?<![a-zA-Z0-9.!#$%&'*+/=?^_`{|}~-])"
        r"[a-zA-Z0-9.!#$%&'*+/=?^_`{|}~-]+@"
        r"[a-zA-Z0-9](?:[a-zA-Z0-9-]*[a-zA-Z0-9])?"
        r"(?:\.[a-zA-Z0-9](?:[a-zA-Z0-9-]*[a-zA-Z0-9])?)*\.[a-zA-Z]{2,}"
        r"(?![a-zA-Z0-9-]|\.[a-zA-Z0-9]|:[^\s]+/)"
    )
    _PHONE_RE = re.compile(
        r"(?<![0-9])(?:\+?86[ -]?)?1[3-9][0-9][ -]?[0-9]{4}[ -]?[0-9]{4}(?![0-9])"
    )
    _ID_CARD_RE = re.compile(
        r"(?<![0-9A-Za-z])[1-9]\d{5}(?:19|20)\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])\d{3}[\dXx](?![0-9A-Za-z])"
    )
    _WECHAT_RE = re.compile(
        r"(?i)((?:微信号|微信|wechat|wx)\s*[:：]?\s*)([a-zA-Z][-_a-zA-Z0-9]{5,19})(?![-_a-zA-Z0-9])"
    )
    # Mask direct personal GitHub profile URLs (https://github.com/username) while preserving repo links (/user/repo).
    _GITHUB_PROFILE_RE = re.compile(
        r"(?i)https?://(?:www\.)?github\.com/[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,37}[a-zA-Z0-9])?(?![a-zA-Z0-9-/_])"
    )

    @classmethod
    def redact_with_counts(cls, text: str) -> tuple[str, dict[str, int]]:
        counts = {
            "emails": 0,
            "phones": 0,
            "id_cards": 0,
            "wechats": 0,
            "github_profiles": 0,
        }
        redacted, counts["emails"] = cls._EMAIL_RE.subn("[REDACTED_EMAIL]", text)
        redacted, counts["id_cards"] = cls._ID_CARD_RE.subn("[REDACTED_ID_CARD]", redacted)
        redacted, counts["phones"] = cls._PHONE_RE.subn("[REDACTED_PHONE]", redacted)
        redacted, counts["wechats"] = cls._WECHAT_RE.subn(r"\1[REDACTED_WECHAT]", redacted)
        redacted, counts["github_profiles"] = cls._GITHUB_PROFILE_RE.subn("[REDACTED_GITHUB_PROFILE]", redacted)
        return redacted, counts

    @classmethod
    def redact_text(cls, text: str | None) -> str | None:
        if text is None:
            return None
        redacted, _ = cls.redact_with_counts(text)
        return redacted

    @classmethod
    def redact_copy(cls, payload: Any) -> Any:
        """Recursively redact a copy of nested dict/list/str structures without mutating input."""
        if isinstance(payload, str):
            return cls.redact_text(payload)
        if isinstance(payload, Mapping):
            return {key: cls.redact_copy(value) for key, value in payload.items()}
        if isinstance(payload, list):
            return [cls.redact_copy(item) for item in payload]
        if isinstance(payload, tuple):
            return tuple(cls.redact_copy(item) for item in payload)
        return payload

    @classmethod
    def redact_chunks(cls, chunks: Sequence[ResumeChunk]) -> tuple[list[ResumeChunk], RedactionStats]:
        """Return outbound redacted copies of chunks while leaving caller chunks untouched."""
        redacted_list: list[ResumeChunk] = []
        redacted_chunks = 0
        emails = phones = id_cards = wechats = github_profiles = 0

        for chunk in chunks:
            redacted_text, counts = cls.redact_with_counts(chunk.text)
            if sum(counts.values()) > 0:
                redacted_chunks += 1
            emails += counts["emails"]
            phones += counts["phones"]
            id_cards += counts["id_cards"]
            wechats += counts["wechats"]
            github_profiles += counts["github_profiles"]
            redacted_list.append(chunk.model_copy(update={"text": redacted_text}))

        stats = RedactionStats(
            redacted_chunks=redacted_chunks,
            phones_masked=phones,
            emails_masked=emails,
            id_cards_masked=id_cards,
            wechats_masked=wechats,
            github_profiles_masked=github_profiles,
        )
        return redacted_list, stats


class EvidenceQuoteValidator:
    """Programmatic citation validator aligned with Java EvidenceQuoteValidator.

    Compares model quotes against the redacted copy actually visible to the model,
    so raw contact details can never bypass the visible-text rule.
    """

    MIN_NORMALIZED_QUOTE_LEN = 4

    @classmethod
    def contains(cls, stored_text: str, quote: str) -> bool:
        if not stored_text or not quote:
            return False
        normalized_quote = cls.normalize(quote)
        if len(normalized_quote) < cls.MIN_NORMALIZED_QUOTE_LEN:
            return False
        visible_source = PromptRedactor.redact_text(stored_text) or ""
        return normalized_quote in cls.normalize(visible_source)

    @classmethod
    def normalize(cls, text: str) -> str:
        chars: list[str] = []
        for ch in text:
            if ch.isspace():
                continue
            code = ord(ch)
            if code in (0x3002, 0xFF61):
                code = ord(".")
            elif code == 0xFF62:
                code = 0x300C
            elif code == 0xFF63:
                code = 0x300D
            elif code == 0xFF64:
                code = 0x3001
            elif code == 0xFF65:
                code = 0x30FB
            # Fold only fullwidth ASCII punctuation; never fold fullwidth letters or digits.
            if 0xFF01 <= code <= 0xFF5E and cls._is_ascii_punctuation(code - 0xFEE0):
                code -= 0xFEE0
            chars.append(chr(code))
        return "".join(chars)

    @staticmethod
    def _is_ascii_punctuation(code: int) -> bool:
        return (
            ord("!") <= code <= ord("/")
            or ord(":") <= code <= ord("@")
            or ord("[") <= code <= ord("`")
            or ord("{") <= code <= ord("~")
        )


class LogSafe:
    """Mirror of Java LogSafe.describe(Throwable): never prints exception messages or user data."""

    @classmethod
    def describe(cls, exc: BaseException | None, own_package: str = _OWN_PACKAGE_MARKER) -> str:
        if exc is None:
            return "type=None"
        parts: list[str] = [f"type={type(exc).__name__}"]
        code = getattr(exc, "code", None)
        if isinstance(code, str) and code:
            parts.append(f"code={code}")
        parts.append(f"at={cls._own_frame(exc, own_package)}")

        seen: set[int] = {id(exc)}
        cause = exc.__cause__ or exc.__context__
        depth = 0
        while cause is not None and id(cause) not in seen and depth < _MAX_CAUSE_DEPTH:
            seen.add(id(cause))
            parts.append(f"cause={type(cause).__name__}")
            cause = cause.__cause__ or cause.__context__
            depth += 1
        return " ".join(parts)

    @staticmethod
    def _own_frame(exc: BaseException, own_package: str) -> str:
        current: BaseException | None = exc
        seen: set[int] = set()
        while current is not None and id(current) not in seen:
            seen.add(id(current))
            tb = current.__traceback__
            if tb is not None:
                for frame in traceback.extract_tb(tb):
                    normalized_path = frame.filename.replace("\\", "/")
                    if own_package in normalized_path:
                        module_name = normalized_path.rsplit("/", 1)[-1].removesuffix(".py")
                        return f"{module_name}.{frame.name}:{frame.lineno}"
            current = current.__cause__ or current.__context__
        return "unknown"


@overload
def log_safe_boundary(
    func: Callable[P, Awaitable[R]],
    *,
    logger: logging.Logger | None = None,
    reraise: bool = True,
) -> Callable[P, Awaitable[R]]: ...


@overload
def log_safe_boundary(
    func: Callable[P, R],
    *,
    logger: logging.Logger | None = None,
    reraise: bool = True,
) -> Callable[P, R]: ...


@overload
def log_safe_boundary(
    func: None = None,
    *,
    logger: logging.Logger | None = None,
    reraise: bool = True,
) -> Callable[[Callable[P, Any]], Callable[P, Any]]: ...


def log_safe_boundary(
    func: Callable[P, Any] | None = None,
    *,
    logger: logging.Logger | None = None,
    reraise: bool = True,
) -> Any:
    """Decorator supporting both sync and async callables.

    Logs ONLY LogSafe.describe(exc) (type, code, own stack frame, cause types) — never exc message.
    """

    def decorator(target: Callable[P, Any]) -> Callable[P, Any]:
        bound_logger = logger or logging.getLogger(target.__module__)

        if inspect.iscoroutinefunction(target):

            @functools.wraps(target)
            async def async_wrapper(*args: P.args, **kwargs: P.kwargs) -> Any:
                try:
                    return await target(*args, **kwargs)
                except BaseException as exc:
                    bound_logger.error("operation_failed %s", LogSafe.describe(exc))
                    if reraise:
                        raise
                    return None

            return async_wrapper

        @functools.wraps(target)
        def sync_wrapper(*args: P.args, **kwargs: P.kwargs) -> Any:
            try:
                return target(*args, **kwargs)
            except BaseException as exc:
                bound_logger.error("operation_failed %s", LogSafe.describe(exc))
                if reraise:
                    raise
                return None

        return sync_wrapper

    if func is not None:
        return decorator(func)
    return decorator


def trace_node(step_name: str) -> Callable[[Callable[P, Any]], Callable[P, Any]]:
    """Decorator for LangGraph nodes (sync or async) that records latency and step status into state['trace']."""

    def _attach_trace(result: Any, elapsed_ms: float) -> Any:
        if not isinstance(result, dict):
            return result
        trace_status: TraceStatus = result.pop("_trace_status", "ok")
        trace_detail: dict[str, Any] = result.pop("_trace_detail", {})
        entry = NodeTrace(
            step_name=step_name,
            status=trace_status,
            duration_ms=round(elapsed_ms, 3),
            detail=trace_detail,
        )
        existing = list(result.get("trace", []))
        existing.append(entry)
        result["trace"] = existing
        return result

    def decorator(target: Callable[P, Any]) -> Callable[P, Any]:
        if inspect.iscoroutinefunction(target):

            @functools.wraps(target)
            async def async_wrapper(*args: P.args, **kwargs: P.kwargs) -> Any:
                start = time.perf_counter()
                result = await target(*args, **kwargs)
                elapsed_ms = (time.perf_counter() - start) * 1000.0
                return _attach_trace(result, elapsed_ms)

            return async_wrapper

        @functools.wraps(target)
        def sync_wrapper(*args: P.args, **kwargs: P.kwargs) -> Any:
            start = time.perf_counter()
            result = target(*args, **kwargs)
            elapsed_ms = (time.perf_counter() - start) * 1000.0
            return _attach_trace(result, elapsed_ms)

        return sync_wrapper

    return decorator
