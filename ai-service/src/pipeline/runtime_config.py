"""
Áp cấu hình runtime của AI do Backend gửi xuống (màn Cấu hình hệ thống, nhóm AI_CONFIG).
Một nơi duy nhất cho cả đường MQTT (campus/edge/config/system, EdgeMqttAgent) và đường REST
(/api/v1/system-config/ai-runtime), để hai đường không xử lý lệch nhau.

Khoảng giá trị hợp lệ (min/max) KHÔNG lặp lại ở đây: Backend đã kiểm theo min_value / max_value của bảng
system_configurations khi admin lưu (SystemConfigService.validateValue). AI chỉ chặn giá trị vô nghĩa
(không phải số, không dương, ngưỡng khớp mặt > 1) để không làm hỏng pipeline.

Giá trị hợp lệ được ghi vào settings (pipeline tạo sau đọc lại khi khởi tạo) và áp ngay cho pipeline mặc định
cùng mọi worker đang chạy, không cần khởi động lại.
"""
import logging
import math
import threading
from datetime import datetime
from typing import Any, Callable, Dict, Iterable, List, NamedTuple, Optional, Tuple

from ..config import settings
from ..core import ai_profile

logger = logging.getLogger(__name__)

_STARTUP_ANIMAL_DETECTION_CONFIDENCE = settings.ANIMAL_DETECTION_CONFIDENCE

# V150: 6 nguồn quyền hợp lệ cho AI_NIGHT_ALLOWED_ACCESS_SOURCES (khớp AccessSource trừ NONE).
VALID_NIGHT_ALLOWED_SOURCES: Tuple[str, ...] = (
    "ASSIGNED_PERSONNEL",
    "ACCESS_REQUEST",
    "GUEST_VISIT",
    "INCIDENT_RESPONSE",
    "ACCESS_LEVEL",
    "OPEN_EVENT",
)
_VALID_NIGHT_ALLOWED_SOURCES_SET = frozenset(VALID_NIGHT_ALLOWED_SOURCES)

# Khoá bật/tắt (bool) trong payload -> thuộc tính settings. Code đọc thẳng settings ở mỗi frame nên áp ngay.
# V178: "suspicious_motion_enabled" (V174) đã chuyển sang cài đặt phát hiện theo camera (mục detection của cấu hình
# camera); Backend cũ còn gửi khoá này thì coi là khoá lạ và bỏ qua.
BOOL_FIELDS: Dict[str, str] = {}


def _parse_bool(raw: Any) -> Optional[bool]:
    if isinstance(raw, bool):
        return raw
    if isinstance(raw, str) and raw.strip().lower() in ("true", "false"):
        return raw.strip().lower() == "true"
    return None

