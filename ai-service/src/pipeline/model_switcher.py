"""
G4 P3: đổi model YOLO đang chạy theo khoá "model" của config/system (đi qua runtime_config.apply_system_config_atomic).

Khoá "model" trong payload (Backend AiProfileService.modelPayloadOf, gửi trong MỌI lần cấu hình):
  {"id": "<uuid>", "name": "...", "sha256": "<64 hex>", "format": "onnx", "built_in": false, "imgsz": 640,
   "class_policies": [{"class_name": "person", "action": "EVALUATE_ACCESS"}, {"class_name": "dog", "action": "ALERT"}]}
  {"id": "<uuid>", "name": "yolo26n", "sha256": null, "format": "pt", "built_in": true, "class_policies": [...]}
built_in = true  -> chạy settings.MODEL_YOLO_PATH như cũ, không kiểm format / sha256, chính sách lớp sai thì bỏ qua (log).
built_in = false -> kiểm chặt: format "onnx", sha256 64 hex, chính sách hợp lệ; sai -> từ chối cả bộ cấu hình.
Không có khoá "model" -> giữ nguyên model đang chạy.

Hai pha (để áp NGUYÊN KHỐI cùng các khoá khác):
  prepare(spec, pipelines)  chạy ở luồng áp cấu hình (không phải luồng xử lý frame): tải + kiểm sha256 + nạp HumanDetector
                            mới cho từng pipeline + chạy thử 1 khung. Lỗi -> ném ModelSwitchError, chưa đổi gì.
  commit()                  giao detector mới cho từng pipeline. Pipeline ảnh lẻ thay ngay trong commit; pipeline luồng
                            thay ở đầu frame khi đủ điều kiện. Heartbeat báo SHA mới sau khi thay xong.
"""
import logging
import threading
import weakref
from typing import Any, Callable, Dict, Iterable, List, Optional, Tuple

import numpy as np

from ..config import settings
from ..core import ai_profile
from ..core.human_detector import CLASS_POLICIES, PERSON_CLASS_NAME

logger = logging.getLogger(__name__)

SOURCE_BUILT_IN = "BUILT_IN"
SOURCE_UPLOADED = "UPLOADED"


class ModelSwitchError(Exception):
    """Không đổi được model; thông điệp đi vào apply_error dạng 'model: <thông điệp>'."""


# Hành động của lớp person trong class_policies (Backend bắt buộc); person luôn đi luồng nhận diện / kiểm quyền hiện tại
PERSON_ACTION = "EVALUATE_ACCESS"

# Model đang chạy (mọi pipeline mới tạo cũng đọc từ đây)
_state_lock = threading.Lock()
_active: Dict[str, Any] = {"source": SOURCE_BUILT_IN, "sha256": None, "path": None, "id": None, "class_policies": {},
                           "imgsz": None}
# Mỗi lần commit đổi model tăng 1. Pipeline ghi thế hệ model nó đang giữ (_model_generation) khi tạo / khi được giao
# detector mới; pipeline tạo trong lúc đổi model (chưa có trong danh sách prepare) được nạp bù ở commit.
_generation = 0
_registry: "weakref.WeakSet[Any]" = weakref.WeakSet()
# G4 PA3: pipeline đã được giao model của lần commit gần nhất nhưng chưa thay thật (chờ khung trống người).
# Heartbeat chỉ báo model mới khi tập này rỗng. "commit" giữ chỗ trong lúc commit còn đang giao detector.
_waiting: Dict[str, Any] = {"generation": 0, "remaining": set(), "path": None, "pipelines": {}, "sha256": None}
_report_listener: Optional[Callable[[], None]] = None
# G4 H1: camera nạp model hiện hành lỗi -> lỗi giữ trong apply_error tới khi CHÍNH camera đó thay detector thật.
# token -> (weakref pipeline, thông điệp). _reported_error = apply_error switcher đã trả cho lần áp gần nhất.
_load_errors: Dict[int, Tuple[Any, str]] = {}
_reported_error: Dict[str, Optional[str]] = {"text": None}


def owns_model_report() -> bool:
    """
    G4 PA3: đã có lần đổi model -> chỉ switcher ghi SHA vào heartbeat (khi mọi pipeline đã thay thật).
    Pipeline tạo sau đó không được tự ghi lúc nạp detector (HumanDetector register_info), kẻo báo SHA mới sớm.
    """
    with _state_lock:
        return _generation > 0


