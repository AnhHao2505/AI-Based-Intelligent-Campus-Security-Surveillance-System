"""
G4 P2: tải, kiểm và chuyển file model do người dùng tải lên.

- Link tải lấy MỚI mỗi lần từ Backend: GET {BACKEND_API_URL}/api/internal/ai-models/{id}/download-url (X-Service-Key).
  Link là presigned URL của MinIO: không gửi X-Service-Key tới link đó và không ghi link ra log.
- Kiểm sha256 trong lúc tải (sai -> xoá file, báo lỗi).
- Kiểm ONNX trong TIẾN TRÌNH CON (model_validate_child.py), có timeout.
- Chuyển .pt -> .onnx trong container Docker không mạng (sandbox/Dockerfile.convert). File .pt KHÔNG BAO GIỜ được nạp
  bằng YOLO() trong tiến trình ai-service (pickle = chạy mã tuỳ ý).
"""
import hashlib
import json
import logging
import os
import shutil
import subprocess
import sys
import tempfile
import time
import uuid
from typing import Any, Dict, List, Optional

from ..config import settings, INTERNAL_SERVICE_KEY_HEADER

logger = logging.getLogger(__name__)

_SHA256_HEX_LEN = 64
_CHILD_SCRIPT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "model_validate_child.py")
# Biến môi trường được chuyển cho tiến trình con / lệnh docker: chỉ những biến cần để chạy, KHÔNG có secret của .env
_SAFE_ENV_KEYS = ("PATH", "HOME", "TMPDIR", "LANG", "LC_ALL", "DOCKER_HOST", "DOCKER_CONFIG", "DOCKER_CONTEXT",
                  "DOCKER_CERT_PATH", "DOCKER_TLS_VERIFY", "SYSTEMROOT")

ERR_MODEL_DOWNLOAD = "ERR_MODEL_DOWNLOAD"
ERR_MODEL_SHA256_MISMATCH = "ERR_MODEL_SHA256_MISMATCH"
ERR_MODEL_INVALID = "ERR_MODEL_INVALID"
ERR_MODEL_VALIDATE_TIMEOUT = "ERR_MODEL_VALIDATE_TIMEOUT"
ERR_MODEL_CONVERT_NO_DOCKER = "ERR_MODEL_CONVERT_NO_DOCKER"
ERR_MODEL_CONVERT_TIMEOUT = "ERR_MODEL_CONVERT_TIMEOUT"
ERR_MODEL_CONVERT_FAILED = "ERR_MODEL_CONVERT_FAILED"
ERR_MODEL_UPLOAD = "ERR_MODEL_UPLOAD"
ERR_MODEL_BAD_REQUEST = "ERR_MODEL_BAD_REQUEST"


class ModelJobError(Exception):
    """Lỗi có mã cố định để trả trong reply RPC (errorCode / errorMessage)."""

    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code
        self.message = message


def safe_env() -> Dict[str, str]:
    return {k: os.environ[k] for k in _SAFE_ENV_KEYS if k in os.environ}


def is_sha256_hex(value: Any) -> bool:
    if not isinstance(value, str) or len(value) != _SHA256_HEX_LEN:
        return False
    try:
        int(value, 16)
        return True
    except ValueError:
        return False


def sha256_file(path: str) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def model_cache_dir() -> str:
    path = os.path.expanduser(str(getattr(settings, "MODEL_CACHE_DIR", "~/.icss/models")))
    os.makedirs(path, exist_ok=True)
    return path


def cached_model_path(sha256: str, suffix: str = ".onnx") -> str:
    return os.path.join(model_cache_dir(), f"{sha256.lower()}{suffix}")


