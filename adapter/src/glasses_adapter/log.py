"""JSON-lines logging on stderr with secret redaction, and a ring of recent records for /v1/status."""

from __future__ import annotations

import json
import logging
import re
import sys
import time
from collections import deque
from typing import Any

ROOT = "glasses_adapter"
MAX_TEXT = 300
_RING: deque[dict[str, object]] = deque(maxlen=300)

_SECRET_KEY = re.compile(r"(?:^|_)(?:token|tokens|authorization|secret|password)$", re.I)
_SECRET_VALUE = re.compile(r"(?<![A-Za-z0-9_-])(?:[A-Za-z0-9_-]{43}|[0-9a-fA-F]{64})(?![A-Za-z0-9_-])")
_BEARER = re.compile(r"(?i)bearer\s+\S+")
_STD_ATTRS = frozenset(
    vars(logging.LogRecord("", 0, "", 0, "", None, None)).keys() | {"message", "asctime", "taskName"}
)
REDACTED = "[redacted]"


def redact_text(s: str) -> str:
    s = _BEARER.sub("Bearer " + REDACTED, s)
    s = _SECRET_VALUE.sub(REDACTED, s)
    if len(s) > MAX_TEXT:
        s = s[:MAX_TEXT] + "…"
    return s


def _clean(key: str, value: Any, depth: int = 0) -> Any:
    if _SECRET_KEY.search(key) and value is not None:
        return REDACTED
    if isinstance(value, str):
        return redact_text(value)
    if isinstance(value, bool | int | float) or value is None:
        return value
    if depth < 3 and isinstance(value, dict):
        return {str(k): _clean(str(k), v, depth + 1) for k, v in value.items()}
    if depth < 3 and isinstance(value, list | tuple):
        return [_clean(key, v, depth + 1) for v in value]
    return redact_text(str(value))


class JsonFormatter(logging.Formatter):
    def to_record(self, record: logging.LogRecord) -> dict[str, object]:
        out: dict[str, object] = {
            "ts": round(record.created, 3),
            "level": record.levelname.lower(),
            "logger": record.name,
            "msg": redact_text(record.getMessage()),
        }
        for k, v in vars(record).items():
            if k not in _STD_ATTRS and not k.startswith("_") and k not in out:
                out[k] = _clean(k, v)
        if record.exc_info and record.exc_info[0] is not None:
            out["exc"] = redact_text(self.formatException(record.exc_info)[-2000:].replace("\n", " | "))
        return out

    def format(self, record: logging.LogRecord) -> str:
        return json.dumps(self.to_record(record), ensure_ascii=False, default=str)


class _RingHandler(logging.Handler):
    def __init__(self, formatter: JsonFormatter) -> None:
        super().__init__(logging.DEBUG)
        self._fmt = formatter

    def emit(self, record: logging.LogRecord) -> None:
        try:
            _RING.append(self._fmt.to_record(record))
        except Exception:  # noqa: BLE001 - logging must never raise
            pass


def setup_logging(level: str = "info") -> None:
    logger = logging.getLogger(ROOT)
    for h in list(logger.handlers):
        logger.removeHandler(h)
    fmt = JsonFormatter()
    stream = logging.StreamHandler(sys.stderr)
    stream.setFormatter(fmt)
    logger.addHandler(stream)
    logger.addHandler(_RingHandler(fmt))
    logger.setLevel(getattr(logging, level.upper(), logging.INFO))
    logger.propagate = False
    logging.Formatter.converter = time.gmtime


def get_logger(name: str) -> logging.Logger:
    if name == ROOT or name.startswith(ROOT + "."):
        return logging.getLogger(name)
    return logging.getLogger(f"{ROOT}.{name}")


def recent() -> list[dict[str, object]]:
    return list(_RING)
