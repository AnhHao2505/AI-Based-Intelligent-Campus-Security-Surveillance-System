import importlib.util
import logging
import os
import sys
import threading
from typing import Any, Dict, List, Optional, Sequence, Tuple, Union

from ..config import settings
from .system_threads import configure_system_threads

logger = logging.getLogger(__name__)

# Thứ tự ưu tiên ONNX Execution Provider phần cứng trên mọi loại máy:
# 1. CUDAExecutionProvider    : NVIDIA GPU rời (Windows / Linux)
# 2. OpenVINOExecutionProvider: Intel Iris Xe iGPU / Intel CPU tối ưu (Windows / Linux)
# 3. DmlExecutionProvider     : DirectML DirectX 12 cho Intel Iris / AMD / NVIDIA trên Windows
# 4. CoreMLExecutionProvider  : Apple Silicon (macOS)
HARDWARE_ORT_PROVIDERS: Tuple[str, ...] = (
    "CUDAExecutionProvider",
    "OpenVINOExecutionProvider",
    "DmlExecutionProvider",
    "CoreMLExecutionProvider",
)

_cuda_dlls_lock = threading.Lock()
_cuda_dlls_loaded = False

_rr_lock = threading.Lock()
_rr_counter = 0

_shared_ort_sessions_lock = threading.Lock()
_shared_ort_sessions: Dict[Tuple[Any, ...], Any] = {}


def ensure_cuda_dlls_loaded() -> None:
    """Tự động nạp đường dẫn thư viện CUDA/cuDNN trên Windows (từ torch/lib hoặc CUDA_PATH/bin)."""
    global _cuda_dlls_loaded
    if os.name != "nt" or _cuda_dlls_loaded:
        return
    with _cuda_dlls_lock:
        if _cuda_dlls_loaded:
            return
        candidates: List[str] = []
        site_torch_lib = os.path.join(sys.prefix, "Lib", "site-packages", "torch", "lib")
        if os.path.exists(site_torch_lib):
            candidates.append(site_torch_lib)
        try:
            import torch
            torch_lib = os.path.join(os.path.dirname(torch.__file__), "lib")
            if os.path.exists(torch_lib) and torch_lib not in candidates:
                candidates.append(torch_lib)
        except Exception:
            pass

        cuda_path = os.environ.get("CUDA_PATH")
        if cuda_path:
            cuda_bin = os.path.join(cuda_path, "bin")
            if os.path.exists(cuda_bin) and cuda_bin not in candidates:
                candidates.append(cuda_bin)

        for path_entry in candidates:
            if hasattr(os, "add_dll_directory"):
                try:
                    os.add_dll_directory(path_entry)
                except Exception:
                    pass
            current_path = os.environ.get("PATH", "")
            if path_entry not in current_path.split(os.pathsep):
                os.environ["PATH"] = path_entry + os.pathsep + current_path
        _cuda_dlls_loaded = True


def _next_round_robin_index() -> int:
    global _rr_counter
    with _rr_lock:
        idx = _rr_counter
        _rr_counter += 1
        return idx


def reset_device_round_robin() -> None:
    """Reset bộ đếm phân bổ thiết bị round-robin (phục vụ unit test)."""
    global _rr_counter
    with _rr_lock:
        _rr_counter = 0


def _parse_single_device_spec(raw: Union[str, int]) -> Tuple[Union[str, int], Optional[int]]:
    """Chuẩn hóa 1 chuỗi/số chỉ định thiết bị về (yolo_device, onnx_device_id). Chỉ số âm -> ('cpu', None)."""
    if isinstance(raw, int):
        if raw < 0:
            return "cpu", None
        return raw, raw
    text = str(raw).strip()
    lower = text.lower()
    if lower.lstrip("-").isdigit():
        idx = int(lower)
        if idx < 0:
            return "cpu", None
        return idx, idx
    if lower.startswith("cuda:"):
        suffix = lower.split(":", 1)[1].strip()
        if suffix.lstrip("-").isdigit():
            idx = int(suffix)
            if idx < 0:
                return "cpu", None
            return text, idx
        return text, 0
    if lower == "cuda":
        return 0, 0
    return text, None


