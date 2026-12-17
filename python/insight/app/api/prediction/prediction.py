import logging

from fastapi import APIRouter, Depends
from fastapi.concurrency import run_in_threadpool
from sqlalchemy.orm import Session

from app.api.prediction.description.description import (
    get_history_mci_description,
    get_history_vm_description,
    get_options_description,
    get_prediction_measurements_description,
    get_specific_measurement_description,
    post_prediction_mci_description,
    post_prediction_vm_description,
)
from app.api.prediction.request.req import (
    GetHistoryMCIPath,
    GetHistoryVMPath,
    GetMeasurementPath,
    GetPredictionHistoryQuery,
    PredictionBody,
    PredictionMCIPath,
    PredictionVMPath,
)
from app.api.prediction.response.res import (
    PredictionMCIHistory,
    PredictionMCIResult,
    PredictionOptions,
    PredictionVMHistory,
    PredictionVMResult,
    ResBodyPredictionMCIHistory,
    ResBodyPredictionMCIResult,
    ResBodyPredictionMeasurement,
    ResBodyPredictionOptions,
    ResBodyPredictionSpecificMeasurement,
    ResBodyPredictionVMHistory,
    ResBodyPredictionVMResult,
)
from app.api.prediction.utils.utils import PredictionService
from app.core.dependencies.db import get_db
from config.ConfigManager import ConfigManager

logger = logging.getLogger(__name__)
router = APIRouter()


@router.get(
    path="/predictions/measurement",
    description=get_prediction_measurements_description["api_description"],
    responses=get_prediction_measurements_description["response"],
    response_model=ResBodyPredictionMeasurement,
    operation_id="GetPredictionMeasurementList",
)
async def get_prediction_measurements(db: Session = Depends(get_db)):
    config = ConfigManager()
    measurement_field_config = config.get_prediction_config()["measurement_fields"]
    prediction_service = PredictionService(db=db)
    result_dict = prediction_service.map_plugin_info(measurement_field_config)

    return ResBodyPredictionMeasurement(data=result_dict)


@router.get(
    path="/predictions/measurement/{measurement}",
    description=get_specific_measurement_description["api_description"],
    responses=get_specific_measurement_description["response"],
    response_model=ResBodyPredictionSpecificMeasurement,
    operation_id="GetPredictionFieldListByMeasurement",
)
async def get_specific_measurement(path_params: GetMeasurementPath = Depends(), db: Session = Depends(get_db)):
    config = ConfigManager()
    measurement_field_config = config.get_prediction_config()["measurement_fields"]
    prediction_service = PredictionService(db=db)
    result_dict = prediction_service.map_plugin_info(measurement_field_config, target_measurement=path_params)

    return ResBodyPredictionSpecificMeasurement(data=result_dict)


@router.get(
    path="/predictions/options",
    description=get_options_description["api_description"],
    responses=get_options_description["response"],
    response_model=ResBodyPredictionOptions,
    operation_id="GetPredictionOptions",
)
async def get_prediction_options():
    config = ConfigManager()
    config_data = config.get_prediction_config()

    return ResBodyPredictionOptions(data=PredictionOptions(**config_data))


@router.post(
    path="/predictions/ns/{nsId}/infra/{infraId}",
    description=post_prediction_mci_description["api_description"],
    responses=post_prediction_mci_description["response"],
    response_model=ResBodyPredictionMCIResult,
    operation_id="PostPredictionMCI",
)
async def predict_mci(
    body_params: PredictionBody,
    path_params: PredictionMCIPath = Depends(),
    db: Session = Depends(get_db),
):
    prediction_service = PredictionService(db=db)
    df = await run_in_threadpool(prediction_service.get_data, path_params, body_params)
    result_dict = await run_in_threadpool(prediction_service.predict, df, path_params, body_params)
    prediction_result = PredictionMCIResult(
        ns_id=path_params.nsId, infra_id=path_params.infraId, measurement=body_params.measurement, values=result_dict
    )

    return ResBodyPredictionMCIResult(data=prediction_result)


@router.post(
    path="/predictions/ns/{nsId}/infra/{infraId}/node/{nodeId}",
    description=post_prediction_vm_description["api_description"],
    responses=post_prediction_vm_description["response"],
    response_model=ResBodyPredictionVMResult,
    operation_id="PostPredictionVM",
)
async def predict_vm(
    body_params: PredictionBody,
    path_params: PredictionVMPath = Depends(),
    db: Session = Depends(get_db),
):
    prediction_service = PredictionService(db=db)
    df = await run_in_threadpool(prediction_service.get_data, path_params, body_params)
    result_dict = await run_in_threadpool(prediction_service.predict, df, path_params, body_params)
    prediction_result = PredictionVMResult(
        ns_id=path_params.nsId,
        infra_id=path_params.infraId,
        node_id=path_params.nodeId,
        measurement=body_params.measurement,
        values=result_dict,
    )

    return ResBodyPredictionVMResult(data=prediction_result)


@router.get(
    path="/predictions/ns/{nsId}/infra/{infraId}/history",
    description=get_history_mci_description["api_description"],
    responses=get_history_mci_description["response"],
    response_model=ResBodyPredictionMCIHistory,
    operation_id="GetPredictionMCIHistory",
)
async def get_prediction_mci_history(
    path_params: GetHistoryMCIPath = Depends(), query_params: GetPredictionHistoryQuery = Depends()
):
    prediction_service = PredictionService()
    result_dict = await run_in_threadpool(prediction_service.get_prediction_history, path_params, query_params)

    prediction_history = PredictionMCIHistory(
        ns_id=path_params.nsId, infra_id=path_params.infraId, measurement=query_params.measurement, values=result_dict
    )

    return ResBodyPredictionMCIHistory(data=prediction_history)


@router.get(
    path="/predictions/ns/{nsId}/infra/{infraId}/node/{nodeId}/history",
    description=get_history_vm_description["api_description"],
    responses=get_history_vm_description["response"],
    response_model=ResBodyPredictionVMHistory,
    operation_id="GetPredictionVMHistory",
)
async def get_prediction_vm_history(
    path_params: GetHistoryVMPath = Depends(), query_params: GetPredictionHistoryQuery = Depends()
):
    prediction_service = PredictionService()
    result_dict = await run_in_threadpool(prediction_service.get_prediction_history, path_params, query_params)

    prediction_history = PredictionVMHistory(
        ns_id=path_params.nsId,
        infra_id=path_params.infraId,
        node_id=path_params.nodeId,
        measurement=query_params.measurement,
        values=result_dict,
    )

    return ResBodyPredictionVMHistory(data=prediction_history)