# Khoá trong payload -> (thuộc tính settings, đích áp lên pipeline đang chạy).
# Đích: ("engine", tên thuộc tính của FrameAnalysisEngine) | ("pipeline", tên thuộc tính của VideoPipeline)
#     | ("human_detector", tên thuộc tính của HumanDetector) | ("face_detector", tên thuộc tính của FaceDetector) | None
# (None: code đọc thẳng settings ở mỗi lần dùng, ví dụ ngưỡng khớp mặt, timeout / TTL check-entry).
RUNTIME_FIELDS: Dict[str, Tuple[str, Optional[Tuple[str, str]]]] = {
    "face_match_threshold": ("FACE_MATCH_THRESHOLD", None),
    # V195: ngưỡng chống giả mạo khuôn mặt; FaceLivenessChecker đọc thẳng settings mỗi lần chấm
    "liveness_model_threshold": ("FACE_LIVENESS_MODEL_THRESHOLD", None),
    # V201: thời gian tối đa CHỜ XÁC MINH khi mặt khớp nhưng quá nhỏ để kiểm tra người thật; pipeline / engine đọc thẳng settings
    "liveness_pending_max_seconds": ("FACE_LIVENESS_PENDING_MAX_SECONDS", None),
    "detection_confidence": ("DEFAULT_DETECTION_CONFIDENCE", ("human_detector", "conf_threshold")),
    "animal_detection_confidence": ("ANIMAL_DETECTION_CONFIDENCE", None),
    "face_confidence": ("DEFAULT_FACE_CONFIDENCE", ("face_detector", "score_threshold")),
    "max_inactive_seconds": ("DEFAULT_TRACK_MAX_INACTIVE_SECONDS", ("engine", "max_inactive_seconds")),
    "unknown_alert_cooldown": ("DEFAULT_UNKNOWN_ALERT_COOLDOWN_SECONDS", ("engine", "unknown_alert_cooldown")),
    "access_check_timeout_seconds": ("ACCESS_CHECK_TIMEOUT_SECONDS", None),
    "access_decision_cache_ttl": ("ACCESS_DECISION_CACHE_TTL", None),
    "access_deny_cache_ttl": ("ACCESS_DENY_CACHE_TTL", None),
    # V125: chính sách cảnh báo
    "identity_grace_seconds": ("ACCESS_RESOLUTION_GRACE_PERIOD_SECONDS", ("engine", "access_grace_period")),
    "unauthorized_alert_cooldown": ("DEFAULT_UNAUTHORIZED_ALERT_COOLDOWN_SECONDS", ("engine", "unauthorized_alert_cooldown")),
    "suspicious_motion_cooldown": ("SUSPICIOUS_MOTION_COOLDOWN_SECONDS", ("pipeline", "_suspicious_motion_cooldown")),
    "suspicious_motion_min_duration": ("SUSPICIOUS_MOTION_MIN_DURATION", ("pipeline", "suspicious_motion_min_duration")),
    # G1 (TH4): thời gian chờ xác nhận cảnh báo chuyển động lạ (YOLO thấy người trùng vùng chuyển động -> huỷ)
    "suspicious_motion_confirm_seconds": ("SUSPICIOUS_MOTION_CONFIRM_SECONDS", ("pipeline", "suspicious_motion_confirm_seconds")),
    # V126: thời hạn lưu trữ video ghi hình (giờ)
    "recording_retention_hours": ("RECORDING_RETENTION_HOURS", None),
    # V127 (origin/main): thời gian giữ thêm (hold) khi đang thấy mặt nhưng chưa khớp, trước khi chốt cảnh báo người lạ
    "identity_hold_seconds": ("ACCESS_RESOLUTION_HOLD_SECONDS", ("engine", "identity_hold_seconds")),
    # V128 (origin/main): khoảng cách tối thiểu giữa 2 cảnh báo người lạ trên cùng một camera
    "camera_unknown_min_interval": ("CAMERA_UNKNOWN_ALERT_MIN_INTERVAL_SECONDS", ("engine", "camera_unknown_min_interval")),
    # V130: độ trễ bắt đầu và kết thúc ghi hình sự cố an ninh
    "incident_start_delay_seconds": ("INCIDENT_RECORDING_START_DELAY_SECONDS", ("pipeline", "incident_start_delay_seconds")),
    "incident_no_detection_timeout_seconds": ("INCIDENT_RECORDING_NO_DETECTION_TIMEOUT_SECONDS", ("pipeline", "incident_no_detection_timeout_seconds")),
    # V131: thời lượng mỗi phân đoạn video ghi hình camera định kỳ (giây)
    "recording_segment_seconds": ("RECORDING_SEGMENT_SECONDS", None),
    # G4 / G1-a: thời gian giữ dấu đỏ "Mất dấu trước khi xác thực xong" trên AI View; visualizer đọc thẳng settings mỗi frame
    "unknown_marker_seconds": ("UNKNOWN_MARKER_SECONDS", None),
    # Tailgating (Co-Moving Wake & Shadow Tracking); TailgatingDetector đọc thẳng settings mỗi frame
    "tailgating_occlusion_ratio": ("AI_TAILGATING_OCCLUSION_RATIO", None),
    "tailgating_min_duration_seconds": ("AI_TAILGATING_MIN_DURATION_SECONDS", None),
    "tailgating_min_frames": ("AI_TAILGATING_MIN_FRAMES", None),
    "tailgating_reappear_seconds": ("AI_TAILGATING_REAPPEAR_SECONDS", None),
    "tailgating_reappear_radius_ratio": ("AI_TAILGATING_REAPPEAR_RADIUS_RATIO", None),
    "tailgating_cooldown_seconds": ("AI_TAILGATING_COOLDOWN_SECONDS", None),
    "tailgating_gap_tolerance_seconds": ("AI_TAILGATING_GAP_TOLERANCE_SECONDS", None),
    # G4 PA3: chờ khung trống người trước khi thay model (VideoPipeline đọc thẳng settings mỗi frame); 0 = thay ngay
    "model_swap_max_wait_seconds": ("AI_MODEL_SWAP_MAX_WAIT_SECONDS", None),
}


