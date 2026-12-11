"""
G4 P2: tải, kiểm và chuyển file model do người dùng tải lên.

- Link tải lấy MỚI mỗi lần từ Backend: GET {BACKEND_API_URL}/api/internal/ai-models/{id}/download-url (X-Service-Key).
  Link là presigned URL của MinIO: không gửi X-Service-Key tới link đó và không ghi link ra log.
- Kiểm sha256 trong lúc tải (sai -> xoá file, báo lỗi).
- Kiểm ONNX trong TIẾN TRÌNH CON (model_validate_child.py), có timeout.
- Chuyển .pt -> .onnx trong container Docker không mạng (sandbox/Dockerfile.convert). File .pt KHÔNG BAO GIỜ được nạp
  bằng YOLO() trong tiến trình ai-service (pickle = chạy mã tuỳ ý).
- Bản .onnx đã chuyển đẩy lên bằng link PUT ký tạm: POST {BACKEND_API_URL}/api/internal/ai-models/{id}/converted-upload-url
  ?correlation_id=<corr> (X-Service-Key). Edge không dùng tài khoản MinIO để ghi file model.
"""
import hashlib
import json
import logging
import os
import shutil
import stat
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

# Mã lỗi theo docs/ai-model-rpc-contract.md §7 (Backend không phân nhánh theo mã, chỉ lưu "errorMessage (errorCode)").
ERR_MODEL_DOWNLOAD = "ERR_MODEL_DOWNLOAD"
ERR_MODEL_SHA256_MISMATCH = "ERR_MODEL_SHA_MISMATCH"
ERR_MODEL_INVALID = "ERR_MODEL_LOAD"
ERR_MODEL_TIMEOUT = "ERR_MODEL_TIMEOUT"
ERR_MODEL_VALIDATE_TIMEOUT = ERR_MODEL_TIMEOUT
ERR_MODEL_CONVERT_NO_DOCKER = "ERR_MODEL_CONVERT"      # thông điệp riêng: "Edge không có Docker để chuyển .pt"
ERR_MODEL_CONVERT_TIMEOUT = ERR_MODEL_TIMEOUT
ERR_MODEL_CONVERT_FAILED = "ERR_MODEL_CONVERT"
ERR_MODEL_UPLOAD = "ERR_MODEL_UPLOAD"
ERR_MODEL_BAD_REQUEST = "ERR_MODEL_BAD_REQUEST"         # payload thiếu / sai (không có trong bảng gợi ý của §7)


class ModelJobError(Exception):
    """Lỗi có mã cố định để trả trong reply RPC (errorCode / errorMessage)."""

    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code
        self.message = message


def remaining_model_time(deadline: Optional[float], what: str) -> float:
    """Thời gian còn lại theo đồng hồ monotonic; None dùng cho tải cache ngoài RPC."""
    if deadline is None:
        return float("inf")
    left = deadline - time.monotonic()
    if left <= 0:
        raise ModelJobError(ERR_MODEL_TIMEOUT, f"Hết thời gian cho phép trước khi {what}")
    return left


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
    path = os.path.expanduser(str(settings.MODEL_CACHE_DIR))
    os.makedirs(path, exist_ok=True)
    return path


def cached_model_path(sha256: str, suffix: str = ".onnx") -> str:
    return os.path.join(model_cache_dir(), f"{sha256.lower()}{suffix}")


# ----------------------------------------------------------------------
# Tải file
# ----------------------------------------------------------------------
def _backend_signed_url(method: str, path: str, params: Optional[Dict[str, str]], err_code: str,
                        what: str, *, deadline: Optional[float] = None) -> Dict[str, Any]:
    """
    Gọi API nội bộ của Backend (X-Service-Key) trả AiModelDownloadUrlResponse
    {model_id, object_key, sha256, format, url, expires_in_seconds} (bọc trong ApiResponse.data). Lỗi -> ModelJobError.
    """
    from ..utils.http_client import get_http_session

    backend_url = str(settings.BACKEND_API_URL).rstrip("/")
    endpoint = f"{backend_url}{path}"
    timeout = min(10.0, remaining_model_time(deadline, f"lấy {what}"))
    try:
        resp = get_http_session().request(
            method, endpoint, params=params,
            headers={INTERNAL_SERVICE_KEY_HEADER: settings.INTERNAL_SERVICE_KEY}, timeout=timeout,
        )
    except Exception as err:
        remaining_model_time(deadline, f"lấy {what}")
        raise ModelJobError(err_code, f"Không gọi được Backend lấy {what}: {type(err).__name__}")
    remaining_model_time(deadline, f"đọc {what}")
    if resp.status_code != 200:
        message = ""
        try:
            body = resp.json()
            message = str(body.get("message") or "") if isinstance(body, dict) else ""
        except Exception:
            pass
        raise ModelJobError(err_code, f"Backend trả HTTP {resp.status_code} khi lấy {what}" + (f": {message}" if message else ""))
    try:
        body = resp.json()
    except Exception:
        raise ModelJobError(err_code, f"Backend trả {what} không phải JSON")
    data = body.get("data", body) if isinstance(body, dict) else body
    if isinstance(data, str):
        data = {"url": data}
    if not isinstance(data, dict) or not isinstance(data.get("url"), str) or not data.get("url"):
        raise ModelJobError(err_code, f"Backend không trả {what}")
    return data