def set_model_report_listener(listener: Optional[Callable[[], None]]) -> None:
    """EdgeMqttAgent đăng ký: gửi heartbeat ngay khi model mới đã chạy thật trên mọi pipeline."""
    global _report_listener
    _report_listener = listener


def _report_model(path: str, generation: int, sha256: Optional[str]) -> None:
    try:
        ai_profile.register_model(path, generation=generation, sha256=sha256)
    except Exception as err:
        logger.warning(f"⚠️ [ModelSwitcher] Không ghi được thông tin model cho heartbeat: {err}")
        return
    listener = _report_listener
    if listener is not None:
        try:
            listener()
        except Exception as err:
            logger.warning(f"⚠️ [ModelSwitcher] Không gửi được heartbeat sau khi thay model: {err}")


def _record_load_error(pipeline: Any, message: str) -> None:
    with _state_lock:
        _load_errors[id(pipeline)] = (weakref.ref(pipeline), message)
        # H1': camera chưa chạy được model hiện hành giữ heartbeat ở SHA cũ (như pipeline đang chờ thay) tới khi
        # chính nó thay thật; camera dừng / mất kết nối vẫn được bỏ khỏi tập chờ như thường
        if _waiting["path"] is not None:
            _waiting["remaining"].add(id(pipeline))
            _waiting["pipelines"][id(pipeline)] = weakref.ref(pipeline)


def _load_error_text() -> Optional[str]:
    """Lỗi nạp model của các camera còn sống (chưa thay được model hiện hành), nối bằng '; '. None = không có."""
    with _state_lock:
        for token, (ref, _) in list(_load_errors.items()):
            if ref() is None:
                del _load_errors[token]
        messages = [msg for _, msg in _load_errors.values()]
    text = "; ".join(messages) or None
    _reported_error["text"] = f"model: {text}" if text else None   # như runtime_config.format_apply_error("model", ...)
    return text


def _load_error_resolved(token: int) -> None:
    """Detector của camera từng nạp lỗi đã thay thật: bỏ lỗi của nó; apply_error do switcher đặt thì tính lại."""
    with _state_lock:
        if _load_errors.pop(token, None) is None:
            return
    previous = _reported_error["text"]
    text = _load_error_text()
    if previous is not None and ai_profile.get_apply_error() == previous:
        ai_profile.set_apply_error(_reported_error["text"])
        logger.info(f"✅ [ModelSwitcher] Camera từng nạp lỗi đã chạy model mới; apply_error -> {text!r}")


# G4 H3: EdgeMqttAgent cho biết pipeline có thuộc worker đang mất kết nối không (heartbeat báo connected=false)
_offline_checker: Optional[Callable[[Any], bool]] = None


def set_pipeline_offline_checker(checker: Optional[Callable[[Any], bool]]) -> None:
    global _offline_checker
    _offline_checker = checker


def _prune_offline() -> None:
    """
    Bỏ pipeline của worker mất kết nối khỏi tập chờ (giống pipeline đã dừng): không có frame thì không bao giờ gặp khung
    trống người. Đánh dấu để nó thay model ngay ở frame đầu tiên khi có frame lại. Kiểm ngoài _state_lock (checker lấy
    lock của EdgeMqttAgent).
    """
    checker = _offline_checker
    if checker is None:
        return
    with _state_lock:
        generation = _waiting["generation"]
        candidates = [(t, ref) for t, ref in _waiting["pipelines"].items() if t in _waiting["remaining"]]
    offline = []
    for token, ref in candidates:
        p = ref()
        try:
            if p is not None and checker(p):
                offline.append((token, p))
        except Exception as err:
            logger.debug(f"[ModelSwitcher] Không kiểm được kết nối pipeline: {err}")
    if not offline:
        return
    with _state_lock:
        if _waiting["generation"] != generation:
            return
        for token, p in offline:
            _waiting["remaining"].discard(token)
            p._model_swap_on_next_frame = True
            logger.info(f"ℹ️ [ModelSwitcher] Camera {getattr(p, 'camera_code', '?')} mất kết nối: không chờ thay model, "
                        f"thay ở frame đầu tiên khi có frame lại")