# ----------------------------------------------------------------------
# Tải file
# ----------------------------------------------------------------------
def fetch_download_url(model_id: str) -> str:
    """Hỏi Backend link tải mới (presigned) của model. Lỗi -> ModelJobError(ERR_MODEL_DOWNLOAD)."""
    from ..utils.http_client import get_http_session

    if not model_id:
        raise ModelJobError(ERR_MODEL_BAD_REQUEST, "Thiếu model_id")
    backend_url = str(getattr(settings, "BACKEND_API_URL", "http://localhost:8080")).rstrip("/")
    endpoint = f"{backend_url}/api/internal/ai-models/{model_id}/download-url"
    try:
        resp = get_http_session().get(
            endpoint, headers={INTERNAL_SERVICE_KEY_HEADER: settings.INTERNAL_SERVICE_KEY}, timeout=10.0
        )
    except Exception as err:
        raise ModelJobError(ERR_MODEL_DOWNLOAD, f"Không gọi được Backend lấy link tải model: {type(err).__name__}")
    if resp.status_code != 200:
        raise ModelJobError(ERR_MODEL_DOWNLOAD, f"Backend trả HTTP {resp.status_code} khi lấy link tải model {model_id}")
    try:
        body = resp.json()
    except Exception:
        raise ModelJobError(ERR_MODEL_DOWNLOAD, "Backend trả link tải model không phải JSON")
    data = body.get("data", body) if isinstance(body, dict) else body
    url = None
    if isinstance(data, str):
        url = data
    elif isinstance(data, dict):
        url = data.get("url") or data.get("downloadUrl") or data.get("download_url")
    if not url or not isinstance(url, str):
        raise ModelJobError(ERR_MODEL_DOWNLOAD, "Backend không trả link tải model")
    return url


def _stream_to_file(url: str, dest_path: str, expected_sha256: Optional[str]) -> str:
    """Tải url vào dest_path, băm trong lúc tải. Sai sha256 / quá cỡ -> xoá file, ném ModelJobError."""
    import requests

    max_bytes = int(getattr(settings, "MODEL_MAX_DOWNLOAD_MB", 500)) * 1024 * 1024
    digest = hashlib.sha256()
    written = 0
    tmp_path = f"{dest_path}.part-{uuid.uuid4().hex[:8]}"
    try:
        # requests thường (không dùng session có X-Service-Key): link presigned không cần, và không được lộ khoá
        with requests.get(url, stream=True, timeout=(10.0, 60.0)) as resp:
            if resp.status_code != 200:
                raise ModelJobError(ERR_MODEL_DOWNLOAD, f"Tải file model thất bại (HTTP {resp.status_code})")
            with open(tmp_path, "wb") as fh:
                for chunk in resp.iter_content(chunk_size=1 << 20):
                    if not chunk:
                        continue
                    written += len(chunk)
                    if written > max_bytes:
                        raise ModelJobError(ERR_MODEL_DOWNLOAD, f"File model vượt {max_bytes // (1024 * 1024)} MB")
                    digest.update(chunk)
                    fh.write(chunk)
        actual = digest.hexdigest()
        if expected_sha256 and actual.lower() != expected_sha256.lower():
            raise ModelJobError(
                ERR_MODEL_SHA256_MISMATCH,
                f"sha256 không khớp: mong đợi {expected_sha256.lower()}, tải về {actual}",
            )
        os.replace(tmp_path, dest_path)
        return actual
    except ModelJobError:
        raise
    except Exception as err:
        raise ModelJobError(ERR_MODEL_DOWNLOAD, f"Tải file model thất bại: {type(err).__name__}")
    finally:
        if os.path.exists(tmp_path):
            try:
                os.remove(tmp_path)
            except OSError:
                pass


def download_model_file(model_id: str, dest_path: str, expected_sha256: Optional[str]) -> str:
    """Lấy link mới rồi tải về dest_path (kiểm sha256 nếu có). Trả sha256 thật."""
    url = fetch_download_url(model_id)
    sha = _stream_to_file(url, dest_path, expected_sha256)
    logger.info(f"📥 [ModelArtifacts] Đã tải model {model_id} ({os.path.getsize(dest_path)} byte, sha256 {sha[:12]}…)")
    return sha


def ensure_cached_onnx(model_id: str, sha256: str) -> str:
    """
    Đường dẫn ~/.icss/models/<sha256>.onnx đã kiểm sha256. Có sẵn trong cache thì băm lại (file có thể hỏng);
    sai thì tải lại. Không có thì tải qua link mới.
    """
    if not is_sha256_hex(sha256):
        raise ModelJobError(ERR_MODEL_BAD_REQUEST, f"sha256 không hợp lệ: {sha256!r}")
    path = cached_model_path(sha256)
    if os.path.isfile(path):
        try:
            if sha256_file(path) == sha256.lower():
                return path
            logger.warning(f"⚠️ [ModelArtifacts] File cache {os.path.basename(path)} sai sha256, tải lại")
        except OSError as err:
            logger.warning(f"⚠️ [ModelArtifacts] Không đọc được file cache model: {err}, tải lại")
    download_model_file(model_id, path, sha256)
    return path


