import base64
import hashlib
import logging
from datetime import datetime

import numpy as np
import pandas as pd
import pytz
import requests
from fastapi import HTTPException, status
from prophet import Prophet
from sqlalchemy.orm import Session

from app.api.prediction.repo.repo import InfluxDBRepository, PredictionRepository
from config.ConfigManager import ConfigManager

logger = logging.getLogger(__name__)


class PredictionService:
    def __init__(self, db: Session = None):
        config = ConfigManager()
        self.prophet_config = config.get_prophet_config()
        self.prediction_repo = PredictionRepository(db=db)
        self.influxdb_repo = InfluxDBRepository()
        o11y_config = config.get_o11y_config()
        self.o11y_url = o11y_config["url"]
        self.o11y_port = o11y_config["port"]
        self.headers = {"Content-Type": "application/json"}
        if o11y_config.get("username") and o11y_config.get("password"):
            basic = base64.b64encode(
                f"{o11y_config['username']}:{o11y_config['password']}".encode("utf-8")
            ).decode("ascii")
            self.headers["Authorization"] = f"Basic {basic}"
        # self.seq_list = self._get_storage_seq_lists()

    def _get_storage_seq_lists(self):
        url = self._build_url("influxdb")
        response = self._send_request("GET", url)
        data_list = response.json().get("data", [])
        seq_list = [item["seq"] for item in data_list]

        return seq_list

    def _build_url(self, path: str):
        return f"http://{self.o11y_url}:{self.o11y_port}/api/o11y/monitoring/{path}"

    def _send_request(self, method: str, url: str, **kwargs):
        # (connect, read) seconds: a manager that stops answering must not hold the request forever.
        kwargs.setdefault("timeout", (10, 120))
        if method == "GET":
            return requests.get(url, headers=self.headers, **kwargs)
        elif method == "POST":
            return requests.post(url, headers=self.headers, **kwargs)
        else:
            raise ValueError(f"Unsupported HTTP method: {method}")

    @staticmethod
    def _build_body(measurement: str, prediction_range: str):
        field_mapping = {"cpu": "usage_idle", "mem": "used_percent", "disk": "used_percent", "system": "load1"}
        field_value = field_mapping.get(measurement)

        return {
            "fields": [{"function": "mean", "field": field_value}],
            "group_time": "1h",
            "measurement": measurement.lower(),
            "range": prediction_range,
        }

    def map_plugin_info(self, measurement_field_config, target_measurement=None):
        plugin_list = self.prediction_repo.get_plugin_info()
        plugin_dict = {}
        for plugin in plugin_list:
            plugin_dict[plugin.NAME] = plugin.SEQ

        if target_measurement:
            target_measurement = target_measurement.measurement
            for measurement in measurement_field_config:
                if measurement["measurement"] == target_measurement:
                    measurement["plugin_seq"] = plugin_dict[measurement["measurement"]]
                    return measurement

        result_dict = []
        for measurement in measurement_field_config:
            measurement["plugin_seq"] = plugin_dict[measurement["measurement"]]
            result_dict.append(measurement)
        return result_dict

    def get_data(self, path_params, body_params):
        nsId = path_params.nsId
        infraId = path_params.infraId
        nodeId = getattr(path_params, "nodeId", None)

        measurement = body_params.measurement
        prediction_range = body_params.prediction_range

        all_data = []
        if nodeId:
            url = self._build_url(f"influxdb/metric/{nsId}/{infraId}/{nodeId}")
        else:
            url = self._build_url(f"influxdb/metric/{nsId}/{infraId}")

        body = self._build_body(measurement, prediction_range)

        try:
            response = self._send_request("POST", url, json=body)
            data = response.json().get("data", [])
        except Exception:
            pass
            # raise HTTPException(status_code=status.HTTP_500_INTERNAL_SERVER_ERROR, detail=f'Data retrieval failed. {e}')

        # 테스트용 데이터
        # data = test_data

        all_data.extend(data)

        try:
            df_list = [pd.DataFrame(data["values"], columns=["ds", "y"]) for data in all_data]
            combined_df = pd.concat(df_list, ignore_index=True)
            df_cleaned = combined_df.groupby("ds", as_index=False).agg({"y": "mean"})
        except Exception as e:
            raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail=f"There is not enough data. {e}") from e

        return df_cleaned

    def predict(self, df: pd.DataFrame, path_params, body_params):
        logger.info("start prediction")
        nsId = path_params.nsId
        infraId = path_params.infraId
        nodeId = getattr(path_params, "nodeId", None)

        measurement = body_params.measurement
        prediction_range = body_params.prediction_range
        model = Prophet(
            changepoint_prior_scale=self.prophet_config["changepoint_prior_scale"],
            seasonality_prior_scale=self.prophet_config["seasonality_prior_scale"],
            holidays_prior_scale=self.prophet_config["holidays_prior_scale"],
            seasonality_mode=self.prophet_config["seasonality_mode"],
        )

        prediction_range, freq = self.convert_prediction_range(prediction_range)
        df, last_datetime = self.preprocess_data(df)
        model.fit(df)

        future = model.make_future_dataframe(periods=prediction_range, freq=freq)
        logger.info("end prediction")
        prediction = model.predict(future)
        prediction = prediction.drop(columns=self.prophet_config["remove_columns"], errors="ignore")
        prediction = prediction[prediction["ds"] > last_datetime]
        prediction = prediction.rename(columns={"ds": "timestamp", "yhat": "predicted_value"})

        # cpu is trained on usage_idle; report it as usage (100 - idle) like the other percent measurements.
        if measurement == "cpu":
            prediction["predicted_value"] = 100 - prediction["predicted_value"]
        prediction["predicted_value"] = np.clip(prediction["predicted_value"], 0, 100).round(2)
        prediction["timestamp"] = prediction["timestamp"].apply(self.insert_timezone)
        logger.info("start prediction result saving")
        self.save_prediction_result(prediction, nsId, infraId, nodeId, measurement)
        result_dict = prediction.to_dict("records")

        return result_dict

    def save_prediction_result(self, df: pd.DataFrame, nsId: str, infraId: str, nodeId: str, measurement: str):
        # Serialize concurrent runs for the SAME target so delete-before-write can't
        # interleave (a later run cleanly replaces the earlier one, last-wins).
        # Different targets keep distinct lock names and stay parallel.
        lock_name = self._prediction_lock_name(nsId, infraId, nodeId, measurement)
        locked = self.prediction_repo.acquire_lock(lock_name)
        try:
            self.influxdb_repo.save_results(df, nsId, infraId, nodeId, measurement)
        finally:
            if locked:
                self.prediction_repo.release_lock(lock_name)

    @staticmethod
    def _prediction_lock_name(nsId: str, infraId: str, nodeId: str, measurement: str) -> str:
        # MariaDB lock names are capped at 64 chars, so hash the (possibly long) target key.
        raw = f"{nsId}:{infraId}:{nodeId or ''}:{(measurement or '').lower()}"
        return "pred:" + hashlib.md5(raw.encode()).hexdigest()

    @staticmethod
    def convert_prediction_range(prediction_range: str):
        if prediction_range[-1] in ["d", "m", "y"]:
            return int(prediction_range[:-1]), prediction_range[-1]
        else:
            return int(prediction_range[:-1]), "h"

    def preprocess_data(self, df: pd.DataFrame):
        df["ds"] = pd.to_datetime(df["ds"])
        df["ds"] = df["ds"].apply(self.remove_timezone)
        last_datetime = df["ds"].max()

        return df, last_datetime

    @staticmethod
    def remove_timezone(dt):
        return dt.replace(tzinfo=None)

    @staticmethod
    def insert_timezone(dt):
        return dt.replace(tzinfo=pytz.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    def get_prediction_history(self, path_params, query_params):
        prediction_points = self.influxdb_repo.query_prediction_history(
            nsId=path_params.nsId,
            infraId=path_params.infraId,
            measurement=query_params.measurement,
            start_time=query_params.start_time,
            end_time=query_params.end_time,
            nodeId=getattr(path_params, "nodeId", None),
        )

        is_cpu = query_params.measurement == "cpu"
        values = []
        for point in prediction_points:
            value = point["prediction_metric"]
            # cpu points saved before v0.7.2 hold usage_idle and carry no is_usage marker.
            if is_cpu and value is not None and not point.get("is_usage"):
                value = round(100 - value, 2)
            value_dict = {"timestamp": point["time"], "predicted_value": value}
            values.append(value_dict)

        start_time_dt = datetime.strptime(query_params.start_time, "%Y-%m-%dT%H:%M:%SZ")
        end_time_dt = datetime.strptime(query_params.end_time, "%Y-%m-%dT%H:%M:%SZ")
        filtered_values = [
            v for v in values if start_time_dt <= datetime.strptime(v["timestamp"], "%Y-%m-%dT%H:%M:%SZ") <= end_time_dt
        ]

        return filtered_values


test_data = [
    {
        "name": "mem",
        "columns": ["timestamp", "used_percent"],
        "tags": None,
        "values": [
            ["2025-10-15T06:35:00Z", None],
            ["2025-10-15T06:30:00Z", 8.524897731100753],
            ["2025-10-15T06:25:00Z", 8.541117568298437],
            ["2025-10-15T06:20:00Z", 8.455709689469378],
            ["2025-10-15T06:15:00Z", 8.471702999636038],
            ["2025-10-15T06:10:00Z", 8.249204541717358],
            ["2025-10-15T06:05:00Z", 7.728326565876877],
            ["2025-10-15T06:00:00Z", 7.762228146385579],
            ["2025-10-15T05:55:00Z", 7.852878533517208],
            ["2025-10-15T05:50:00Z", 7.774399619656505],
            ["2025-10-15T05:45:00Z", 7.816169888151867],
            ["2025-10-15T05:40:00Z", 7.9928438046599535],
            ["2025-10-15T05:35:00Z", 8.038936886095353],
            ["2025-10-15T05:30:00Z", 8.102800652556228],
            ["2025-10-15T05:25:00Z", 8.187103845453866],
            ["2025-10-15T05:20:00Z", 8.258108460003845],
            ["2025-10-15T05:15:00Z", 8.133861803573744],
            ["2025-10-15T05:10:00Z", 7.870466216287082],
            ["2025-10-15T05:05:00Z", 7.826407248983348],
            ["2025-10-15T05:00:00Z", 7.8494832402639805],
            ["2025-10-15T04:55:00Z", 7.841764432997545],
            ["2025-10-15T04:50:00Z", 7.877505966708912],
            ["2025-10-15T04:45:00Z", 7.962841745153734],
            ["2025-10-15T04:40:00Z", 7.9460932335444285],
            ["2025-10-15T04:35:00Z", 7.768245757419109],
        ],
    }
]