def _swap_pending(pipelines: Iterable[Any]) -> bool:
    """G4 H1': còn camera lỗi nạp model, hoặc pipeline luồng (còn chạy) đã được giao detector nhưng chưa thay thật."""
    with _state_lock:
        if any(ref() is not None for ref, _ in _load_errors.values()):
            return True
    return any(
        getattr(p, "_pending_detector", None) is not None
        and not getattr(p, "_model_swap_immediate", False)
        and not _pipeline_stopped(p)
        for p in pipelines
    )


def pending_load_error() -> Optional[str]:
    """G4 H1': lỗi nạp model còn treo (camera chưa thay được model hiện hành); None = không có."""
    return _load_error_text()


def _pipeline_stopped(pipeline: Any) -> bool:
    """Pipeline đã bị thu hồi hoặc đã stop(): VideoPipeline.stop() đặt io_executor = None (__init__ luôn tạo)."""
    return pipeline is None or getattr(pipeline, "io_executor", True) is None


def _take_ready_path_locked() -> Optional[Tuple[str, int, Optional[str]]]:
    """Bỏ pipeline đã dừng khỏi danh sách chờ (không bao giờ thay nữa); hết chờ thì trả path để báo heartbeat."""
    for token, ref in list(_waiting["pipelines"].items()):
        if token in _waiting["remaining"] and _pipeline_stopped(ref()):
            _waiting["remaining"].discard(token)
            logger.info(f"ℹ️ [ModelSwitcher] Pipeline {getattr(ref(), 'camera_code', '?')} đã dừng: "
                        f"không chờ thay model ở camera này")
    if _waiting["remaining"] or _waiting["path"] is None:
        return None
    path, _waiting["path"] = _waiting["path"], None
    _waiting["pipelines"] = {}
    return path, _waiting["generation"], _waiting.get("sha256")   # H2: ghi SHA kèm thế hệ, SHA của Backend


def _waiting_done(generation: int, token: Any) -> None:
    """Một pipeline đã thay thật (hoặc commit giao xong): hết chờ thì ghi model vào heartbeat."""
    with _state_lock:
        if _waiting["generation"] != generation:
            return   # đã có lần đổi model mới hơn
        _waiting["remaining"].discard(token)
    _prune_offline()   # H3
    with _state_lock:
        if _waiting["generation"] != generation:
            return
        ready = _take_ready_path_locked()
    if ready is None:
        return
    logger.info(f"📡 [ModelSwitcher] Mọi pipeline đang chạy đã dùng model mới, báo heartbeat: {ready[0]}")
    _report_model(*ready)


def refresh_model_report() -> None:
    """
    Gọi khi dựng heartbeat: pipeline cuối cùng đang chờ có thể đã dừng sau lần thay gần nhất (không còn sự kiện
    thay nào gọi _waiting_done). Chỉ ghi model vào ai_profile, không gửi heartbeat (heartbeat đang được dựng).
    """
    _prune_offline()   # H3: camera mất kết nối cũng không giữ heartbeat ở SHA cũ
    with _state_lock:
        ready = _take_ready_path_locked()
    if ready is None:
        return
    path, generation, sha256 = ready
    logger.info(f"📡 [ModelSwitcher] Các pipeline còn chờ đã dừng, báo heartbeat model mới: {path}")
    try:
        ai_profile.register_model(path, generation=generation, sha256=sha256)
    except Exception as err:
        logger.warning(f"⚠️ [ModelSwitcher] Không ghi được thông tin model cho heartbeat: {err}")