def fetch_download_url(model_id: str, *, deadline: Optional[float] = None) -> str:
    """GET /api/internal/ai-models/{id}/download-url: link tải mới (presigned, 5 phút). Lỗi -> ERR_MODEL_DOWNLOAD."""
    if not model_id:
        raise ModelJobError(ERR_MODEL_BAD_REQUEST, "Thiếu model_id")
    data = _backend_signed_url("GET", f"/api/internal/ai-models/{model_id}/download-url", None,
                               ERR_MODEL_DOWNLOAD, f"link tải model {model_id}", deadline=deadline)
    return data["url"]


def fetch_converted_upload_url(model_id: str, correlation_id: str, *,
                               deadline: Optional[float] = None) -> Dict[str, Any]:
    """
    POST /api/internal/ai-models/{id}/converted-upload-url?correlation_id=<corr>: link PUT ký tạm cho bản .onnx
    (khoá converted/<id>/<corr>.onnx do Backend định). Trả {url, object_key, ...}. Lỗi -> ERR_MODEL_UPLOAD.
    """
    if not correlation_id:
        raise ModelJobError(ERR_MODEL_BAD_REQUEST, "Thiếu correlation_id để lấy link tải lên bản .onnx")
    return _backend_signed_url("POST", f"/api/internal/ai-models/{model_id}/converted-upload-url",
                               {"correlation_id": correlation_id}, ERR_MODEL_UPLOAD, "link tải lên bản .onnx",
                               deadline=deadline)


def put_file_to_signed_url(url: str, path: str, timeout_s: float) -> None:
    """PUT file lên link ký tạm (requests thường: không gửi X-Service-Key, không ghi link ra log)."""
    import requests

    timeout = (min(10.0, timeout_s), timeout_s)
    try:
        with open(path, "rb") as fh:
            resp = requests.put(url, data=fh, timeout=timeout)
    except Exception as err:
        raise ModelJobError(ERR_MODEL_UPLOAD, f"Tải bản .onnx lên kho lưu trữ thất bại: {type(err).__name__}")
    if resp.status_code not in (200, 201, 204):
        raise ModelJobError(ERR_MODEL_UPLOAD, f"Tải bản .onnx lên kho lưu trữ thất bại (HTTP {resp.status_code})")


def _stream_to_file(url: str, dest_path: str, expected_sha256: Optional[str], *,
                    deadline: Optional[float] = None) -> str:
    """Tải url vào dest_path, băm trong lúc tải. Sai sha256 / quá cỡ -> xoá file, ném ModelJobError."""
    import requests

    max_bytes = int(settings.MODEL_MAX_DOWNLOAD_MB) * 1024 * 1024
    digest = hashlib.sha256()
    written = 0
    tmp_path = f"{dest_path}.part-{uuid.uuid4().hex[:8]}"
    remaining = remaining_model_time(deadline, "tải file model")
    timeout = (min(10.0, remaining), min(60.0, remaining))
    try:
        # requests thường (không dùng session có X-Service-Key): link presigned không cần, và không được lộ khoá
        with requests.get(url, stream=True, timeout=timeout) as resp:
            if resp.status_code != 200:
                raise ModelJobError(ERR_MODEL_DOWNLOAD, f"Tải file model thất bại (HTTP {resp.status_code})")
            with open(tmp_path, "wb") as fh:
                for chunk in resp.iter_content(chunk_size=1 << 20):
                    remaining_model_time(deadline, "tải xong file model")
                    if not chunk:
                        continue
                    written += len(chunk)
                    if written > max_bytes:
                        raise ModelJobError(ERR_MODEL_DOWNLOAD, f"File model vượt {max_bytes // (1024 * 1024)} MB")
                    digest.update(chunk)
                    fh.write(chunk)
        remaining_model_time(deadline, "tải xong file model")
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
        remaining_model_time(deadline, "tải xong file model")
        raise ModelJobError(ERR_MODEL_DOWNLOAD, f"Tải file model thất bại: {type(err).__name__}")
    finally:
        if os.path.exists(tmp_path):
            try:
                os.remove(tmp_path)
            except OSError:
                pass


