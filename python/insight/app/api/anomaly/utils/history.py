import base64
from datetime import datetime

import numpy as np
import pandas as pd
import pytz
import requests
from fastapi import HTTPException

from app.api.anomaly.repo.repo import InfluxDBRepository
from app.api.anomaly.request.req import GetAnomalyHistoryFilter
from app.api.anomaly.response.res import AnomalyDetectionHistoryResponse, AnomalyDetectionHistoryValue
from config.ConfigManager import ConfigManager


class AnomalyHistoryService:
    def __init__(self, path_params, query_params: GetAnomalyHistoryFilter):
        config = ConfigManager()
        self.repo = InfluxDBRepository()
        self.path_params = path_params
        self.query_params = query_params
        o11y_config = config.get_o11y_config()
        self.o11y_url = o11y_config["url"]
        self.o11y_port = o11y_config["port"]
        self.headers = {"Content-Type": "application/json"}
        if o11y_config.get("username") and o11y_config.get("password"):
            basic = base64.b64encode(
                f"{o11y_config['username']}:{o11y_config['password']}".encode("utf-8")
            ).decode("ascii")
            self.headers["Authorization"] = f"Basic {basic}"

    def get_anomaly_detection_results(self):
        results = self.repo.query_anomaly_detection_results(
            path_params=self.path_params, query_params=self.query_params
        )
        # storage_seq_list = self.get_storage_seq_list()
        raw_data = self.get_raw_data()
        data = self.create_res_data(results=results, raw_data=raw_data)

        return data

    def get_storage_seq_list(self):
        url = self._build_url("influxdb")
        response = self._send_request("GET", url)
        data_list = response.json().get("data", [])
        seq_list = [item["seq"] for item in data_list]

        return seq_list

    def get_raw_data(self):
        all_data = []
        node_id = getattr(self.path_params, "nodeId", None)
        if node_id:
            url = self._build_url(f"influxdb/metric/{self.path_params.nsId}/{self.path_params.infraId}/{node_id}")
        else:
            url = self._build_url(f"influxdb/metric/{self.path_params.nsId}/{self.path_params.infraId}")
        body = self._build_body()

        response = self._send_request("POST", url, json=body)
        data = response.json().get("data", [])
        all_data.extend(data)

        if not data:
            # No metric series yet (agent not installed, or no data in the selected range).
            # Return an empty frame so the endpoint yields a 200 with empty values instead
            # of a 500 — "no data" is a normal state, not a server error.
            return pd.DataFrame(columns=["timestamp", "resource_pct"])

        df_cleaned = pd.DataFrame(data[0]["values"], columns=["timestamp", "resource_pct"])

        return df_cleaned

    def _build_url(self, path: str):
        return f"http://{self.o11y_url}:{self.o11y_port}/api/o11y/monitoring/{path}"

    def _build_body(self):
        field_mapping = {
            "cpu": "usage_idle",
            "mem": "used_percent",
        }

        field_value = field_mapping.get(self.query_params.measurement.value)

        current_time = datetime.now(pytz.UTC)
        start_time = pd.to_datetime(self.query_params.start_time)
        time_diff_start = current_time - start_time
        if time_diff_start.total_seconds() < 0:
            raise HTTPException(status_code=400, detail=f"Invalid start_time format: {self.query_params.start_time}")

        if time_diff_start.days > 0:
            range_value = f"{time_diff_start.days + 1}d"
        else:
            hours_diff = int(time_diff_start.total_seconds() // 3600 + 1)
            range_value = f"{hours_diff}h"

        return {
            "fields": [{"function": "mean", "field": field_value}],
            "group_time": "1m",
            "measurement": self.query_params.measurement.value.lower(),
            "range": range_value,
        }

    def _send_request(self, method: str, url: str, **kwargs):
        # (connect, read) seconds: a manager that stops answering must not hold the request forever.
        kwargs.setdefault("timeout", (10, 120))
        if method == "GET":
            return requests.get(url, headers=self.headers, **kwargs)
        elif method == "POST":
            return requests.post(url, headers=self.headers, **kwargs)
        else:
            raise ValueError(f"Unsupported HTTP method: {method}")

    def create_res_data(self, results, raw_data):
        values = []
        raw_data["timestamp"] = pd.to_datetime(raw_data["timestamp"])
        raw_data.replace([np.inf, -np.inf, np.nan], None, inplace=True)

        for entry in results:
            entry_timestamp = pd.to_datetime(entry["timestamp"]).strftime("%Y-%m-%dT%H:%M:%SZ")
            matching_row = raw_data.loc[raw_data["timestamp"] == entry_timestamp]

            if not matching_row.empty:
                resource_pct_value = matching_row["resource_pct"].values[0]
                resource_pct_value = round(resource_pct_value, 4) if resource_pct_value is not None else None
            else:
                resource_pct_value = None

            value = AnomalyDetectionHistoryValue(
                timestamp=entry["timestamp"],
                anomaly_score=entry.get("anomaly_score"),
                is_anomaly=entry.get("isAnomaly"),
                value=resource_pct_value,
            )
            values.append(value)

        node_id = getattr(self.path_params, "nodeId", None)
        data = AnomalyDetectionHistoryResponse(
            ns_id=self.path_params.nsId,
            infra_id=self.path_params.infraId,
            node_id=node_id,
            measurement=self.query_params.measurement.value,
            values=values,
        )

        return data