# ----------------------------------------------------------------------
# Kiểm ONNX trong tiến trình con
# ----------------------------------------------------------------------
def _parse_child_output(stdout: str) -> Optional[Dict[str, Any]]:
    for line in reversed((stdout or "").strip().splitlines()):
        line = line.strip()
        if line.startswith("{") and line.endswith("}"):
            try:
                return json.loads(line)
            except ValueError:
                continue
    return None


def validate_onnx_in_subprocess(onnx_path: str, timeout_s: Optional[float] = None) -> Dict[str, Any]:
    """
    YOLO(onnx).predict một khung 640x640 trong tiến trình con. Trả {class_names, imgsz, task, ultralytics_version, infer_ms}.
    Lỗi / timeout -> ModelJobError.
    """
    timeout = float(timeout_s if timeout_s else getattr(settings, "MODEL_VALIDATE_TIMEOUT_SECONDS", 120.0))
    cmd = [sys.executable, "-I", _CHILD_SCRIPT, onnx_path]
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout, env=safe_env())
    except subprocess.TimeoutExpired:
        raise ModelJobError(ERR_MODEL_VALIDATE_TIMEOUT, f"Kiểm model quá {int(timeout)} giây")
    result = _parse_child_output(proc.stdout)
    if result is None:
        tail = (proc.stderr or "").strip()[-300:]
        raise ModelJobError(ERR_MODEL_INVALID, f"Tiến trình kiểm model thoát mã {proc.returncode}: {tail}")
    if not result.get("ok"):
        raise ModelJobError(ERR_MODEL_INVALID, str(result.get("error") or "Model không hợp lệ"))
    result.pop("ok", None)
    return result


# ----------------------------------------------------------------------
# Chuyển .pt -> .onnx bằng Docker sandbox
# ----------------------------------------------------------------------
def find_docker() -> Optional[str]:
    return shutil.which("docker")


def build_convert_command(docker_bin: str, container_name: str, pt_dir: str, out_dir: str, image: str,
                          imgsz: int) -> List[str]:
    """
    Lệnh docker run: không mạng, giới hạn CPU / RAM, /in chỉ đọc, chỉ /out ghi được, không truyền biến môi trường nào.
    """
    cmd = [
        docker_bin, "run", "--rm",
        "--name", container_name,
        "--pull", "never",
        "--network", "none",
        "--cpus", "2",
        "--memory", "4g",
        "--pids-limit", "256",
        "--read-only",
        "--tmpfs", "/tmp:rw,size=1g",
        "--cap-drop", "ALL",
        "--security-opt", "no-new-privileges",
    ]
    if hasattr(os, "getuid"):
        cmd += ["--user", f"{os.getuid()}:{os.getgid()}"]
    cmd += [
        "-v", f"{pt_dir}:/in:ro",
        "-v", f"{out_dir}:/out",
        image,
        "--imgsz", str(int(imgsz)),
    ]
    return cmd


def _docker_kill(docker_bin: str, container_name: str) -> None:
    try:
        subprocess.run([docker_bin, "kill", container_name], capture_output=True, text=True, timeout=20, env=safe_env())
    except Exception as err:
        logger.warning(f"⚠️ [ModelArtifacts] docker kill {container_name} lỗi: {err}")


def run_convert_container(pt_dir: str, out_dir: str, timeout_s: float, imgsz: int = 640,
                          image: Optional[str] = None, docker_bin: Optional[str] = None) -> Dict[str, Any]:
    """
    Chạy container chuyển /in/*.pt -> /out/model.onnx + /out/metadata.json. Trả metadata.
    Không có docker / quá thời gian / container lỗi -> ModelJobError.
    """
    docker_bin = docker_bin or find_docker()
    if not docker_bin:
        raise ModelJobError(ERR_MODEL_CONVERT_NO_DOCKER, "Edge không có Docker để chuyển .pt")
    image = image or str(getattr(settings, "MODEL_CONVERT_IMAGE", "icss-model-convert:latest"))
    container_name = f"icss-convert-{uuid.uuid4().hex[:12]}"
    cmd = build_convert_command(docker_bin, container_name, pt_dir, out_dir, image, imgsz)
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=float(timeout_s), env=safe_env())
    except subprocess.TimeoutExpired:
        _docker_kill(docker_bin, container_name)
        raise ModelJobError(ERR_MODEL_CONVERT_TIMEOUT, f"Chuyển .pt sang .onnx quá {int(timeout_s)} giây, đã dừng container")
    except FileNotFoundError:
        raise ModelJobError(ERR_MODEL_CONVERT_NO_DOCKER, "Edge không có Docker để chuyển .pt")
    if proc.returncode != 0:
        tail = ((proc.stderr or "") + (proc.stdout or "")).strip()[-500:]
        raise ModelJobError(ERR_MODEL_CONVERT_FAILED, f"Container chuyển model thoát mã {proc.returncode}: {tail}")
    onnx_path = os.path.join(out_dir, "model.onnx")
    if not os.path.isfile(onnx_path):
        raise ModelJobError(ERR_MODEL_CONVERT_FAILED, "Container không tạo ra model.onnx")
    metadata: Dict[str, Any] = {}
    meta_path = os.path.join(out_dir, "metadata.json")
    if os.path.isfile(meta_path):
        try:
            with open(meta_path, "r", encoding="utf-8") as fh:
                loaded = json.load(fh)
            if isinstance(loaded, dict):
                metadata = loaded
        except Exception as err:
            logger.warning(f"⚠️ [ModelArtifacts] metadata.json của container không đọc được: {err}")
    return metadata