def _validate_cuda_device_or_fallback(
    yolo_dev: Union[str, int],
    onnx_id: Optional[int],
) -> Tuple[Union[str, int], Optional[int]]:
    """
    Bảo vệ chéo giữa các máy trong nhóm:
    - Nếu .env cấu hình cứng AI_DEVICE=0 hoặc AI_DEVICE=0,1 nhưng chạy trên máy không có CUDA (vd Intel Iris Xe),
      tự động cảnh báo và fallback về ('cpu', None) thay vì làm Ultralytics văng ValueError.
    - Nếu chỉ số GPU vượt số card thực tế trên máy (vd AI_DEVICE=0,1 trên máy chỉ có 1 GPU CUDA),
      tự động ánh xạ modulo về card hợp lệ.
    """
    if onnx_id is None:
        return yolo_dev, None

    try:
        import torch
        if not torch.cuda.is_available():
            logger.warning(
                f"⚠️ [HardwareAccel] Thiết bị CUDA '{yolo_dev}' được cấu hình nhưng máy không có CUDA -> "
                "tự động fallback sang CPU (ONNX vẫn tự dò OpenVINO/DirectML nếu có)."
            )
            return "cpu", None

        count_raw = torch.cuda.device_count()
        if isinstance(count_raw, int) and count_raw > 0 and onnx_id >= count_raw:
            clamped = onnx_id % count_raw
            logger.warning(
                f"⚠️ [HardwareAccel] GPU index {onnx_id} vượt số GPU CUDA hiện có ({count_raw}) -> ánh xạ về GPU #{clamped}."
            )
            if isinstance(yolo_dev, str) and yolo_dev.strip().lower().startswith("cuda:"):
                return f"cuda:{clamped}", clamped
            return clamped, clamped
    except Exception:
        return "cpu", None

    return yolo_dev, onnx_id


def allocate_worker_device(
    requested_device: Optional[Union[str, int]] = None,
    prefer_gpu: Optional[bool] = None,
) -> Tuple[Union[str, int], Optional[int]]:
    """
    Phân bổ thiết bị suy luận cho 1 pipeline / camera worker:
    - Nếu chỉ định danh sách nhiều GPU (vd AI_DEVICE="0,1" hoặc "cuda:0,cuda:1"): chia round-robin.
    - Nếu chỉ định 1 thiết bị cụ thể (vd 0, "cpu", "cuda:1", "mps"): giữ đúng thiết bị đó (có kiểm chứng CUDA thực tế).
    - Nếu "auto" / None:
      + AI_PREFER_GPU=False -> ("cpu", None)
      + Máy có >= 2 GPU CUDA -> chia round-robin 0..(N-1) qua từng worker
      + Máy có 1 GPU CUDA    -> (0, 0)
      + Máy Apple Silicon MPS -> ("mps", None)
      + Còn lại (Intel Iris / AMD / CPU) -> ("cpu", None) cho PyTorch; ONNX tự nhận OpenVINO/DirectML.
    """
    eff_prefer_gpu = bool(getattr(settings, "AI_PREFER_GPU", True)) if prefer_gpu is None else bool(prefer_gpu)
    # Nếu AI_PREFER_GPU=False (và caller không truyền cứng requested_device khác None, hoặc truyền rõ prefer_gpu=False)
    # thì thống nhất ép CPU cho cả YOLO lẫn ONNX, tránh lệch thiết bị khi .env còn AI_DEVICE=0.
    if not eff_prefer_gpu and (requested_device is None or prefer_gpu is False):
        return "cpu", None

    eff_req = getattr(settings, "AI_DEVICE", "auto") if requested_device is None else requested_device

    if eff_req is not None:
        req_str = str(eff_req).strip()
        if req_str and req_str.lower() != "auto":
            if "," in req_str:
                parts = [p.strip() for p in req_str.split(",") if p.strip()]
                if parts:
                    chosen = parts[_next_round_robin_index() % len(parts)]
                    yolo_dev, onnx_id = _parse_single_device_spec(chosen)
                    return _validate_cuda_device_or_fallback(yolo_dev, onnx_id)
            yolo_dev, onnx_id = _parse_single_device_spec(eff_req)
            return _validate_cuda_device_or_fallback(yolo_dev, onnx_id)

    if not eff_prefer_gpu:
        return "cpu", None

    try:
        import torch
        if torch.cuda.is_available():
            count_raw = torch.cuda.device_count()
            gpu_count = int(count_raw) if isinstance(count_raw, int) and count_raw > 0 else 1
            gpu_id = (_next_round_robin_index() % gpu_count) if gpu_count > 1 else 0
            return gpu_id, gpu_id
        if hasattr(torch, "backends") and hasattr(torch.backends, "mps") and torch.backends.mps.is_available():
            return "mps", None
    except Exception:
        pass

    return "cpu", None


def supports_fp16_on_device(device: Union[str, int]) -> bool:
    """Chỉ bật FP16 (half) trên thiết bị GPU hỗ trợ (CUDA / MPS), tuyệt đối tắt trên CPU / OpenVINO."""
    if isinstance(device, int):
        return device >= 0
    lower = str(device).strip().lower()
    if not lower or lower == "cpu" or lower.startswith("intel:"):
        return False
    return lower.isdigit() or lower.startswith("cuda") or lower == "mps"