def _norm_policies(raw: Any, strict: bool = True) -> Tuple[Optional[Dict[str, str]], Optional[str]]:
    """
    class_policies -> {tên lớp: IGNORE | LOG_ONLY | ALERT} (không có person); lớp có min_conf ->
    {tên lớp: {"action": ..., "min_conf": số}}. Nhận list [{class_name, action, min_conf?}] của
    Backend (chấp nhận thêm khoá policy / className và dạng dict {tên: hành động}).
    strict=False (model dựng sẵn): mục sai bị bỏ qua kèm log, không lỗi.
    """
    if raw is None:
        return {}, None
    items: List[Tuple[Any, Any]] = []
    if isinstance(raw, dict):
        items = list(raw.items())
    elif isinstance(raw, list):
        for entry in raw:
            if not isinstance(entry, dict):
                if strict:
                    return None, f"class_policies chứa phần tử sai kiểu: {entry!r}"
                logger.warning(f"⚠️ [ModelSwitcher] Bỏ qua chính sách lớp sai kiểu: {entry!r}")
                continue
            name = entry.get("class_name") or entry.get("className") or entry.get("name")
            action = entry.get("action") if entry.get("action") is not None else entry.get("policy")
            min_conf = entry.get("min_conf") if entry.get("min_conf") is not None else entry.get("minConf")
            items.append((name, action if min_conf is None else {"action": action, "min_conf": min_conf}))
    else:
        if strict:
            return None, f"class_policies không hợp lệ: {raw!r}"
        logger.warning(f"⚠️ [ModelSwitcher] Bỏ qua class_policies không hợp lệ: {raw!r}")
        return {}, None
    out: Dict[str, Any] = {}
    for name, policy in items:
        problem = None
        min_conf = None
        if isinstance(policy, dict):
            # Có ngưỡng riêng của lớp: {"action": ..., "min_conf": ...}
            raw_conf = policy.get("min_conf")
            policy = policy.get("action")
            try:
                min_conf = float(raw_conf)
            except (TypeError, ValueError):
                min_conf = None
            if min_conf is None or not 0.0 < min_conf <= 1.0:
                problem = f"class_policies['{name}'] có min_conf không hợp lệ: {raw_conf!r}"
                min_conf = None
        pol = str(policy or "").strip().upper()
        if not isinstance(name, str) or not name.strip():
            problem = f"class_policies có tên lớp không hợp lệ: {name!r}"
        elif name.strip().lower() == PERSON_CLASS_NAME:
            if pol != PERSON_ACTION:
                problem = f"class_policies['{name}'] phải là {PERSON_ACTION}, nhận {policy!r}"
            else:
                continue  # person luôn đi luồng hiện tại
        elif pol not in CLASS_POLICIES:
            problem = f"class_policies['{name}'] không hợp lệ: {policy!r} (IGNORE | LOG_ONLY | ALERT)"
        if problem:
            if strict:
                return None, problem
            logger.warning(f"⚠️ [ModelSwitcher] Model dựng sẵn: bỏ qua {problem}")
            continue
        # Không có ngưỡng riêng: giữ dạng chuỗi như cũ; có ngưỡng: {"action", "min_conf"} (HumanDetector đọc cả hai dạng)
        out[name.strip().lower()] = pol if min_conf is None else {"action": pol, "min_conf": min_conf}
    return out, None


def _is_built_in(raw: Dict[str, Any]) -> bool:
    flag = raw.get("built_in")
    if flag is not None:
        return flag is True or str(flag).strip().lower() == "true"
    # Dạng cũ (trước hợp đồng Backend): source / type
    return str(raw.get("source") or raw.get("type") or "").strip().upper() == SOURCE_BUILT_IN


def parse_model_spec(raw: Any) -> Tuple[Optional[Dict[str, Any]], Optional[str]]:
    """Kiểm khoá "model" (chưa tải gì). Trả (spec chuẩn hoá, lỗi)."""
    from ..integration.model_artifacts import is_sha256_hex

    if not isinstance(raw, dict):
        return None, f"cần object, nhận {raw!r}"
    if _is_built_in(raw):
        # Model dựng sẵn: chạy settings.MODEL_YOLO_PATH như cũ; format "pt", sha256 có thể null -> không kiểm
        policies, _ = _norm_policies(raw.get("class_policies"), strict=False)
        return {"source": SOURCE_BUILT_IN, "class_policies": policies, "name": raw.get("name")}, None

    policies, pol_err = _norm_policies(raw.get("class_policies"), strict=True)
    if pol_err:
        return None, pol_err
    model_id = raw.get("id") or raw.get("model_id")
    if not model_id or not isinstance(model_id, (str, int)):
        return None, "thiếu id của model"
    sha = raw.get("sha256")
    if not is_sha256_hex(sha):
        return None, f"sha256 không hợp lệ: {sha!r}"
    fmt = str(raw.get("format") or "").strip().lower()
    if fmt != "onnx":
        # .pt người dùng tải lên không bao giờ được nạp trong tiến trình ai-service, phải chuyển sang ONNX trước
        return None, f"chỉ chạy được model ONNX, nhận format {fmt!r}"
    # G4 E1: imgsz của version (theo model) dùng cho track / predict / chạy thử; thiếu -> mặc định của ultralytics
    imgsz = raw.get("imgsz")
    if imgsz is not None and (isinstance(imgsz, bool) or not isinstance(imgsz, int) or imgsz <= 0):
        return None, f"imgsz không hợp lệ: {imgsz!r}"
    return {"source": SOURCE_UPLOADED, "class_policies": policies, "name": raw.get("name"),
            "id": str(model_id), "sha256": sha.lower(), "format": "onnx", "imgsz": imgsz}, None