def convert_pt_model(model_id: str, pt_sha256: Optional[str], timeout_s: float, imgsz: int, storage: Any,
                     bucket: str, object_key: str, validate_timeout_s: Optional[float] = None) -> Dict[str, Any]:
    """
    Toàn bộ convert_model: kiểm docker -> tải .pt (kiểm sha256) -> container -> upload .onnx -> kiểm ONNX.
    Trả dữ liệu cho reply. Thư mục tạm luôn được xoá.
    """
    docker_bin = find_docker()
    if not docker_bin:
        raise ModelJobError(ERR_MODEL_CONVERT_NO_DOCKER, "Edge không có Docker để chuyển .pt")
    work_dir = tempfile.mkdtemp(prefix="icss-convert-")
    try:
        pt_dir = os.path.join(work_dir, "in")
        out_dir = os.path.join(work_dir, "out")
        os.makedirs(pt_dir)
        os.makedirs(out_dir)
        pt_path = os.path.join(pt_dir, "model.pt")
        # File .pt chỉ được ghi ra đĩa rồi mount chỉ đọc vào container, không mở bằng torch / ultralytics ở đây
        download_model_file(model_id, pt_path, pt_sha256)

        t0 = time.time()
        metadata = run_convert_container(pt_dir, out_dir, timeout_s, imgsz=imgsz, docker_bin=docker_bin)
        convert_ms = int((time.time() - t0) * 1000)

        onnx_path = os.path.join(out_dir, "model.onnx")
        onnx_sha = sha256_file(onnx_path)
        size = os.path.getsize(onnx_path)
        with open(onnx_path, "rb") as fh:
            data = fh.read()
        if storage is None or not storage.upload_bytes(bucket, object_key, data, content_type="application/octet-stream"):
            raise ModelJobError(ERR_MODEL_UPLOAD, f"Không upload được model.onnx lên {bucket}/{object_key}")

        # Giữ bản trong cache (đã biết sha256) để lần đổi model sau khỏi tải lại
        cache_path = cached_model_path(onnx_sha)
        if not os.path.isfile(cache_path):
            shutil.copyfile(onnx_path, cache_path)

        checked = validate_onnx_in_subprocess(cache_path, validate_timeout_s)
        return {
            "model_id": model_id,
            "bucket": bucket,
            "onnx_object_key": object_key,
            "onnx_sha256": onnx_sha,
            "onnx_size_bytes": size,
            "convert_ms": convert_ms,
            "convert_metadata": metadata,
            **checked,
        }
    finally:
        shutil.rmtree(work_dir, ignore_errors=True)


def validate_uploaded_model(model_id: str, sha256: str, timeout_s: Optional[float] = None) -> Dict[str, Any]:
    """Toàn bộ validate_model: tải (link mới) vào cache, kiểm sha256, kiểm ONNX trong tiến trình con."""
    if not is_sha256_hex(sha256):
        raise ModelJobError(ERR_MODEL_BAD_REQUEST, f"sha256 không hợp lệ: {sha256!r}")
    # Luôn lấy link mới và tải lại, kể cả khi cache đã có: kiểm đúng file đang nằm trên MinIO
    path = cached_model_path(sha256)
    download_model_file(model_id, path, sha256)
    checked = validate_onnx_in_subprocess(path, timeout_s)
    return {"model_id": model_id, "sha256": sha256.lower(), **checked}