def download_model_file(model_id: str, dest_path: str, expected_sha256: Optional[str], *,
                        deadline: Optional[float] = None) -> str:
    """Lấy link mới rồi tải về dest_path (kiểm sha256 nếu có). Trả sha256 thật."""
    url = fetch_download_url(model_id, deadline=deadline)
    sha = _stream_to_file(url, dest_path, expected_sha256, deadline=deadline)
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
    timeout = float(timeout_s if timeout_s else settings.MODEL_VALIDATE_TIMEOUT_SECONDS)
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


def _validate_sandbox_output(path: str, out_root: str, *, required: bool = True) -> bool:
    """Chỉ đọc file thường trong thư mục kết quả đã xác định trước khi chạy container."""
    name = os.path.basename(path)
    try:
        mode = os.lstat(path).st_mode
    except FileNotFoundError as err:
        if not required:
            return False
        raise ModelJobError(ERR_MODEL_CONVERT_FAILED, f"Container không tạo ra {name}") from err
    except OSError as err:
        raise ModelJobError(ERR_MODEL_CONVERT_FAILED, f"Không kiểm tra được đầu ra {name}") from err

    if not stat.S_ISREG(mode) or os.path.commonpath((out_root, os.path.realpath(path))) != out_root:
        raise ModelJobError(ERR_MODEL_CONVERT_FAILED, f"Đầu ra {name} không phải file thường trong thư mục kết quả")
    return True


def run_convert_container(pt_dir: str, out_dir: str, timeout_s: float, imgsz: int = 640,
                          image: Optional[str] = None, docker_bin: Optional[str] = None) -> Dict[str, Any]:
    """
    Chạy container chuyển /in/*.pt -> /out/model.onnx + /out/metadata.json. Trả metadata.
    Không có docker / quá thời gian / container lỗi -> ModelJobError.
    """
    docker_bin = docker_bin or find_docker()
    if not docker_bin:
        raise ModelJobError(ERR_MODEL_CONVERT_NO_DOCKER, "Edge không có Docker để chuyển .pt")
    image = image or str(settings.MODEL_CONVERT_IMAGE)
    container_name = f"icss-convert-{uuid.uuid4().hex[:12]}"
    out_root = os.path.realpath(out_dir)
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
    _validate_sandbox_output(onnx_path, out_root)
    metadata: Dict[str, Any] = {}
    meta_path = os.path.join(out_dir, "metadata.json")
    if _validate_sandbox_output(meta_path, out_root, required=False):
        try:
            with open(meta_path, "r", encoding="utf-8") as fh:
                loaded = json.load(fh)
            if isinstance(loaded, dict):
                metadata = loaded
        except Exception as err:
            logger.warning(f"⚠️ [ModelArtifacts] metadata.json của container không đọc được: {err}")
    return metadata


