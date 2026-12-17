import re
from datetime import datetime, timedelta
from enum import Enum

from fastapi import Path, Query
from pydantic import BaseModel, Field, validator

from app.core.influxql import query_timestamp
from config.ConfigManager import ConfigManager


class Item(BaseModel):
    name: str
    description: str | None = Field(None, title="The description of the item", max_length=300)
    price: float = Field(..., gt=0, description="The price must be greater than zero")
    tax: float | None = None


class GetMeasurementPath(BaseModel):
    measurement: str = Field(Path(description="Specific Measurement."))


# post prediction request parameters


class PredictionMCIPath(BaseModel):
    nsId: str = Field(Path(description="The Namespace ID for the prediction."))
    infraId: str = Field(Path(description="The MCI ID for the prediction."))


class PredictionVMPath(BaseModel):
    nsId: str = Field(Path(description="The Namespace ID for the prediction."))
    infraId: str = Field(Path(description="The MCI ID for the prediction."))
    nodeId: str = Field(Path(description="The VM ID for the prediction."))


class PredictionMetricType(str, Enum):
    cpu = "cpu"
    mem = "mem"
    disk = "disk"
    system = "system"


def _range_hours(value: str) -> int | None:
    """Hours in a range such as '24h' or '3d', or None if it is not one."""
    match = re.fullmatch(r"(\d+)([hd])", value.strip())
    if not match:
        return None
    return int(match.group(1)) * (24 if match.group(2) == "d" else 1)


class PredictionBody(BaseModel):
    # target_type: str = Field(..., description="The type of the target (vm or mci).", example="vm")
    measurement: PredictionMetricType = Field(
        ..., description="The type of metric being monitored for predictions(cpu, mem, disk, system)", example="cpu"
    )
    prediction_range: str = Field(..., description="Data prediction range as of now (1h~2,160h)", example="24h")

    @validator("prediction_range")
    def check_prediction_range(cls, v):
        # The range sizes the Prophet forecast, so an unbounded value can exhaust the worker's memory.
        hours = _range_hours(v)
        if hours is None:
            raise ValueError("prediction_range must be a number of hours or days, such as 24h or 3d")
        bounds = ConfigManager().get_prediction_config().get("prediction_ranges") or {}
        low, high = _range_hours(str(bounds.get("min", "1h"))), _range_hours(str(bounds.get("max", "2160h")))
        if not low <= hours <= high:
            raise ValueError(f"prediction_range must be between {bounds.get('min', '1h')} and {bounds.get('max', '2160h')}")
        return v


# get history request parameters
def add_time_delta(delta=0) -> str:
    utc_now = datetime.utcnow().replace(microsecond=0)
    new_time_utc = utc_now + timedelta(hours=delta)
    return new_time_utc.strftime("%Y-%m-%dT%H:%M:%SZ")


class GetHistoryMCIPath(BaseModel):
    nsId: str = Field(Path(description="The Namespace ID for retrieving predictions."))
    infraId: str = Field(Path(description="The MCI ID for retrieving predictions."))


class GetHistoryVMPath(BaseModel):
    nsId: str = Field(Path(description="The Namespace ID for retrieving predictions."))
    infraId: str = Field(Path(description="The MCI ID for retrieving predictions."))
    nodeId: str = Field(Path(description="The VM ID for retrieving predictions."))


class GetPredictionHistoryQuery(BaseModel):
    measurement: PredictionMetricType = Field(Query(description="The type of metric to retrieve."))
    start_time: str = Field(
        Query(
            default=None,
            description="The start timestamp for the range of prediction data to retrieve. **Format**: "
            "'YYYY-MM-DDTHH:MM:SSZ'. Defaults to the current time if not provided.",
            example="2024-10-09T00:00:00Z",
        )
    )
    end_time: str = Field(
        Query(
            default=None,
            description="The end timestamp for the range of prediction data to retrieve. **Format**: "
            "'YYYY-MM-DDTHH:MM:SSZ'. Defaults to 7 days after the current time if not provided.",
            example="2024-10-16T00:00:00Z",
        )
    )

    @validator("start_time", pre=True, always=True)
    def set_start_time(cls, v):
        return query_timestamp(v, "start_time") if v else add_time_delta()

    @validator("end_time", pre=True, always=True)
    def set_end_time(cls, v):
        return query_timestamp(v, "end_time") if v else add_time_delta(delta=168)