def active_model() -> Dict[str, Any]:
    with _state_lock:
        return {**_active, "class_policies": dict(_active["class_policies"])}


def active_detector_kwargs(pipeline: Any = None) -> Dict[str, Any]:
    """
    Tham số cho HumanDetector của pipeline MỚI tạo: model đang có hiệu lực (sau commit gần nhất) + chính sách lớp.
    Có pipeline -> ghi pipeline vào danh sách (cùng lock với commit): nếu commit đổi model chạy xen giữa lúc pipeline
    đang dựng detector cũ, commit sẽ nạp bù detector mới cho pipeline đó.
    """
    with _state_lock:
        path = _active["path"] if _active["source"] == SOURCE_UPLOADED else None
        if pipeline is not None:
            _registry.add(pipeline)
            pipeline._model_generation = _generation
        kwargs = {"model_path": path, "class_policies": dict(_active["class_policies"])}
        if _active["source"] == SOURCE_UPLOADED and _active.get("imgsz"):
            kwargs["imgsz"] = _active["imgsz"]
        return kwargs


def reset_for_tests() -> None:
    global _generation
    with _state_lock:
        _active.update({"source": SOURCE_BUILT_IN, "sha256": None, "path": None, "id": None, "class_policies": {},
                        "imgsz": None})
        _generation = 0
        _registry.clear()
        _waiting.update({"generation": 0, "remaining": set(), "path": None, "pipelines": {}, "sha256": None})
        _load_errors.clear()
    _reported_error["text"] = None
    set_model_report_listener(None)
    set_pipeline_offline_checker(None)


def _default_detector_factory(model_path: str, pipeline: Any, class_policies: Dict[str, str],
                              imgsz: Optional[int] = None) -> Any:
    from ..core.human_detector import HumanDetector

    old = getattr(pipeline, "human_detector", None)
    return HumanDetector(
        model_path=model_path,
        conf_threshold=float(getattr(old, "conf_threshold", settings.DEFAULT_DETECTION_CONFIDENCE)),
        device=getattr(old, "device", None),
        analysis_fps=getattr(old, "analysis_fps", None) or getattr(pipeline, "analysis_max_fps", None),
        class_policies=class_policies,
        register_info=False,
        imgsz=imgsz,
    )


def _warmup(detector: Any) -> None:
    """Chạy thử 1 khung (không đụng tracker): ONNX nạp session lười, lỗi graph lộ ra ở đây chứ không phải ở frame thật."""
    detect = getattr(detector, "detect", None)
    if callable(detect):
        size = int(getattr(detector, "imgsz", None) or 640)   # G4 E1: chạy thử đúng kích thước ảnh vào của model
        detect(np.zeros((size, size, 3), dtype=np.uint8))


def _hand_over(pipeline: Any, detector: Any, generation: int) -> None:
    """Giao detector cho pipeline. Chỉ VideoPipeline._apply_pending_detector_swap gán human_detector (một điểm thay)."""
    pipeline._model_generation = generation
    token = id(pipeline)
    with _state_lock:
        if _waiting["generation"] == generation:
            _waiting["remaining"].add(token)
            _waiting["pipelines"][token] = weakref.ref(pipeline)

    def _on_swapped() -> None:
        _load_error_resolved(token)          # H1: xoá lỗi của camera này trước khi báo heartbeat
        _waiting_done(generation, token)

    pipeline.request_detector_swap(detector, on_swapped=_on_swapped)
    if getattr(pipeline, "_model_swap_immediate", False):
        pipeline._apply_pending_detector_swap()