def resolve_yolo_model_and_device(
    model_path: str,
    resolved_device: Union[str, int],
    explicit_cpu_requested: bool = False,
) -> Tuple[str, Union[str, int]]:
    """
    Nếu máy không có CUDA/MPS (resolved_device == 'cpu'), không bị ép chạy CPU thủ công,
    nhưng đã cài gói `openvino` và có sẵn thư mục model OpenVINO `<stem>_openvino_model` cạnh file `.pt`
    (hoặc `model_path` vốn đã là model OpenVINO), tự động dùng OpenVINO (`intel:gpu` / `AUTO`) để tận dụng Intel Iris iGPU.
    """
    if explicit_cpu_requested or str(resolved_device).strip().lower() != "cpu":
        return model_path, resolved_device

    if not bool(getattr(settings, "AI_PREFER_GPU", True)):
        return model_path, resolved_device

    if importlib.util.find_spec("openvino") is None:
        return model_path, resolved_device

    lower_path = model_path.lower()
    if lower_path.endswith("_openvino_model") and os.path.isdir(model_path):
        return model_path, "intel:gpu"

    if lower_path.endswith(".pt"):
        ov_dir = os.path.splitext(model_path)[0] + "_openvino_model"
        if os.path.isdir(ov_dir):
            return ov_dir, "intel:gpu"

    return model_path, resolved_device


def build_onnx_providers(
    prefer_gpu: bool = True,
    device_id: Optional[int] = None,
    available_providers: Optional[Sequence[str]] = None,
) -> List[Any]:
    """
    Xây dựng danh sách Execution Providers tối ưu cho ONNX Runtime theo phần cứng sẵn có:
    CUDA -> OpenVINO -> DirectML (Intel Iris / AMD trên Windows) -> CoreML -> CPU.
    Giữ định dạng chuỗi đơn (vd 'CUDAExecutionProvider') khi device_id là None hoặc 0 để tương thích hoàn toàn.
    """
    if not prefer_gpu:
        return ["CPUExecutionProvider"]

    if available_providers is None:
        try:
            import onnxruntime as ort
            available_providers = ort.get_available_providers()
        except Exception:
            available_providers = ["CPUExecutionProvider"]

    avail_set = set(available_providers or [])
    for hw_ep in HARDWARE_ORT_PROVIDERS:
        if hw_ep in avail_set:
            if hw_ep in ("CUDAExecutionProvider", "DmlExecutionProvider") and device_id is not None and int(device_id) > 0:
                return [(hw_ep, {"device_id": int(device_id)}), "CPUExecutionProvider"]
            return [hw_ep, "CPUExecutionProvider"]

    return ["CPUExecutionProvider"]


def _primary_provider_name(provider_entry: Any) -> str:
    if isinstance(provider_entry, tuple) and provider_entry:
        return str(provider_entry[0])
    return str(provider_entry)


def _provider_cache_signature(providers: Sequence[Any]) -> Tuple[Any, ...]:
    sig = []
    for p in providers:
        if isinstance(p, tuple) and len(p) == 2 and isinstance(p[1], dict):
            sig.append((p[0], tuple(sorted(p[1].items()))))
        else:
            sig.append(str(p))
    return tuple(sig)


class SerializedOrtSession:
    """
    Bọc khóa `threading.Lock` quanh `.run()` riêng cho `DmlExecutionProvider` (DirectML / DirectX 12),
    vì ONNX Runtime DirectML không hỗ trợ gọi `InferenceSession::Run()` đồng thời từ nhiều luồng trên cùng session.
    Các provider khác (CUDA, OpenVINO, CoreML, CPU) vốn thread-safe nên không dùng wrapper này (lock-free 100%).
    """

    def __init__(self, session: Any):
        self._session = session
        self._run_lock = threading.Lock()

    @property
    def underlying_session(self) -> Any:
        return self._session

    def run(self, output_names, input_feed, run_options=None):
        with self._run_lock:
            if run_options is None:
                return self._session.run(output_names, input_feed)
            return self._session.run(output_names, input_feed, run_options)

    def get_inputs(self):
        return self._session.get_inputs()

    def get_outputs(self):
        return self._session.get_outputs()

    def get_providers(self):
        return self._session.get_providers()

    def __getattr__(self, name: str):
        return getattr(self._session, name)


def _wrap_if_directml(session: Any) -> Any:
    try:
        providers = session.get_providers() if hasattr(session, "get_providers") else []
        if providers and str(providers[0]) == "DmlExecutionProvider":
            return SerializedOrtSession(session)
    except Exception:
        pass
    return session