def _parse_night_allowed_sources(raw: Any) -> Tuple[Optional[List[str]], Optional[str]]:
    """Kiểm danh sách nguồn quyền miễn giờ giới nghiêm. Sai kiểu/rỗng/giá trị lạ -> báo lỗi để giữ nguyên giá trị cũ."""
    if not isinstance(raw, list):
        return None, f"night_allowed_access_sources không hợp lệ (cần danh sách): {raw!r}"
    if len(raw) == 0:
        return None, "night_allowed_access_sources không được rỗng"
    selected = set()
    for item in raw:
        if not isinstance(item, str):
            return None, f"night_allowed_access_sources chứa phần tử sai kiểu: {item!r}"
        token = item.strip().upper()
        if token not in _VALID_NIGHT_ALLOWED_SOURCES_SET:
            return None, f"night_allowed_access_sources chứa nguồn không hợp lệ: {item!r}"
        selected.add(token)
    ordered = [src for src in VALID_NIGHT_ALLOWED_SOURCES if src in selected]
    if not ordered:
        return None, "night_allowed_access_sources không được rỗng"
    return ordered, None


# Khoá số nhận 0 (không âm) thay vì bắt buộc dương. suspicious_motion_confirm_seconds có nhánh riêng [0, 3].
_ZERO_ALLOWED_KEYS = frozenset({
    "incident_start_delay_seconds",
    "incident_no_detection_timeout_seconds",
    "identity_grace_seconds",
    "identity_hold_seconds",
})
# G4 PA3: số nguyên giây chờ khung trống người trước khi thay model (0 = thay ngay), khớp min/max bên Backend
MODEL_SWAP_MAX_WAIT_RANGE = (0, 1800)


def _validate_runtime_config(data: Dict[str, Any]) -> Tuple[Dict[str, Any], List[Tuple[str, str]]]:
    """Kiểm các khoá runtime. Trả (giá trị dùng được, [(khoá, thông điệp lỗi)])."""
    values: Dict[str, Any] = {}
    errors: List[Tuple[str, str]] = []
    for key in RUNTIME_FIELDS:
        raw = data.get(key)
        if raw is None:
            continue
        if isinstance(raw, bool):
            errors.append((key, f"{key} không hợp lệ: {raw}"))
            continue
        try:
            val = float(raw)
        except (TypeError, ValueError):
            errors.append((key, f"{key} không hợp lệ: {raw}"))
            continue
        if key == "model_swap_max_wait_seconds":
            lo, hi = MODEL_SWAP_MAX_WAIT_RANGE
            if not math.isfinite(val) or val != int(val) or val < lo or val > hi:
                errors.append((key, f"{key}={raw} phải là số nguyên trong [{lo}, {hi}]"))
                continue
            values[key] = int(val)
            continue
        # Khoá được phép bằng 0: độ trễ sự cố (ghi hình ngay / ngắt ngay) và khoá AI Profile mà Backend cho min = 0
        # (ai_profile_param_specs V170 / V175 / V190): identity_grace_seconds 0 = đánh giá ngay, identity_hold_seconds 0 = chốt ngay.
        if key in _ZERO_ALLOWED_KEYS:
            if not math.isfinite(val) or val < 0:
                errors.append((key, f"{key}={raw} phải là số không âm (>= 0)"))
                continue
        elif key == "suspicious_motion_confirm_seconds":
            # G1 (TH4): 0 = phát ngay không chờ xác nhận; khoảng khớp min/max bên Backend
            if not math.isfinite(val) or val < 0 or val > 3:
                errors.append((key, f"{key}={raw} phải trong [0, 3]"))
                continue
        elif not math.isfinite(val) or val <= 0:
            errors.append((key, f"{key}={raw} phải là số dương"))
            continue
        if key == "liveness_model_threshold" and (val < 0.25 or val > 0.40):
            errors.append((key, f"{key}={raw} phải trong [0.25, 0.40]"))
            continue
        if key == "liveness_pending_max_seconds" and (val < 1.0 or val > 3.0):
            errors.append((key, f"{key}={raw} phải trong [1, 3]"))
            continue
        if key == "face_match_threshold" and (val < 0.50 or val > 0.65):
            errors.append((key, f"{key}={raw} phải trong [0.50, 0.65]"))
            continue
        if key in ("detection_confidence", "face_confidence") and (val < 0.30 or val > 0.65):
            errors.append((key, f"{key}={raw} phải trong [0.30, 0.65]"))
            continue
        if key == "animal_detection_confidence" and not 0.25 <= val <= 0.65:
            errors.append((key, f"{key}={raw} phải trong [0.25, 0.65]"))
            continue
        values[key] = val

    if "night_allowed_access_sources" in data and data.get("night_allowed_access_sources") is not None:
        parsed_sources, src_err = _parse_night_allowed_sources(data.get("night_allowed_access_sources"))
        if src_err:
            errors.append(("night_allowed_access_sources", src_err))
        elif parsed_sources:
            values["night_allowed_access_sources"] = parsed_sources

    for key in BOOL_FIELDS:
        raw = data.get(key)
        if raw is None:
            continue
        parsed = _parse_bool(raw)
        if parsed is None:
            errors.append((key, f"{key} không hợp lệ (cần true/false): {raw!r}"))
        else:
            values[key] = parsed

    return values, errors