def _unique_pipelines(pipelines: Iterable[Any]) -> List[Any]:
    out, seen = [], set()
    for p in pipelines:
        if p is not None and id(p) not in seen:
            seen.add(id(p))
            out.append(p)
    return out


def _reload_stale(
    stale: List[Any],
    current: Dict[str, Any],
    policies: Dict[str, str],
    detector_factory: Optional[Callable[..., Any]],
) -> Tuple[List[Tuple[Any, Any]], List[str]]:
    """Nạp model hiện hành cho pipeline chưa chạy nó. Lỗi không chặn cả bộ: trả về để đặt lại apply_error."""
    if not stale:
        return [], []
    factory = detector_factory or _default_detector_factory
    path = current["path"] if current["source"] == SOURCE_UPLOADED else settings.MODEL_YOLO_PATH
    imgsz = current.get("imgsz") if current["source"] == SOURCE_UPLOADED else None
    retried: List[Tuple[Any, Any]] = []
    errors: List[str] = []
    for p in stale:
        try:
            det = factory(path, p, policies, imgsz=imgsz) if imgsz else factory(path, p, policies)
            _warmup(det)
        except Exception as err:
            code = getattr(p, "camera_code", "?")
            logger.error(f"❌ [ModelSwitcher] Pipeline {code}: nạp lại model hiện hành vẫn lỗi "
                         f"({type(err).__name__}: {err}), vẫn chạy model cũ")
            errors.append(f"camera {code} không nạp được model mới ({type(err).__name__}: {err})")
            _record_load_error(p, errors[-1])
            continue
        retried.append((p, det))   # lỗi cũ của camera này giữ nguyên tới khi nó thay detector thật
    return retried, errors


