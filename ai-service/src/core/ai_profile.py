"""
Trạng thái "AI profile" đang chạy trên edge (G4 P1), dùng chung cho cảnh báo, heartbeat và bộ áp cấu hình:
- running_profile_version / apply_error: phiên bản cấu hình Backend gửi xuống (ai_profile_version) đang được áp,
  và lỗi của lần áp gần nhất (None nếu lần gần nhất thành công).
- model_info: tên / sha256 / định dạng của file model YOLO đang nạp (tính MỘT LẦN lúc nạp, không tính lại ở heartbeat).

Module này không import gì nặng (không torch / ultralytics) để core.entity dùng được mà không gây vòng import.
"""
import hashlib
import logging
import os
import threading
from typing import Any, Dict, Optional

logger = logging.getLogger(__name__)

_lock = threading.Lock()
_running_profile_version: Optional[int] = None
_apply_error: Optional[str] = None
_model_info: Optional[Dict[str, Any]] = None
# G4 H2: thế hệ model (model_switcher._generation) của lần ghi _model_info gần nhất; lần ghi thế hệ cũ hơn bị bỏ qua
_model_info_generation: Optional[int] = None
# Cache theo (đường dẫn, kích thước, mtime): nhiều worker cùng nạp một file model thì chỉ băm một lần
_model_info_cache: Dict[Any, Dict[str, Any]] = {}


def get_running_profile_version() -> Optional[int]:
    with _lock:
        return _running_profile_version


def get_apply_error() -> Optional[str]:
    with _lock:
        return _apply_error


def set_profile_state(version: Optional[int], error: Optional[str]) -> None:
    """Ghi phiên bản đang chạy và lỗi áp gần nhất (hai giá trị luôn đổi cùng nhau)."""
    global _running_profile_version, _apply_error
    with _lock:
        _running_profile_version = version
        _apply_error = error


def set_apply_error(error: Optional[str]) -> None:
    """Chỉ đổi apply_error, giữ nguyên running_profile_version (dùng khi một lần áp bị từ chối)."""
    global _apply_error
    with _lock:
        _apply_error = error


def _model_format(path: str) -> str:
    if os.path.isdir(path):
        return "openvino" if path.rstrip("/\\").endswith("_openvino_model") else "dir"
    suffix = os.path.splitext(path)[1].lower().lstrip(".")
    return suffix or "unknown"


def _model_name(path: str) -> str:
    base = os.path.basename(path.rstrip("/\\"))
    return base if os.path.isdir(path) else os.path.splitext(base)[0]


def _sha256_of(path: str) -> Optional[str]:
    """SHA-256 của file; thư mục (OpenVINO) thì băm tên + nội dung mọi file theo thứ tự tên. Lỗi đọc -> None."""
    try:
        digest = hashlib.sha256()
        if os.path.isdir(path):
            for root, _dirs, files in sorted(os.walk(path)):
                for fname in sorted(files):
                    fpath = os.path.join(root, fname)
                    digest.update(os.path.relpath(fpath, path).encode("utf-8"))
                    with open(fpath, "rb") as fh:
                        for chunk in iter(lambda: fh.read(1 << 20), b""):
                            digest.update(chunk)
        else:
            with open(path, "rb") as fh:
                for chunk in iter(lambda: fh.read(1 << 20), b""):
                    digest.update(chunk)
        return digest.hexdigest()
    except Exception as err:
        logger.warning(f"⚠️ [AiProfile] Không tính được sha256 của model '{path}': {err}")
        return None


def describe_model_file(path: str) -> Dict[str, Any]:
    """{name (không đuôi), sha256, format} của file model; băm một lần cho mỗi file (cache theo đường dẫn + size + mtime)."""
    try:
        st = os.stat(path)
        key = (os.path.abspath(path), st.st_size, int(st.st_mtime))
    except OSError:
        key = None
    if key is not None:
        with _lock:
            cached = _model_info_cache.get(key)
        if cached is not None:
            return dict(cached)
    info = {
        "name": _model_name(path),
        "sha256": _sha256_of(path) if key is not None else None,
        "format": _model_format(path),
    }
    if key is not None:
        with _lock:
            _model_info_cache[key] = dict(info)
    return info


def register_model(path: Optional[str], generation: Optional[int] = None, sha256: Optional[str] = None) -> None:
    """
    Gọi lúc nạp model YOLO: ghi thông tin model đang dùng để heartbeat báo lên.
    G4 H2: generation = thế hệ model của lần ghi; nhỏ hơn thế hệ đã ghi thì bỏ qua (lượt cũ băm chậm không được ghi đè
    lượt mới). sha256 có sẵn (khối model của Backend) thì dùng luôn, không băm lại. Băm xong mới lấy lock và kiểm thế hệ.
    """
    global _model_info, _model_info_generation
    if not path:
        return
    if sha256:
        info = {"name": _model_name(str(path)), "sha256": str(sha256).lower(), "format": _model_format(str(path))}
    else:
        info = describe_model_file(str(path))
    with _lock:
        if generation is not None and _model_info_generation is not None and generation < _model_info_generation:
            logger.info(f"ℹ️ [AiProfile] Bỏ qua thông tin model thế hệ {generation} (đã ghi thế hệ "
                        f"{_model_info_generation}): {path}")
            return
        _model_info = info
        if generation is not None:
            _model_info_generation = generation


def get_model_info() -> Dict[str, Any]:
    """Thông tin model cho heartbeat: name, sha256, format, ultralytics_version. Chưa nạp model nào -> các trường None."""
    with _lock:
        base = dict(_model_info) if _model_info else {"name": None, "sha256": None, "format": None}
    try:
        import ultralytics
        base["ultralytics_version"] = getattr(ultralytics, "__version__", None)
    except Exception:
        base["ultralytics_version"] = None
    return base


def reset_for_tests() -> None:
    """Chỉ dùng trong test: đưa trạng thái về ban đầu."""
    global _running_profile_version, _apply_error, _model_info, _model_info_generation
    with _lock:
        _running_profile_version = None
        _apply_error = None
        _model_info = None
        _model_info_generation = None
        _model_info_cache.clear()
