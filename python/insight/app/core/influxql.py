"""Helpers for putting request values into hand-built InfluxQL."""

from datetime import UTC, datetime

from fastapi import HTTPException


def quote_value(value) -> str:
    """Return value as a single-quoted InfluxQL string literal."""
    return "'" + str(value).replace("\\", "\\\\").replace("'", "\\'") + "'"


def normalize_timestamp(value: str) -> str:
    """Parse an ISO 8601 time and return it as 'YYYY-MM-DDTHH:MM:SSZ' in UTC.

    A time without an offset is taken as UTC. Raises ValueError for anything that is not a time,
    so the value never reaches a query as raw text.
    """
    parsed = datetime.fromisoformat(str(value).strip())
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=UTC)
    return parsed.astimezone(UTC).strftime("%Y-%m-%dT%H:%M:%SZ")


def query_timestamp(value: str, name: str) -> str:
    """normalize_timestamp for a request parameter: a bad value answers 400 instead of 500."""
    try:
        return normalize_timestamp(value)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=f"Invalid {name}: expected an ISO 8601 time") from exc