def prepare(
    spec: Dict[str, Any],
    pipelines: Iterable[Any],
    detector_factory: Optional[Callable[[str, Any, Dict[str, str]], Any]] = None,
    resolve_path: Optional[Callable[[Dict[str, Any]], str]] = None,
) -> Optional[Callable[[], Optional[str]]]:
    """
    Chuẩn bị đổi model. Trả hàm commit (gọi khi cả bộ cấu hình đã áp xong) hoặc None nếu không có gì đổi.
    Lỗi -> ModelSwitchError, model đang chạy giữ nguyên.
    """
    with _state_lock:
        registered = list(_registry)
    targets = _unique_pipelines(list(pipelines) + registered)
    current = active_model()
    policies = dict(spec.get("class_policies") or {})
    same_model = (
        (spec["source"] == SOURCE_BUILT_IN and current["source"] == SOURCE_BUILT_IN)
        or (spec["source"] == SOURCE_UPLOADED and current["source"] == SOURCE_UPLOADED
            and current["sha256"] == spec.get("sha256") and current.get("imgsz") == spec.get("imgsz"))
    )

    if same_model:
        # Pipeline chưa chạy model hiện hành (lần đổi trước nạp lỗi -> apply_error, hoặc lệch model): nạp lại cho nó,
        # không trả về sớm. apply_error chỉ được xoá khi chính pipeline đó nạp thành công.
        with _state_lock:
            current_generation = _generation
        stale = [p for p in targets if getattr(p, "_model_generation", current_generation) < current_generation]
        # H1': chỉ trả về sớm khi mọi pipeline đã THAY THẬT (không còn detector đang chờ thay, không còn camera lỗi);
        # được giao detector mà chưa thay thì commit vẫn trả lỗi đang treo để apply_error không bị xoá
        if policies == current["class_policies"] and not stale and not _swap_pending(targets):
            return None
        retried, retry_errors = _reload_stale(stale, current, policies, detector_factory)

        def _commit_policies() -> Optional[str]:
            with _state_lock:
                _active["class_policies"] = dict(policies)
                registered = list(_registry)
            for p in _unique_pipelines(targets + registered):
                # Cả detector đang chạy lẫn detector đang chờ thay (đổi model ngay trước đó, chưa tới frame kế)
                for det in (getattr(p, "human_detector", None), getattr(p, "_pending_detector", None)):
                    if det is not None and hasattr(det, "set_class_policies"):
                        det.set_class_policies(policies)
            logger.info(f"✅ [ModelSwitcher] Đổi chính sách lớp (không nạp lại model): {policies}")
            if retried:
                # H1: camera nạp lại thành công quay lại tập chờ; heartbeat báo lại SHA + apply_error mới khi nó thay
                with _state_lock:
                    if _waiting["generation"] != current_generation or _waiting["path"] is None:
                        _waiting.update({"generation": current_generation, "remaining": {"commit"},
                                         "path": current["path"] or settings.MODEL_YOLO_PATH, "pipelines": {},
                                         "sha256": current["sha256"]})
                    else:
                        _waiting["remaining"].add("commit")
            for p, det in retried:
                _hand_over(p, det, current_generation)
            if retried:
                logger.info(f"🔁 [ModelSwitcher] Đã nạp lại model hiện hành cho {len(retried)} pipeline lỗi lần trước")
                _waiting_done(current_generation, "commit")
            return _load_error_text()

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
    # G4 E1: model tải lên dùng imgsz của khối model; model dựng sẵn giữ như cũ (không truyền imgsz)
    imgsz = spec.get("imgsz") if spec["source"] == SOURCE_UPLOADED else None

    def _build(pipeline: Any) -> Any:
        if imgsz:
            return factory(path, pipeline, policies, imgsz=imgsz)
        return factory(path, pipeline, policies)
    prepared: List[Tuple[Any, Any]] = []
    try:
        for p in targets:
            det = _build(p)
            _warmup(det)
            prepared.append((p, det))
    except ModelSwitchError:
        raise
    except Exception as err:
        raise ModelSwitchError(f"nạp model thất bại: {type(err).__name__}: {err}")

    label = spec.get("name") or (spec.get("sha256") or "")[:12] or spec["source"]

    def _commit_model() -> Optional[str]:
        global _generation
        with _state_lock:
            _active.update({
                "source": spec["source"],
                "sha256": spec.get("sha256"),
                "path": path if spec["source"] == SOURCE_UPLOADED else None,
                "id": spec.get("id"),
                "class_policies": dict(policies),
                "imgsz": imgsz,
            })
            _generation += 1
            generation = _generation
            prepared_ids = {id(p) for p, _ in prepared}
            # Pipeline tạo sau prepare nhưng trước commit: đang giữ model cũ, không có trong danh sách đã nạp
            late = [p for p in _registry
                    if id(p) not in prepared_ids and getattr(p, "_model_generation", generation) < generation]
            # G4 PA3: heartbeat giữ model cũ tới khi mọi pipeline được giao đã thay thật (pipeline tự hoãn tới khung
            # trống người). Không có pipeline nào -> báo ngay khi commit giao xong.
            _waiting.update({"generation": generation, "remaining": {"commit"}, "path": path, "pipelines": {},
                             "sha256": spec.get("sha256")})
            _load_errors.clear()   # model khác: lỗi nạp của model trước không còn ý nghĩa
        for p, det in prepared:
            _hand_over(p, det, generation)
        late_errors: List[str] = []
        for p in late:
            try:
                det = _build(p)
                _warmup(det)
            except Exception as err:
                code = getattr(p, "camera_code", "?")
                logger.error(
                    f"❌ [ModelSwitcher] Pipeline {code} tạo trong lúc đổi model: "
                    f"không nạp được model mới ({type(err).__name__}: {err}), vẫn chạy model cũ"
                )
                late_errors.append(f"camera {code} không nạp được model mới ({type(err).__name__}: {err})")
                _record_load_error(p, late_errors[-1])
                continue
            _hand_over(p, det, generation)
        logger.info(
            f"🔁 [ModelSwitcher] Đã đổi model YOLO sang [{label}] ({spec['source']}) cho {len(prepared) + len(late)} "
            f"pipeline ({len(late)} pipeline tạo trong lúc đổi); mỗi pipeline thay ở khung trống người "
            f"(chờ tối đa {settings.AI_MODEL_SWAP_MAX_WAIT_SECONDS}s), tracker reset khi thay"
        )
        _waiting_done(generation, "commit")
        # Version vẫn đổi (các pipeline khác đã chạy model mới); camera lỗi báo qua apply_error để Backend hiện "Lỗi áp dụng"
        return _load_error_text()   # = late_errors (đã xoá lỗi của model trước ở trên)

    return _commit_model