def create_onnx_session(
    model_path: str,
    prefer_gpu: bool = True,
    device_id: Optional[int] = None,
    component_name: str = "ONNXModel",
):
    """
    Khởi tạo `onnxruntime.InferenceSession` với cấu hình `SessionOptions` tối ưu theo thiết bị
    (tự động chỉnh `enable_mem_pattern=False`, `ORT_SEQUENTIAL` & khóa tuần tự `.run()` cho DirectML,
    và tự fallback sang CPU nếu lỗi driver).
    """
    import onnxruntime as ort

    ensure_cuda_dlls_loaded()
    available = ort.get_available_providers()
    providers = build_onnx_providers(
        prefer_gpu=prefer_gpu,
        device_id=device_id,
        available_providers=available,
    )
    primary_ep = _primary_provider_name(providers[0]) if providers else "CPUExecutionProvider"

    num_threads = configure_system_threads()
    opts = ort.SessionOptions()
    opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    opts.intra_op_num_threads = num_threads

    if primary_ep == "DmlExecutionProvider":
        # DirectML yêu cầu tắt memory pattern và chạy tuần tự để ổn định với dynamic input shapes
        opts.enable_mem_pattern = False
        opts.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL

    try:
        raw_sess = ort.InferenceSession(model_path, sess_options=opts, providers=providers)
        return _wrap_if_directml(raw_sess)
    except Exception as accel_err:
        if primary_ep != "CPUExecutionProvider":
            logger.warning(
                f"⚠️ [{component_name}] Không thể khởi tạo {primary_ep} (device_id={device_id}): {accel_err}. "
                "Tự động fallback sang CPUExecutionProvider."
            )
            cpu_opts = ort.SessionOptions()
            cpu_opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
            cpu_opts.intra_op_num_threads = num_threads
            return ort.InferenceSession(model_path, sess_options=cpu_opts, providers=["CPUExecutionProvider"])
        raise


class OrtSessionProxy:
    """
    Proxy nhẹ bọc quanh một `ort.InferenceSession` dùng chung.
    Cho phép từng instance `FaceDetector` hoạt động độc lập (kể cả khi unit test gán `detector.session.run = spy`)
    mà không nhân bản bộ nhớ model hay thread pool ONNX Runtime giữa nhiều camera.
    """

    def __init__(self, session: Any):
        self._session = session

    @property
    def underlying_session(self) -> Any:
        return self._session

    def run(self, output_names, input_feed, run_options=None):
        if run_options is None:
            return self._session.run(output_names, input_feed)
        return self._session.run(output_names, input_feed, run_options)

    def get_inputs(self):
        return self._session.get_inputs()

    def get_outputs(self):
        return self._session.get_outputs()

    def get_providers(self):
        return self._session.get_providers()

    def __getattr__(self, name: str):
        return getattr(self._session, name)


def get_or_create_shared_onnx_session(
    model_path: str,
    prefer_gpu: bool = True,
    device_id: Optional[int] = None,
    component_name: str = "ONNXModel",
) -> OrtSessionProxy:
    """
    Lấy hoặc tạo mới `ort.InferenceSession` dùng chung cho toàn process theo `(InferenceSession_cls, model_path, providers)`.
    - Đưa `ort.InferenceSession` vào khóa cache để khi unit test mock `onnxruntime.InferenceSession`, mock luôn được gọi độc lập.
    - Trả về `OrtSessionProxy` riêng cho từng caller.
    """
    import onnxruntime as ort

    ensure_cuda_dlls_loaded()
    available = ort.get_available_providers()
    providers = build_onnx_providers(
        prefer_gpu=prefer_gpu,
        device_id=device_id,
        available_providers=available,
    )
    cache_key = (
        ort.InferenceSession,
        os.path.abspath(model_path),
        _provider_cache_signature(providers),
    )

    with _shared_ort_sessions_lock:
        raw_session = _shared_ort_sessions.get(cache_key)
        if raw_session is None:
            raw_session = create_onnx_session(
                model_path=model_path,
                prefer_gpu=prefer_gpu,
                device_id=device_id,
                component_name=component_name,
            )
            _shared_ort_sessions[cache_key] = raw_session

    return OrtSessionProxy(raw_session)


def clear_shared_onnx_sessions() -> None:
    """Xóa cache ONNX session dùng chung (phục vụ unit test / giải phóng tài nguyên)."""
    with _shared_ort_sessions_lock:
        _shared_ort_sessions.clear()


def has_hardware_accelerator() -> bool:
    """Kiểm tra hệ thống có ít nhất 1 bộ tăng tốc phần cứng khả dụng (CUDA / MPS / OpenVINO / DirectML / CoreML)."""
    try:
        import torch
        if torch.cuda.is_available():
            return True
        if hasattr(torch, "backends") and hasattr(torch.backends, "mps") and torch.backends.mps.is_available():
            return True
    except Exception:
        pass

    try:
        import onnxruntime as ort
        avail = set(ort.get_available_providers() or [])
        if any(ep in avail for ep in HARDWARE_ORT_PROVIDERS):
            return True
    except Exception:
        pass

    return False
