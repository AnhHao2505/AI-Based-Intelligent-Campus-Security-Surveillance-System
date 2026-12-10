"""
G4 P3: đổi model YOLO đang chạy theo khoá "model" của config/system (đi qua runtime_config.apply_system_config_atomic).

Khoá "model" trong payload:
  {"source": "UPLOADED", "id": "<uuid>", "name": "...", "sha256": "<64 hex>", "format": "onnx",
   "class_policies": {"car": "ALERT", "dog": "LOG_ONLY"}}           # hoặc [{"class_name": "car", "policy": "ALERT"}]
  {"source": "BUILT_IN", "class_policies": {...}}                    # .pt gốc (settings.MODEL_YOLO_PATH)
Không có khoá "model" -> giữ nguyên model đang chạy.

Hai pha (để áp NGUYÊN KHỐI cùng các khoá khác):
  prepare(spec, pipelines)  chạy ở luồng áp cấu hình (không phải luồng xử lý frame): tải + kiểm sha256 + nạp HumanDetector
                            mới cho từng pipeline + chạy thử 1 khung. Lỗi -> ném ModelSwitchError, chưa đổi gì.
  commit()                  ghi model đang chạy + heartbeat, giao detector mới cho từng pipeline. Pipeline tự thay ở đầu frame
                            kế tiếp (VideoPipeline._apply_pending_detector_swap, dưới lock), reset tracker.
"""
import logging
import threading
from typing import Any, Callable, Dict, Iterable, List, Optional, Tuple

import numpy as np

from ..config import settings
from ..core import ai_profile
from ..core.human_detector import CLASS_POLICIES, PERSON_CLASS_NAME

logger = logging.getLogger(__name__)

SOURCE_BUILT_IN = "BUILT_IN"
SOURCE_UPLOADED = "UPLOADED"
_SOURCES = (SOURCE_BUILT_IN, SOURCE_UPLOADED)


class ModelSwitchError(Exception):
    """Không đổi được model; thông điệp đi vào apply_error dạng 'model: <thông điệp>'."""


# Model đang chạy (mọi pipeline mới tạo cũng đọc từ đây)
_state_lock = threading.Lock()
_active: Dict[str, Any] = {"source": SOURCE_BUILT_IN, "sha256": None, "path": None, "id": None, "class_policies": {}}


def _norm_policies(raw: Any) -> Tuple[Optional[Dict[str, str]], Optional[str]]:
    if raw is None:
        return {}, None
    items: List[Tuple[Any, Any]] = []
    if isinstance(raw, dict):
        items = list(raw.items())
    elif isinstance(raw, list):
        for entry in raw:
            if not isinstance(entry, dict):
                return None, f"class_policies chứa phần tử sai kiểu: {entry!r}"
            name = entry.get("class_name") or entry.get("className") or entry.get("name")
            items.append((name, entry.get("policy")))
    else:
        return None, f"class_policies không hợp lệ: {raw!r}"
    out: Dict[str, str] = {}
    for name, policy in items:
        if not isinstance(name, str) or not name.strip():
            return None, f"class_policies có tên lớp không hợp lệ: {name!r}"
        pol = str(policy or "").strip().upper()
        if pol not in CLASS_POLICIES:
            return None, f"class_policies['{name}'] không hợp lệ: {policy!r} (IGNORE | LOG_ONLY | ALERT)"
        key = name.strip().lower()
        if key == PERSON_CLASS_NAME:
            continue  # person luôn đi luồng hiện tại
        out[key] = pol
    return out, None


def parse_model_spec(raw: Any) -> Tuple[Optional[Dict[str, Any]], Optional[str]]:
    """Kiểm khoá "model" (chưa tải gì). Trả (spec chuẩn hoá, lỗi)."""
    from ..integration.model_artifacts import is_sha256_hex

    if not isinstance(raw, dict):
        return None, f"cần object, nhận {raw!r}"
    source = str(raw.get("source") or raw.get("type") or (SOURCE_UPLOADED if raw.get("sha256") else "")).strip().upper()
    if source not in _SOURCES:
        return None, f"source không hợp lệ: {raw.get('source')!r} (BUILT_IN | UPLOADED)"
    policies, pol_err = _norm_policies(raw.get("class_policies"))
    if pol_err:
        return None, pol_err
    spec: Dict[str, Any] = {"source": source, "class_policies": policies, "name": raw.get("name")}
    if source == SOURCE_UPLOADED:
        model_id = raw.get("id") or raw.get("model_id")
        if not model_id or not isinstance(model_id, (str, int)):
            return None, "thiếu id của model"
        sha = raw.get("sha256")
        if not is_sha256_hex(sha):
            return None, f"sha256 không hợp lệ: {sha!r}"
        fmt = str(raw.get("format") or "onnx").strip().lower()
        if fmt != "onnx":
            # .pt người dùng tải lên không bao giờ được nạp trong tiến trình ai-service, phải chuyển sang ONNX trước
            return None, f"chỉ chạy được model ONNX, nhận format {fmt!r}"
        spec.update({"id": str(model_id), "sha256": sha.lower(), "format": "onnx"})
    return spec, None