def parse_runtime_config(data: Dict[str, Any]) -> Tuple[Dict[str, Any], List[str]]:
    """Lọc các khoá runtime có trong payload. Trả (giá trị dùng được, danh sách lỗi)."""
    values, errors = _validate_runtime_config(data)
    return values, [msg for _, msg in errors]


def _apply_to_pipeline(pipeline: Any, values: Dict[str, Any]) -> None:
    engine = getattr(pipeline, "analysis_engine", None)
    human_detector = getattr(pipeline, "human_detector", None)
    face_detector = getattr(pipeline, "face_detector", None)
    for key, val in values.items():
        if key not in RUNTIME_FIELDS:
            continue
        target = RUNTIME_FIELDS[key][1]
        if target is None:
            continue
        kind, attr = target
        if kind == "engine":
            obj = engine
        elif kind == "human_detector":
            obj = human_detector
        elif kind == "face_detector":
            obj = face_detector
        else:
            obj = pipeline
        if obj is not None:
            setattr(obj, attr, val)


def apply_runtime_config(
    data: Dict[str, Any],
    default_pipeline: Any = None,
    workers: Iterable[Any] = (),
) -> Tuple[Dict[str, Any], List[str]]:
    """Áp các khoá dùng được vào settings, pipeline mặc định và mọi worker. Khoá sai bị bỏ qua và ghi log."""
    values, errors = parse_runtime_config(data)
    for err in errors:
        logger.warning(f"⚠️ [RuntimeConfig] {err}, bỏ qua")
    # Version của backend cũ có thể thiếu ngưỡng. Dùng lại mặc định khởi động khi nhận version đó.
    if data.get("ai_profile_version") is not None and data.get("animal_detection_confidence") is None:
        values["animal_detection_confidence"] = _STARTUP_ANIMAL_DETECTION_CONFIDENCE
    if not values:
        return values, errors

    for key, val in values.items():
        if key == "night_allowed_access_sources":
            setattr(settings, "NIGHT_ALLOWED_ACCESS_SOURCES", list(val))
        elif key in BOOL_FIELDS:
            setattr(settings, BOOL_FIELDS[key], val)
        else:
            setattr(settings, RUNTIME_FIELDS[key][0], val)
    if default_pipeline is not None:
        _apply_to_pipeline(default_pipeline, values)

    seg_seconds = values.get("recording_segment_seconds")
    for worker in list(workers):
        pipeline = getattr(worker, "pipeline", None)
        if pipeline is not None:
            _apply_to_pipeline(pipeline, values)
        recorder = getattr(worker, "recorder", None)
        if recorder is not None and seg_seconds is not None:
            try:
                recorder.set_segment_seconds(int(seg_seconds))
            except Exception as rec_err:
                logger.warning(f"⚠️ [RuntimeConfig] Không thể cập nhật recorder worker: {rec_err}")

    logger.info(f"✅ [RuntimeConfig] Đã áp cấu hình runtime AI: {values}")
    return values, errors


# ----------------------------------------------------------------------
# G4: áp cấu hình NGUYÊN KHỐI cho đường MQTT (campus/edge/config/system) kèm ai_profile_version
# ----------------------------------------------------------------------
_TIME_FORMATS = ("%H:%M", "%H:%M:%S")


