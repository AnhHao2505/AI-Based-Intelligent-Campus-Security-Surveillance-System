import io
import os
import time
import logging
from datetime import datetime, timezone, timedelta
import cv2
import numpy as np
from typing import Optional, List, Tuple
from minio.sse import SseS3
from ..config import settings

logger = logging.getLogger(__name__)


def _error_code(err: Exception) -> Optional[str]:
    """Mã lỗi S3 của minio.error.S3Error (vd. NotImplemented, KMS.NotFoundException); lỗi khác -> None."""
    code = getattr(err, "code", None)
    return code if isinstance(code, str) else None


def _is_sse_rejected(err: Exception) -> bool:
    """NFR-05: MinIO từ chối SSE (NotImplemented = chưa cấu hình KMS, hoặc lỗi KMS.*)."""
    code = _error_code(err)
    return code == "NotImplemented" or (code is not None and code.startswith("KMS"))


def _describe_error(err: Exception) -> str:
    """Mô tả lỗi để log, không chứa secret: lỗi S3 -> loại + mã; lỗi khác (mạng, I/O) -> loại + message."""
    code = _error_code(err)
    if code is not None:
        return f"{type(err).__name__} code={code}"
    return f"{type(err).__name__}: {err}"


class StorageService:
    """
    Module quản lý lưu trữ đối tượng MinIO S3-compatible (hỗ trợ mã hóa SSE-S3):
    1. Bucket 'face-profiles': Lưu ảnh mặt chính diện của sinh viên / nhân sự ({code}.jpg)
    2. Bucket 'security-evidence': Lưu ảnh & video bằng chứng vi phạm an ninh
    3. Bucket 'camera-recordings': Lưu video ghi hình định kỳ 1 phút/phân đoạn
    4. Bucket 'camera-snapshots': Lưu ảnh snapshot ROI & trích xuất qua Cloud-Edge MQTT RPC
    """
    def __init__(self):
        self.client = None
        self.is_connected = False
        self.bucket_faces = settings.MINIO_BUCKET_FACES
        self.bucket_evidence = settings.MINIO_BUCKET_EVIDENCE
        self.bucket_recordings = getattr(settings, "MINIO_BUCKET_RECORDINGS", "camera-recordings")
        self.bucket_snapshots = getattr(settings, "MINIO_BUCKET_SNAPSHOTS", "camera-snapshots")
        self._verified_buckets = set()
        self._init_minio()

    def _init_minio(self):
        if not settings.MINIO_ENABLED:
            logger.info("MinIO storage đang ở trạng thái TẮT.")
            return

        try:
            import urllib3
            from minio import Minio
            http_client = urllib3.PoolManager(
                timeout=urllib3.Timeout(connect=5.0, read=120.0),
                retries=urllib3.Retry(total=3, backoff_factor=0.5)
            )
            self.client = Minio(
                endpoint=settings.MINIO_ENDPOINT,
                access_key=settings.MINIO_ACCESS_KEY,
                secret_key=settings.MINIO_SECRET_KEY,
                secure=settings.MINIO_SECURE,
                http_client=http_client
            )
            for bucket in [self.bucket_faces, self.bucket_evidence, self.bucket_recordings, self.bucket_snapshots]:
                if not self.client.bucket_exists(bucket):
                    self.client.make_bucket(bucket)
                    logger.info(f"Đã tạo bucket mới: {bucket}")
                self._verified_buckets.add(bucket)

            self.is_connected = True
            logger.info(
                f"Kết nối MinIO thành công tới {settings.MINIO_ENDPOINT} "
                f"(Buckets: {self.bucket_faces}, {self.bucket_evidence}, {self.bucket_recordings}, {self.bucket_snapshots})"
            )
        except Exception as e:
            self.is_connected = False
            logger.warning(f"Không thể kết nối tới MinIO ({settings.MINIO_ENDPOINT}): {e}. Chuyển sang lưu ảnh local.")

    def _ensure_bucket_exists(self, bucket_name: str) -> bool:
        """Kiểm tra và đảm bảo bucket tồn tại với bộ nhớ đệm (tránh gọi lặp lại bucket_exists qua mạng - P1-04)."""
        if bucket_name in self._verified_buckets:
            return True
        if not self.client:
            return False
        try:
            if not self.client.bucket_exists(bucket_name):
                self.client.make_bucket(bucket_name)
            self._verified_buckets.add(bucket_name)
            return True
        except Exception as e:
            logger.warning(f"[StorageService] Không thể xác minh bucket {bucket_name}: {e}")
            return False

    def upload_bytes(self, bucket_name: str, object_name: str, data: bytes, content_type: str = "image/jpeg") -> bool:
        """
        Tải dữ liệu bytes lên MinIO với mã hóa SSE-S3 (NFR-05).
        Không có đường lưu dạng rõ: SSE bị từ chối -> trả False, log ERROR [NFR-05]; bên gọi xử lý như mọi lần upload lỗi.
        """
        if not data:
            return False
        if not self.is_connected or not self.client:
            self._init_minio()
        if not self.is_connected or not self.client:
            return False

        try:
            self._ensure_bucket_exists(bucket_name)
            self.client.put_object(
                bucket_name=bucket_name,
                object_name=object_name,
                data=io.BytesIO(data),
                length=len(data),
                content_type=content_type,
                sse=SseS3()
            )
            return True
        except Exception as e:
            if _is_sse_rejected(e):
                logger.error(
                    f"[NFR-05] MinIO từ chối mã hoá phía server SSE-S3 cho {bucket_name}/{object_name} "
                    f"({_describe_error(e)}): KHÔNG lưu dạng rõ, upload thất bại. Kiểm tra KMS của MinIO."
                )
            else:
                logger.error(f"[MINIO LỖI] upload_bytes thất bại ({bucket_name}/{object_name}): {_describe_error(e)}")
            return False

    def download_bytes(self, bucket_name: str, object_name: str) -> Optional[bytes]:
        """Tải nội dung nhị phân từ MinIO (phục vụ xử lý ảnh staging qua Cloud-Edge MQTT RPC)."""
        if not bucket_name or not object_name:
            return None
        if not self.is_connected or not self.client:
            self._init_minio()
        if not self.is_connected or not self.client:
            return None

        response = None
        try:
            response = self.client.get_object(bucket_name, object_name)
            return response.read()
        except Exception as e:
            logger.warning(f"[MINIO] Không thể tải object {bucket_name}/{object_name}: {e}")
            return None
        finally:
            if response is not None:
                try:
                    response.close()
                    response.release_conn()
                except Exception:
                    pass

    def upload_face_image(self, image_bytes: bytes, code: str, angle: str) -> Optional[str]:
        if not image_bytes:
            return None

        file_name = f"{code}_{angle}.jpg"
        object_name = f"{code}/{file_name}"

        if self.upload_bytes(self.bucket_faces, object_name, image_bytes, "image/jpeg"):
            schema = "https" if settings.MINIO_SECURE else "http"
            minio_url = f"{schema}://{settings.MINIO_ENDPOINT}/{self.bucket_faces}/{object_name}"
            logger.info(f"[MINIO SSE-S3] Đã lưu ảnh khuôn mặt hồ sơ : {minio_url}")
            return minio_url

        local_dir = os.path.join(os.getcwd(), "face_storage", code)
        os.makedirs(local_dir, exist_ok=True)
        local_path = os.path.join(local_dir, file_name)
        try:
            with open(local_path, "wb") as f:
                f.write(image_bytes)
            logger.info(f"[LOCAL STORAGE] Đã lưu ảnh khuôn mặt cục bộ: {local_path}")
            return local_path
        except Exception as e:
            logger.error(f"Lỗi khi ghi ảnh khuôn mặt local: {e}")
            return None

    def delete_face_profile(self, code: str) -> bool:
        if not self.is_connected or not self.client:
            self._init_minio()

        if self.is_connected and self.client:
            try:
                objects_to_delete = self.client.list_objects(self.bucket_faces, prefix=f"{code}/", recursive=True)
                for obj in objects_to_delete:
                    self.client.remove_object(self.bucket_faces, obj.object_name)
                    logger.info(f"[MINIO] Đã xóa ảnh hồ sơ: {obj.object_name}")
                return True
            except Exception as e:
                logger.error(f"[MINIO LỖI] Xóa ảnh hồ sơ thất bại: {e}")
                return False
        return False

    def precompute_evidence_key(
        self,
        camera_code: str,
        track_id: int,
        event_type: str = "INCIDENT",
        timestamp: Optional[float] = None
    ) -> Tuple[str, str, str, str]:
        """
        Tính trước thông tin object key của ảnh bằng chứng để gán vào alert.image_url ngay.
        Returns: (object_name, object_key, file_name, date_str)
        """
        t = time.localtime(timestamp) if timestamp else time.localtime()
        date_str = time.strftime("%Y-%m-%d", t)
        time_str = time.strftime("%H%M%S", t)
        file_name = f"{event_type}_Track{track_id}_{time_str}.jpg"
        object_name = f"{date_str}/{camera_code}/{file_name}"
        bucket = getattr(self, "bucket_evidence", "security-evidence")
        object_key = f"{bucket}/{object_name}"
        return object_name, object_key, file_name, date_str

    def save_local_snapshot(
        self,
        frame: np.ndarray,
        camera_code: str,
        file_name: str,
        date_str: str
    ) -> Optional[str]:
        """Lưu ảnh bằng chứng cục bộ khi upload MinIO thất bại (fallback)"""
        if frame is None or frame.size == 0:
            return None
        ret, buf = cv2.imencode(".jpg", frame, [int(cv2.IMWRITE_JPEG_QUALITY), 85])
        if not ret:
            return None
        file_bytes = buf.tobytes()
        local_dir = os.path.join(os.getcwd(), "evidence_snapshots", date_str, camera_code)
        os.makedirs(local_dir, exist_ok=True)
        local_path = os.path.join(local_dir, file_name)
        try:
            with open(local_path, "wb") as f:
                f.write(file_bytes)
            logger.info(f"[LOCAL STORAGE] Đã lưu ảnh bằng chứng cục bộ fallback: {local_path}")
            return local_path
        except Exception as e:
            logger.error(f"🚨 [StorageService] Lỗi khi ghi file local fallback: {e}")
            return None

    def upload_frame_evidence_with_key(
        self,
        frame: np.ndarray,
        camera_code: str,
        object_name: str,
        object_key: str,
        file_name: str,
        date_str: str
    ) -> Optional[str]:
        """
        Upload ảnh bằng chứng lên MinIO với key tính trước.
        Nếu thất bại: ghi log ERROR và fallback lưu vào ổ đĩa local.
        """
        if frame is None or frame.size == 0:
            return None

        ret, buf = cv2.imencode(".jpg", frame, [int(cv2.IMWRITE_JPEG_QUALITY), 85])
        if not ret:
            return None
        file_bytes = buf.tobytes()

        try:
            if self.upload_bytes(self.bucket_evidence, object_name, file_bytes, "image/jpeg"):
                logger.debug(f"[MINIO SSE-S3] Đã lưu ảnh bằng chứng vi phạm: {object_key}")
                return object_key
            else:
                logger.error(f"🚨 [StorageService] MinIO upload_bytes trả về False cho {object_key}")
        except Exception as e:
            logger.error(f"🚨 [StorageService] Lỗi khi upload ảnh bằng chứng lên MinIO ({object_key}): {e}")

        # Fallback lưu local nếu upload MinIO không thành công
        return self.save_local_snapshot(frame, camera_code, file_name, date_str)

    def upload_frame_evidence(
        self,
        frame: np.ndarray,
        camera_code: str,
        track_id: int,
        event_type: str = "INCIDENT"
    ) -> Optional[str]:
        object_name, object_key, file_name, date_str = self.precompute_evidence_key(
            camera_code, track_id, event_type
        )
        return self.upload_frame_evidence_with_key(
            frame, camera_code, object_name, object_key, file_name, date_str
        )

    def upload_video_file(self, file_path: str, bucket_name: str, object_name: str) -> bool:
        """
        Tải file video lên MinIO với mã hóa SSE-S3 (NFR-05, M1).
        Không có đường lưu dạng rõ: SSE bị từ chối -> trả False, log ERROR [NFR-05]; bên gọi giữ file local, không
        publish RECORDING_COMPLETED (incident_recorder / stream_recorder), như mọi lần upload lỗi.
        """
        if not file_path or not os.path.exists(file_path):
            logger.warning(f"⚠️ [MinIO] File video không tồn tại: {file_path}")
            return False

        if not self.is_connected or not self.client:
            self._init_minio()

        if self.is_connected and self.client:
            try:
                self._ensure_bucket_exists(bucket_name)

                self.client.fput_object(
                    bucket_name=bucket_name,
                    object_name=object_name,
                    file_path=file_path,
                    content_type="video/mp4",
                    sse=SseS3(),
                    part_size=5 * 1024 * 1024,
                    num_parallel_uploads=1
                )
                logger.debug(f"☁️ [MinIO SSE-S3] Đã tải video thành công lên bucket [{bucket_name}]: {object_name}")
                return True
            except Exception as e:
                if _is_sse_rejected(e):
                    logger.error(
                        f"[NFR-05] MinIO từ chối mã hoá phía server SSE-S3 cho video {bucket_name}/{object_name} "
                        f"({_describe_error(e)}): KHÔNG lưu dạng rõ, upload thất bại. Kiểm tra KMS của MinIO."
                    )
                else:
                    logger.error(
                        f"❌ [MinIO LỖI] Upload video thất bại ({file_path} -> {bucket_name}/{object_name}): "
                        f"{_describe_error(e)}"
                    )
                return False
        return False

    def _remove_recording_thumbnail(self, object_name: str) -> None:
        """Xoá một thumbnail ghi hình; lỗi chỉ ghi log để không chặn việc xoá các video còn lại."""
        try:
            self.client.remove_object(self.bucket_recordings, object_name)
            logger.debug(f"♻️ [Retention] Đã xóa thumbnail trên MinIO: {object_name}")
        except Exception as e:
            logger.warning(f"⚠️ [Retention] Không thể xóa thumbnail [{object_name}]: {e}")

    def enforce_recording_retention(
        self,
        camera_code: str,
        retention_hours: Optional[float] = None,
        max_segments: Optional[int] = None
    ) -> List[str]:
        """
        Tự động xoay vòng lưu trữ (Rolling Retention) cho bucket 'camera-recordings':
        Xoá các phân đoạn video định kỳ có thời gian lưu vượt quá retention_hours (mặc định đọc từ settings.RECORDING_RETENTION_HOURS hoặc 0.5 giờ).
        Nếu max_segments được truyền vào, áp dụng thêm giới hạn số lượng phân đoạn tối đa.
        Thumbnail .jpg cùng tên bị xoá theo video; thumbnail mồ côi (không còn .mp4) quá hạn cũng bị dọn.
        Trả về danh sách object_name video (.mp4) đã xóa — không gồm thumbnail, vì mỗi key được báo về Backend
        thành một sự kiện RECORDING_DELETED.
        """
        deleted_keys: List[str] = []
        if not self.is_connected or not self.client or not camera_code:
            return deleted_keys
        try:
            if retention_hours is None:
                retention_hours = float(getattr(settings, "RECORDING_RETENTION_HOURS", 0.5))
            if retention_hours <= 0:
                retention_hours = 0.5

            prefix = f"{camera_code.strip()}/"
            objs = list(self.client.list_objects(self.bucket_recordings, prefix=prefix, recursive=True))
            mp4_objs = [o for o in objs if o.object_name and o.object_name.lower().endswith(".mp4")]

            now_utc = datetime.now(timezone.utc)
            cutoff_utc = now_utc - timedelta(hours=retention_hours)

            to_delete = []
            for obj in mp4_objs:
                last_mod = getattr(obj, "last_modified", None)
                if last_mod is not None:
                    if last_mod.tzinfo is None:
                        last_mod = last_mod.replace(tzinfo=timezone.utc)
                    if last_mod < cutoff_utc:
                        to_delete.append(obj)

            # Nếu có cấu hình max_segments, kiểm tra số segment còn lại sau khi lọc theo giờ
            if max_segments is not None and max_segments > 0:
                remaining = [o for o in mp4_objs if o not in to_delete]
                if len(remaining) > max_segments:
                    remaining.sort(key=lambda x: getattr(x, "last_modified", None) or datetime.min.replace(tzinfo=timezone.utc))
                    excess = remaining[: len(remaining) - max_segments]
                    to_delete.extend(excess)

            # Thumbnail dùng chung tên với video, chỉ khác đuôi
            thumbs = {
                o.object_name[:-4]: o
                for o in objs
                if o.object_name and o.object_name.lower().endswith(".jpg")
            }

            for old_obj in to_delete:
                self.client.remove_object(self.bucket_recordings, old_obj.object_name)
                deleted_keys.append(old_obj.object_name)
                logger.info(f"♻️ [Retention] Đã xóa video định kỳ cũ trên MinIO (> {retention_hours}h): {old_obj.object_name}")
                thumb = thumbs.get(old_obj.object_name[:-4])
                if thumb is not None:
                    self._remove_recording_thumbnail(thumb.object_name)

            video_stems = {o.object_name[:-4] for o in mp4_objs}
            for stem, thumb in thumbs.items():
                last_mod = getattr(thumb, "last_modified", None)
                if stem in video_stems or last_mod is None:
                    continue
                if last_mod.tzinfo is None:
                    last_mod = last_mod.replace(tzinfo=timezone.utc)
                if last_mod < cutoff_utc:
                    self._remove_recording_thumbnail(thumb.object_name)
        except Exception as e:
            logger.warning(f"⚠️ [Retention] Không thể dẹp video cũ cho camera [{camera_code}]: {e}")
        return deleted_keys

# Global singleton instance for storage service
storage_service = StorageService()