def active_model() -> Dict[str, Any]:
    with _state_lock:
        return {**_active, "class_policies": dict(_active["class_policies"])}


def active_detector_kwargs() -> Dict[str, Any]:
    """Tham số cho HumanDetector của pipeline MỚI tạo: model đang chạy + chính sách lớp."""
    with _state_lock:
        path = _active["path"] if _active["source"] == SOURCE_UPLOADED else None
        return {"model_path": path, "class_policies": dict(_active["class_policies"])}


def reset_for_tests() -> None:
    with _state_lock:
        _active.update({"source": SOURCE_BUILT_IN, "sha256": None, "path": None, "id": None, "class_policies": {}})


def _default_detector_factory(model_path: str, pipeline: Any, class_policies: Dict[str, str]) -> Any:
    from ..core.human_detector import HumanDetector

    old = getattr(pipeline, "human_detector", None)
    return HumanDetector(
        model_path=model_path,
        conf_threshold=float(getattr(old, "conf_threshold", settings.DEFAULT_DETECTION_CONFIDENCE)),
        device=getattr(old, "device", None),
        analysis_fps=getattr(old, "analysis_fps", None) or getattr(pipeline, "analysis_max_fps", None),
        class_policies=class_policies,
        register_info=False,
    )


def _warmup(detector: Any) -> None:
    """Chạy thử 1 khung (không đụng tracker): ONNX nạp session lười, lỗi graph lộ ra ở đây chứ không phải ở frame thật."""
    detect = getattr(detector, "detect", None)
    if callable(detect):
        detect(np.zeros((640, 640, 3), dtype=np.uint8))


def _unique_pipelines(pipelines: Iterable[Any]) -> List[Any]:
    out, seen = [], set()
    for p in pipelines:
        if p is not None and id(p) not in seen:
            seen.add(id(p))
            out.append(p)
    return out


def prepare(
    spec: Dict[str, Any],
    pipelines: Iterable[Any],
    detector_factory: Optional[Callable[[str, Any, Dict[str, str]], Any]] = None,
    resolve_path: Optional[Callable[[Dict[str, Any]], str]] = None,
) -> Optional[Callable[[], None]]:
    """
    Chuẩn bị đổi model. Trả hàm commit (gọi khi cả bộ cấu hình đã áp xong) hoặc None nếu không có gì đổi.
    Lỗi -> ModelSwitchError, model đang chạy giữ nguyên.
    """
    targets = _unique_pipelines(pipelines)
    current = active_model()
    policies = dict(spec.get("class_policies") or {})
    same_model = (
        (spec["source"] == SOURCE_BUILT_IN and current["source"] == SOURCE_BUILT_IN)
        or (spec["source"] == SOURCE_UPLOADED and current["source"] == SOURCE_UPLOADED
            and current["sha256"] == spec.get("sha256"))
    )

    if same_model:
        if policies == current["class_policies"]:
            return None

        def _commit_policies() -> None:
            with _state_lock:
                _active["class_policies"] = dict(policies)
            for p in targets:
                det = getattr(p, "human_detector", None)
                if det is not None and hasattr(det, "set_class_policies"):
                    det.set_class_policies(policies)
            logger.info(f"✅ [ModelSwitcher] Đổi chính sách lớp (không nạp lại model): {policies}")

        return _commit_policies

    # Cần nạp model khác
    if spec["source"] == SOURCE_UPLOADED:
        if resolve_path is None:
            from ..integration.model_artifacts import ModelJobError, ensure_cached_onnx
            try:
                path = ensure_cached_onnx(spec["id"], spec["sha256"])
            except ModelJobError as err:
                raise ModelSwitchError(err.message)
        else:
            path = resolve_path(spec)
    else:
        path = settings.MODEL_YOLO_PATH

    factory = detector_factory or _default_detector_factory
    prepared: List[Tuple[Any, Any]] = []
    try:
        for p in targets:
            det = factory(path, p, policies)
            _warmup(det)
            prepared.append((p, det))
    except ModelSwitchError:
        raise
    except Exception as err:
        raise ModelSwitchError(f"nạp model thất bại: {type(err).__name__}: {err}")

    label = spec.get("name") or (spec.get("sha256") or "")[:12] or spec["source"]

    def _commit_model() -> None:
        with _state_lock:
            _active.update({
                "source": spec["source"],
                "sha256": spec.get("sha256"),
                "path": path if spec["source"] == SOURCE_UPLOADED else None,
                "id": spec.get("id"),
                "class_policies": dict(policies),
            })
        try:
            ai_profile.register_model(path)
        except Exception as err:
            logger.warning(f"⚠️ [ModelSwitcher] Không ghi được thông tin model cho heartbeat: {err}")
        for p, det in prepared:
            if hasattr(p, "request_detector_swap"):
                p.request_detector_swap(det)
            else:
                p.human_detector = det
        logger.info(
            f"🔁 [ModelSwitcher] Đã đổi model YOLO sang [{label}] ({spec['source']}) cho {len(prepared)} pipeline; "
            "tracker reset ở frame kế tiếp"
        )

    return _commit_model