def convert_pt_model(model_id: str, pt_sha256: Optional[str], timeout_s: float, imgsz: int,
                     correlation_id: str, expected_object_key: Optional[str] = None) -> Dict[str, Any]:
    """
    Toàn bộ CONVERT_MODEL trong timeout_s (của lệnh, tính từ lúc nhận): kiểm docker -> tải .pt (link mới, kiểm sha256)
    -> container -> PUT .onnx lên link ký tạm của Backend. Trả data reply {object_key, sha256, size_bytes}.
    Không kiểm ONNX ở đây: Backend tạo bản model .onnx rồi gửi VALIDATE_MODEL riêng. Thư mục tạm luôn được xoá.
    """
    deadline = time.monotonic() + float(timeout_s)
    remaining_model_time(deadline, "bắt đầu chuyển model")
    docker_bin = find_docker()
    if not docker_bin:
        raise ModelJobError(ERR_MODEL_CONVERT_NO_DOCKER, "Edge không có Docker để chuyển .pt")
    work_dir = tempfile.mkdtemp(prefix="icss-convert-")
    try:
        pt_dir = os.path.join(work_dir, "in")
        out_dir = os.path.join(work_dir, "out")
        os.makedirs(pt_dir)
        os.makedirs(out_dir)
        out_root = os.path.realpath(out_dir)
        pt_path = os.path.join(pt_dir, "model.pt")
        # File .pt chỉ được ghi ra đĩa rồi mount chỉ đọc vào container, không mở bằng torch / ultralytics ở đây
        download_model_file(model_id, pt_path, pt_sha256, deadline=deadline)

        # Chừa thời gian để PUT file lên (tối đa 30 s hoặc 10% hạn của lệnh)
        reserve = min(30.0, float(timeout_s) * 0.1)
        container_timeout = remaining_model_time(deadline, "chạy container chuyển đổi") - reserve
        if container_timeout <= 0:
            raise ModelJobError(ERR_MODEL_CONVERT_TIMEOUT, "Không còn đủ thời gian để chuyển .pt sang .onnx")
        t0 = time.monotonic()
        metadata = run_convert_container(pt_dir, out_dir, container_timeout, imgsz=imgsz, docker_bin=docker_bin)
        convert_ms = int((time.monotonic() - t0) * 1000)

        onnx_path = os.path.join(out_dir, "model.onnx")
        _validate_sandbox_output(onnx_path, out_root)
        onnx_sha = sha256_file(onnx_path)
        size = os.path.getsize(onnx_path)

        target = fetch_converted_upload_url(model_id, correlation_id, deadline=deadline)
        object_key = str(target.get("object_key") or expected_object_key or "")
        if expected_object_key and object_key != expected_object_key:
            logger.warning(f"⚠️ [ModelArtifacts] Backend cấp khoá {object_key} khác output_object_key {expected_object_key}; "
                           "dùng khoá Backend cấp")
        _validate_sandbox_output(onnx_path, out_root)
        put_file_to_signed_url(target["url"], onnx_path, remaining_model_time(deadline, "tải bản .onnx lên"))
        remaining_model_time(deadline, "tải xong bản .onnx")

        # Giữ bản trong cache (đã biết sha256) để lần kiểm / đổi model sau khỏi tải lại
        cache_path = cached_model_path(onnx_sha)
        if not os.path.isfile(cache_path):
            shutil.copyfile(onnx_path, cache_path)
        logger.info(
            f"✅ [ModelArtifacts] Đã chuyển model {model_id} sang .onnx ({size} byte, sha256 {onnx_sha[:12]}…, "
            f"{convert_ms} ms, lớp: {len(metadata.get('class_names') or [])}) -> {object_key}"
        )
        return {"object_key": object_key, "sha256": onnx_sha, "size_bytes": size}
    finally:
        shutil.rmtree(work_dir, ignore_errors=True)


def _imgsz_int(raw: Any) -> Optional[int]:
    """Chuẩn hoá imgsz vuông của child thành một số nguyên dương."""
    values = raw if isinstance(raw, (list, tuple)) else [raw]
    if isinstance(raw, (list, tuple)) and len(raw) != 2:
        return None
    out: List[int] = []
    for v in values:
        try:
            iv = int(v)
        except (TypeError, ValueError):
            return None
        if iv <= 0:
            return None
        out.append(iv)
    if len(out) == 2 and out[0] != out[1]:
        raise ModelJobError(ERR_MODEL_INVALID, "non-square imgsz is not supported")
    return out[0]


def validate_uploaded_model(model_id: str, sha256: str, timeout_s: Optional[float] = None,
                            model_format: Optional[str] = None) -> Dict[str, Any]:
    """
    Toàn bộ VALIDATE_MODEL trong timeout_s: tải (link mới) vào cache, kiểm sha256, kiểm ONNX trong tiến trình con.
    Trả data reply {task, class_names, imgsz (số nguyên), infer_ms, ultralytics_version, sha256}. Việc so task / lớp
    person là của Backend (BR-AIM-07), edge chỉ báo đúng những gì model có.
    """
    deadline = time.monotonic() + float(timeout_s if timeout_s is not None else settings.MODEL_VALIDATE_TIMEOUT_SECONDS)
    fmt = str(model_format or "onnx").strip().lower()
    if fmt != "onnx":
        raise ModelJobError(ERR_MODEL_BAD_REQUEST, f"Edge chỉ kiểm được model ONNX, nhận format {fmt!r}")
    if not is_sha256_hex(sha256):
        raise ModelJobError(ERR_MODEL_BAD_REQUEST, f"sha256 không hợp lệ: {sha256!r}")
    # Luôn lấy link mới và tải lại, kể cả khi cache đã có (kể cả model đang chạy): kiểm đúng file đang nằm trên kho
    path = cached_model_path(sha256)
    actual_sha = download_model_file(model_id, path, sha256, deadline=deadline)
    checked = validate_onnx_in_subprocess(path, remaining_model_time(deadline, "kiểm model"))
    return {
        "task": checked.get("task"),
        "class_names": list(checked.get("class_names") or []),
        "imgsz": _imgsz_int(checked.get("imgsz")),
        "infer_ms": checked.get("infer_ms"),
        "ultralytics_version": checked.get("ultralytics_version"),
        "sha256": actual_sha.lower(),
    }