def _is_valid_clock_time(raw: Any) -> bool:
    if not isinstance(raw, str):
        return False
    text = raw.strip()
    for fmt in _TIME_FORMATS:
        try:
            datetime.strptime(text, fmt)
            return True
        except ValueError:
            continue
    return False


def _validate_after_hours(data: Dict[str, Any]) -> List[Tuple[str, str]]:
    """after_hour_start / after_hour_end: đúng giờ HH:MM(:SS) và không trùng nhau (trùng = tắt bảo vệ ngoài giờ)."""
    errors: List[Tuple[str, str]] = []
    for key in ("after_hour_start", "after_hour_end"):
        raw = data.get(key)
        if raw is None or raw == "":
            continue
        if not _is_valid_clock_time(raw):
            errors.append((key, f"{key} không hợp lệ (cần HH:MM hoặc HH:MM:SS): {raw!r}"))
    if not errors:
        start, end = data.get("after_hour_start"), data.get("after_hour_end")
        if start and end and str(start).strip() == str(end).strip():
            errors.append(("after_hour_end", f"after_hour_end trùng after_hour_start ({start}), sẽ tắt bảo vệ ngoài giờ"))
    return errors


def parse_profile_version(data: Dict[str, Any]) -> Tuple[Optional[int], Optional[Tuple[str, str]]]:
    """ai_profile_version: số nguyên không âm. Không có khoá -> (None, None). Sai -> (None, (khoá, lỗi))."""
    raw = data.get("ai_profile_version")
    if raw is None:
        return None, None
    bad = ("ai_profile_version", f"ai_profile_version không hợp lệ (cần số nguyên không âm): {raw!r}")
    if isinstance(raw, bool):
        return None, bad
    if isinstance(raw, int):
        val = raw
    elif isinstance(raw, float) and math.isfinite(raw) and raw.is_integer():
        val = int(raw)
    else:
        return None, bad
    if val < 0:
        return None, bad
    return val, None


class SystemConfigCheck(NamedTuple):
    values: Dict[str, Any]                 # khoá runtime đã kiểm (cùng dạng parse_runtime_config)
    version: Optional[int]                 # ai_profile_version trong payload, None nếu backend cũ không gửi
    errors: List[Tuple[str, str]]          # [(khoá, thông điệp)], rỗng = hợp lệ
    model: Optional[Dict[str, Any]] = None  # G4 P3: khoá "model" đã chuẩn hoá (model_switcher.parse_model_spec), None = không đổi

    @property
    def ok(self) -> bool:
        return not self.errors


# Khoá payload AI hiểu ngoài RUNTIME_FIELDS / BOOL_FIELDS. Khoá khác (backend mới hơn AI) bị bỏ qua, không làm hỏng cả bộ.
_OTHER_KNOWN_SYSTEM_KEYS = frozenset({
    "night_allowed_access_sources",
    "after_hour_start",
    "after_hour_end",
    "ai_profile_version",
    "model",
})


def _log_unknown_keys(data: Dict[str, Any]) -> None:
    unknown = sorted(
        str(k) for k in data
        if k not in RUNTIME_FIELDS and k not in BOOL_FIELDS and k not in _OTHER_KNOWN_SYSTEM_KEYS
    )
    if unknown:
        logger.debug(f"[RuntimeConfig] Bỏ qua khoá cấu hình AI chưa hỗ trợ: {unknown}")


def validate_system_config(data: Dict[str, Any]) -> SystemConfigCheck:
    """
    Kiểm MỌI khoá của payload cấu hình hệ thống (kiểu, khoảng cơ bản, giờ ngoài giờ, phiên bản) mà chưa áp gì.
    Khoá lạ (không có trong RUNTIME_FIELDS / BOOL_FIELDS / khoá đã biết) bị bỏ qua + log debug, không làm cả bộ bị từ chối.
    """
    _log_unknown_keys(data)
    values, errors = _validate_runtime_config(data)
    errors.extend(_validate_after_hours(data))
    version, version_err = parse_profile_version(data)
    if version_err:
        errors.append(version_err)
    model_spec = None
    if data.get("model") is not None:
        from .model_switcher import parse_model_spec
        model_spec, model_err = parse_model_spec(data.get("model"))
        if model_err:
            errors.append(("model", model_err))
    return SystemConfigCheck(values, version, errors, model_spec)


def format_apply_error(key: str, message: str) -> str:
    """'<khoá>: <lý do>' từ thông điệp lỗi (bỏ tiền tố khoá lặp lại ở đầu thông điệp)."""
    reason = message[len(key):].lstrip(" =:") if message.startswith(key) else message
    return f"{key}: {reason}"


def reject_system_config(check: SystemConfigCheck) -> str:
    """Payload sai: giữ nguyên cấu hình + running_profile_version, chỉ ghi apply_error (khoá lỗi đầu tiên). Trả apply_error."""
    key, message = check.errors[0]
    error = format_apply_error(key, message)
    ai_profile.set_apply_error(error)
    for err_key, err_msg in check.errors:
        logger.warning(f"⚠️ [RuntimeConfig] Từ chối cả bộ cấu hình, không áp khoá nào: {err_msg}")
    return error


def commit_system_config(check: SystemConfigCheck) -> None:
    """Payload hợp lệ và đã áp xong: running_profile_version = ai_profile_version (None nếu backend cũ), apply_error = None."""
    ai_profile.set_profile_state(check.version, None)


# MQTT và HTTP có thể áp cùng lúc: một lần áp (kiểm -> áp -> ghi version) không được xen với lần khác
_SYSTEM_CONFIG_APPLY_LOCK = threading.Lock()


def apply_system_config_atomic(
    data: Dict[str, Any],
    apply_fn: Callable[[], None],
    model_prepare: Optional[Callable[[Dict[str, Any]], Optional[Callable[[], Optional[str]]]]] = None,
) -> SystemConfigCheck:
    """
    Đường áp cấu hình dùng chung cho MQTT (EdgeMqttAgent) và HTTP (/api/v1/system-config/ai-runtime):
    kiểm NGUYÊN KHỐI -> sai: không áp khoá nào, giữ version cũ, ghi apply_error; đúng: gọi apply_fn,
    lỗi khi áp -> apply_error "apply: ..." rồi ném lại; xong -> running_profile_version = ai_profile_version, apply_error = None.
    G4 P3: có khoá "model" và model_prepare -> nạp model mới TRƯỚC khi áp khoá nào (chậm, có thể lỗi); lỗi -> không áp
    gì, giữ model + version cũ, apply_error "model: ..."; được -> áp các khoá rồi mới đổi model (hàm commit model_prepare trả).
    Hàm commit trả câu lỗi (camera tạo trong lúc đổi model không nạp được model mới) -> version vẫn ghi, apply_error
    "model: <câu lỗi>".
    Trả SystemConfigCheck để caller biết kết quả (check.ok).
    """
    with _SYSTEM_CONFIG_APPLY_LOCK:
        check = validate_system_config(data)
        if not check.ok:
            reject_system_config(check)
            return check
        commit_model: Optional[Callable[[], Optional[str]]] = None
        if check.model is not None and model_prepare is not None:
            try:
                commit_model = model_prepare(check.model)
            except Exception as e:
                failed = check._replace(errors=[("model", str(e))])
                ai_profile.set_apply_error(format_apply_error("model", str(e)))
                logger.warning(f"⚠️ [RuntimeConfig] Không đổi được model, giữ model + cấu hình cũ: {e}")
                return failed
        try:
            apply_fn()
        except Exception as e:
            ai_profile.set_apply_error(f"apply: {e}")
            raise
        commit_error = commit_model() if commit_model is not None else None
        if commit_model is None and model_prepare is not None:
            # G4 H1': không có gì để đổi model nhưng còn camera chưa thay được model hiện hành -> giữ lỗi của nó
            from .model_switcher import pending_load_error
            commit_error = pending_load_error()
        commit_system_config(check)
        if commit_error:
            ai_profile.set_apply_error(format_apply_error("model", str(commit_error)))
            logger.warning(f"⚠️ [RuntimeConfig] Đã áp version {check.version} nhưng có camera chưa đổi model: {commit_error}")
        return check


def current_runtime_config() -> Dict[str, Any]:
    """Giá trị AI đang dùng cho mọi khoá runtime (đọc từ settings)."""
    result: Dict[str, Any] = {key: getattr(settings, attr) for key, (attr, _) in RUNTIME_FIELDS.items()}
    result["night_allowed_access_sources"] = list(settings.NIGHT_ALLOWED_ACCESS_SOURCES)
    for key, attr in BOOL_FIELDS.items():
        result[key] = bool(getattr(settings, attr, False))
    return result
