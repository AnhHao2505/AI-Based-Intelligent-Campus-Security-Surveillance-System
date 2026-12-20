import os
from typing import List, Optional
from pydantic_settings import BaseSettings
from pydantic import Field, AliasChoices, model_validator

AI_SERVICE_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
REPO_DIR = os.path.dirname(AI_SERVICE_DIR)

# Header mang khoá dùng chung khi gọi endpoint nội bộ của Backend (check-entry, /api/internal/**)
INTERNAL_SERVICE_KEY_HEADER = "X-Service-Key"

class Settings(BaseSettings):
    APP_NAME: str = "Campus Security AI Service"
    DEBUG: bool = True
    
    # PostgreSQL Configuration
    DB_HOST: str = Field(default="localhost", validation_alias="DB_HOST")
    DB_PORT: int = Field(default=5432, validation_alias="DB_PORT")
    POSTGRES_USER: str = Field(default="sep", validation_alias="POSTGRES_USER")
    POSTGRES_PASSWORD: str = Field(..., validation_alias="POSTGRES_PASSWORD")
    POSTGRES_DB: str = Field(default="campus_security", validation_alias="POSTGRES_DB")

    # MQTT Configuration (Edge-Cloud Control Plane & Real-time Telemetry)
    MQTT_BROKER_HOST: str = Field(default="localhost", validation_alias="MQTT_BROKER_HOST")
    MQTT_BROKER_PORT: int = Field(default=1883, validation_alias="MQTT_BROKER_PORT")
    # Định danh edge trên broker (client id + edge_id của heartbeat). KHÔNG đọc MQTT_CLIENT_ID vì Backend cũng đọc biến đó:
    # dùng chung 1 file .env thì 2 client trùng id sẽ đá nhau khỏi broker liên tục.
    MQTT_CLIENT_ID: str = Field(default="campus-security-ai-service", validation_alias="MQTT_AI_CLIENT_ID")
    MQTT_TOPIC_ALERTS: str = "campus/alerts/incidents"
    MQTT_TOPIC_RECORDINGS: str = "campus/recordings/completed"
    MQTT_TOPIC_HEALTH: str = "campus/cameras/{camera_id}/health"
    MQTT_ENABLED: bool = Field(default=True, validation_alias="MQTT_ENABLED")
    MQTT_USERNAME: str = Field(default="icss-ai", validation_alias="MQTT_AI_USERNAME")
    MQTT_PASSWORD: str = Field(default="", validation_alias="MQTT_AI_PASSWORD")
    # Outbox SQLite: cảnh báo được lưu bền trước khi gửi, gửi lại tới khi broker xác nhận (PUBACK)
    MQTT_OUTBOX_PATH: str = Field(default="data/mqtt_outbox.sqlite3", validation_alias="MQTT_OUTBOX_PATH")
    MQTT_OUTBOX_FLUSH_SECONDS: float = Field(default=5.0, validation_alias="MQTT_OUTBOX_FLUSH_SECONDS")
    MQTT_OUTBOX_INFLIGHT_TIMEOUT_SECONDS: float = Field(default=30.0, validation_alias="MQTT_OUTBOX_INFLIGHT_TIMEOUT_SECONDS")
    MQTT_OUTBOX_MAX_ROWS: int = Field(default=10000, validation_alias="MQTT_OUTBOX_MAX_ROWS")
    MQTT_OUTBOX_MAX_AGE_HOURS: float = Field(default=24.0, validation_alias="MQTT_OUTBOX_MAX_AGE_HOURS")
    EDGE_HEARTBEAT_SECONDS: float = Field(default=30.0, validation_alias="EDGE_HEARTBEAT_SECONDS")
    # MQTT TLS & Transport (M1)
    MQTT_TLS_ENABLED: bool = Field(default=False, validation_alias="MQTT_TLS_ENABLED")
    MQTT_TLS_CA_PATH: Optional[str] = Field(default=None, validation_alias="MQTT_TLS_CA_PATH")
    MQTT_TLS_INSECURE: bool = Field(default=False, validation_alias="MQTT_TLS_INSECURE")
    MQTT_TRANSPORT: str = Field(default="tcp", validation_alias="MQTT_TRANSPORT")

    # MediaMTX Edge & Cloud Relay Configuration
    MEDIAMTX_API_URL: str = Field(default="http://localhost:9997", validation_alias="MEDIAMTX_API_URL")
    MEDIAMTX_RTSP_URL: str = Field(default="rtsp://localhost:8554", validation_alias="MEDIAMTX_RTSP_URL")
    CLOUD_MEDIAMTX_RTSP_URL: str = Field(default="", validation_alias="CLOUD_MEDIAMTX_RTSP_URL")
    
    # MinIO Storage Configuration (Bắt buộc đọc credentials từ biến môi trường, không để default trong source)
    MINIO_ENDPOINT: str = Field(default="localhost:9000", validation_alias="MINIO_ENDPOINT")
    MINIO_ACCESS_KEY: str = Field(..., validation_alias=AliasChoices("MINIO_ROOT_USER", "MINIO_ACCESS_KEY"))
    MINIO_SECRET_KEY: str = Field(..., min_length=8, validation_alias=AliasChoices("MINIO_ROOT_PASSWORD", "MINIO_SECRET_KEY"))
    MINIO_BUCKET_FACES: str = "face-profiles"
    MINIO_BUCKET_EVIDENCE: str = "security-evidence"
    MINIO_BUCKET_RECORDINGS: str = "camera-recordings"
    MINIO_BUCKET_SNAPSHOTS: str = "camera-snapshots"
    MINIO_SECURE: bool = Field(default=False, validation_alias="MINIO_SECURE")
    MINIO_ENABLED: bool = Field(default=True, validation_alias="MINIO_ENABLED")
    
    # AI Models Paths (Đường dẫn nhất quán dựa trên thư mục gốc ai-service)
    MODEL_YOLO_PATH: str = Field(
        default=os.path.join(AI_SERVICE_DIR, "models", "yolo26n.pt") if os.path.exists(os.path.join(AI_SERVICE_DIR, "models", "yolo26n.pt")) else "yolo26n.pt",
        validation_alias="MODEL_YOLO_PATH"
    )
    # G4 P2/P3: model tải lên. Tham số vận hành của edge (không phải nghiệp vụ), override bằng env.
    # Cache model ONNX đã kiểm sha256: <MODEL_CACHE_DIR>/<sha256>.onnx
    MODEL_CACHE_DIR: str = Field(default="~/.icss/models", validation_alias="MODEL_CACHE_DIR")
    # Image Docker sandbox chuyển .pt -> .onnx (build bằng ai-service/sandbox/build.sh)
    MODEL_CONVERT_IMAGE: str = Field(default="icss-model-convert:latest", validation_alias="MODEL_CONVERT_IMAGE")
    MODEL_CONVERT_TIMEOUT_SECONDS: float = Field(default=600.0, validation_alias="MODEL_CONVERT_TIMEOUT_SECONDS")
    MODEL_VALIDATE_TIMEOUT_SECONDS: float = Field(default=120.0, validation_alias="MODEL_VALIDATE_TIMEOUT_SECONDS")
    # Chặn file tải về quá lớn (MB) để không làm đầy đĩa edge
    MODEL_MAX_DOWNLOAD_MB: int = Field(default=500, validation_alias="MODEL_MAX_DOWNLOAD_MB")
    # G4 PA3: chờ tối đa (giây) một khung không còn track (person / LOG_ONLY / ALERT) rồi mới thay model; quá thì ép thay.
    # 0 = thay ngay ở frame kế. Backend gửi qua config/system (khoá model_swap_max_wait_seconds, AI_CONFIG)
    AI_MODEL_SWAP_MAX_WAIT_SECONDS: int = Field(default=120, ge=0, le=1800, validation_alias="AI_MODEL_SWAP_MAX_WAIT_SECONDS")
    MODEL_SCRFD_PATH: str = Field(
        default=os.path.join(AI_SERVICE_DIR, "models", "scrfd_2.5g_bnkps.onnx"),
        validation_alias="MODEL_SCRFD_PATH"
    )
    MODEL_FACE_DETECTOR_PATH: str = Field(
        default=os.path.join(AI_SERVICE_DIR, "models", "scrfd_2.5g_bnkps.onnx"),
        validation_alias="MODEL_FACE_DETECTOR_PATH"
    )
    MODEL_ARCFACE_PATH: str = Field(
        default=os.path.join(AI_SERVICE_DIR, "models", "w600k_r50.onnx"),
        validation_alias="MODEL_ARCFACE_PATH"
    )
    # MiniFASNet (chống giả mạo bằng ảnh in), tạo bằng tools/export_minifasnet_onnx.py. Thiếu file -> chỉ chạy lớp kiểm tra màu
    MODEL_LIVENESS_V2_PATH: str = Field(
        default=os.path.join(AI_SERVICE_DIR, "models", "minifasnet_v2_2.7_80x80.onnx"),
        validation_alias="MODEL_LIVENESS_V2_PATH"
    )
    MODEL_LIVENESS_V1SE_PATH: str = Field(
        default=os.path.join(AI_SERVICE_DIR, "models", "minifasnet_v1se_4.0_80x80.onnx"),
        validation_alias="MODEL_LIVENESS_V1SE_PATH"
    )
    AI_DEVICE: str = Field(default="auto", validation_alias="AI_DEVICE")
    AI_PREFER_GPU: bool = Field(default=True, validation_alias="AI_PREFER_GPU")
    DEFAULT_CAMERA_CODE: Optional[str] = Field(default=None, validation_alias="DEFAULT_CAMERA_CODE")
    
    # AI Thresholds & Business Rules
    DEFAULT_DETECTION_CONFIDENCE: float = Field(default=0.35, validation_alias="DEFAULT_DETECTION_CONFIDENCE")
    YOLO_OPEN_VOCAB_CLASSES: List[str] = Field(
        default=["person", "animal"],
        validation_alias="YOLO_OPEN_VOCAB_CLASSES"
    )
    # Mặc định khởi động trước khi nhận ngưỡng từ AI Profile.
    ANIMAL_DETECTION_CONFIDENCE: float = Field(default=0.25, validation_alias="ANIMAL_DETECTION_CONFIDENCE")
    # Track đang là động vật chỉ đổi sang người khi YOLO thấy "person" đủ N frame liên tiếp (chiều ngược lại cũng 3 frame).
    # 20/12 CAM-0016: chó trên màn hình điện thoại, 1 frame tay cầm điện thoại bị nhận "person" 0.46 -> lật UNKNOWN ngay.
    AI_ANIMAL_TO_PERSON_MIN_FRAMES: int = Field(default=3, validation_alias="AI_ANIMAL_TO_PERSON_MIN_FRAMES")
    # Sau khi đổi động vật -> người, giữ ĐANG XÁC THỰC thêm N giây trước khi được chốt UNKNOWN / đột nhập ngoài giờ
    AI_ANIMAL_TO_PERSON_UNKNOWN_HOLD_SECONDS: float = Field(default=3.0, validation_alias="AI_ANIMAL_TO_PERSON_UNKNOWN_HOLD_SECONDS")
    DRAW_ONLY_IN_ROI: bool = Field(default=False, validation_alias="DRAW_ONLY_IN_ROI")
    DEFAULT_FACE_CONFIDENCE: float = Field(default=0.45, validation_alias="DEFAULT_FACE_CONFIDENCE")
    DEFAULT_FACE_NMS_THRESHOLD: float = 0.30
    FACE_MATCH_THRESHOLD: float = Field(default=0.50, validation_alias="FACE_MATCH_THRESHOLD")
    FACE_REVERIFY_SCORE_THRESHOLD: float = Field(default=0.82, validation_alias="FACE_REVERIFY_SCORE_THRESHOLD")
    FACE_REVERIFY_MIN_INTERVAL_SECONDS: float = Field(default=3.0, validation_alias="FACE_REVERIFY_MIN_INTERVAL_SECONDS")
    # Danh tính kế thừa chỉ bị gỡ khi quét lại ra điểm cao nhất DƯỚI mức này (rõ là người khác) 2 lần.
    # Đo trên CAM-002 (14/11/2026): người sai cao nhất 0.308 (99% < 0.27); người thật nghiêng mặt thường 0.30-0.50.
    # Đo trên CAM-005 (16/12/2026): người thật nghiêng mặt / mặt chất lượng thấp có lúc ra 0.18-0.30 (bị gỡ nhầm ở 0.30),
    # nên hạ xuống 0.20: người lạ thật thường ra điểm sát 0.
    FACE_REVOKE_MAX_SCORE: float = Field(default=0.20, validation_alias="FACE_REVOKE_MAX_SCORE")
    FACE_SCAN_THROTTLING_ENABLED: bool = Field(default=True, validation_alias="FACE_SCAN_THROTTLING_ENABLED")
    FACE_SCAN_INITIAL_INTERVAL: float = Field(default=0.05, validation_alias="FACE_SCAN_INITIAL_INTERVAL")
    FACE_SCAN_INITIAL_WINDOW_SECONDS: float = Field(default=2.0, validation_alias="FACE_SCAN_INITIAL_WINDOW_SECONDS")
    FACE_SCAN_BACKOFF_INTERVAL: float = Field(default=0.05, validation_alias="FACE_SCAN_BACKOFF_INTERVAL")
    FACE_MIN_CROP_SIZE: int = Field(default=24, validation_alias="FACE_MIN_CROP_SIZE")
    FACE_CROP_UPSCALE_THRESHOLD: int = Field(default=160, validation_alias="FACE_CROP_UPSCALE_THRESHOLD")
    # Crop nửa trên cơ thể có cạnh dài > giá trị này thì thu nhỏ trước khi chạy Face Detector (camera độ phân giải cao). 0 = tắt
    FACE_CROP_MAX_DIM: int = Field(default=480, validation_alias="FACE_CROP_MAX_DIM")
    # SCRFD: đệm mọi ảnh <= cạnh này về đúng kích thước vuông cố định (ONNX CUDA chậm ~5 lần khi input đổi cỡ). 0 = tắt
    FACE_DETECT_FIXED_INPUT: int = Field(default=480, validation_alias="FACE_DETECT_FIXED_INPUT")
    # Việc #1: người đứng gần nhau dùng chung một lần SCRFD khi vùng gộp (ở độ phân giải của crop cần phóng to nhất)
    # vừa khung FACE_DETECT_FIXED_INPUT. Tắt = quét từng người như trước.
    FACE_DETECT_MERGE_NEARBY_CROPS: bool = Field(default=True, validation_alias="FACE_DETECT_MERGE_NEARBY_CROPS")
    # Việc #2: ArcFace (và MiniFASNet nếu model có batch động) chạy một lần cho mọi khuôn mặt của khung hình.
    FACE_MATCH_BATCH: bool = Field(default=True, validation_alias="FACE_MATCH_BATCH")
    # Ảnh đăng ký khuôn mặt có cạnh dài > giá trị này thì tự động thu nhỏ về ngưỡng này trước khi đưa vào SCRFD. 0 = tắt
    FACE_REGISTRATION_MAX_DIM: int = Field(default=640, validation_alias="FACE_REGISTRATION_MAX_DIM")
    # Chỉ luồng đăng ký / gắn ảnh: ảnh đã bị thu về FACE_REGISTRATION_MAX_DIM thì chạy thêm 1 lượt SCRFD ở cạnh dài này
    # để đếm mặt phụ nhỏ (bị mất khi thu nhỏ). Không ảnh hưởng camera trực tiếp. 0 hoặc <= FACE_REGISTRATION_MAX_DIM = tắt
    FACE_REGISTRATION_COUNT_MAX_DIM: int = Field(default=1280, validation_alias="FACE_REGISTRATION_COUNT_MAX_DIM")
    FACE_MIN_LAPLACIAN_VARIANCE: float = Field(default=15.0, validation_alias="FACE_MIN_LAPLACIAN_VARIANCE")
    # Chống giả mạo bằng ảnh in (src/core/face_liveness.py), chỉ chạy khi ArcFace đã khớp ra danh tính.
    #   off: tắt. enforce: khung hình bị kết luận ảnh in thì bỏ kết quả khớp của khung đó;
    #   track có >= FACE_LIVENESS_SPOOF_FRAMES khung ảnh in LIÊN TIẾP thì bị khoá danh tính
    #   (xử lý như người lạ) tới khi mất dấu.
    FACE_LIVENESS_MODE: str = Field(default="enforce", validation_alias="FACE_LIVENESS_MODE")
    FACE_LIVENESS_SPOOF_FRAMES: int = Field(default=2, validation_alias="FACE_LIVENESS_SPOOF_FRAMES")
    # enforce: mặt khớp danh tính nhưng quá nhỏ để kiểm tra người thật (FACE_TOO_SMALL), track chưa từng qua LIVE
    #   -> CHỜ XÁC MINH: chưa nhận danh tính, giữ trạng thái ĐANG KIỂM TRA thêm tối đa chừng này giây (tính sau
    #   thời gian đệm ACCESS_RESOLUTION_GRACE_PERIOD_SECONDS) để người đó tiến lại gần. Có LIVE -> nhận danh tính;
    #   hết giờ -> xử lý như người lạ (UNKNOWN_PERSON -> sự cố). 0 = tắt (mặt nhỏ vẫn cho khớp như trước).
    #   Backend gửi xuống từ khoá AI_LIVENESS_PENDING_MAX_SECONDS (admin chỉnh 1-3 giây), giá trị đó ghi đè .env.
    FACE_LIVENESS_PENDING_MAX_SECONDS: float = Field(default=3.0, validation_alias="FACE_LIVENESS_PENDING_MAX_SECONDS")
    # MiniFASNet (lớp duy nhất): chỉ chạy khi mặt >= cạnh này; điểm "thật" < THRESHOLD -> ảnh in.
    # Hạ 64 -> 32 (20/12/2026): 64 làm mặt khớp danh tính ở xa bị CHỜ XÁC MINH rồi thành người lạ. Đo trên bản ghi
    # CAM-0016 (1920x1080, toàn người thật): mặt >= 40 px có 0% khung bị chấm là ảnh in, 32-39 px 1.5% khung (khoá danh
    # tính cần FACE_LIVENESS_SPOOF_FRAMES khung liên tiếp); dưới 32 px điểm "thật" tụt rõ (p10 ~0.5).
    FACE_LIVENESS_MODEL_MIN_FACE_PX: int = Field(default=32, validation_alias="FACE_LIVENESS_MODEL_MIN_FACE_PX")
    # Mặc định 0.3 (trước 0.5: mặt thật quay mặt / chuyển động hay bị đo 0.4-0.5 rồi khoá nhầm thành ảnh in, CAM-005 16/12).
    # Backend gửi xuống từ khoá AI_LIVENESS_MODEL_THRESHOLD ("Độ nhạy phát hiện giả mạo khuôn mặt", admin chỉnh 0.25-0.40),
    # giá trị đó ghi đè .env.
    FACE_LIVENESS_MODEL_THRESHOLD: float = Field(default=0.3, validation_alias="FACE_LIVENESS_MODEL_THRESHOLD")
    ANALYSIS_MAX_FPS: float = Field(default=30.0, validation_alias="ANALYSIS_MAX_FPS")
    AI_PERF_LOG_INTERVAL_SECONDS: float = Field(default=1.0, validation_alias="AI_PERF_LOG_INTERVAL_SECONDS")
    UPPER_BODY_CROP_RATIO: float = 0.60
    DEFAULT_AFTER_HOUR_START: str = "22:00"
    DEFAULT_AFTER_HOUR_END: str = "06:00"

    @model_validator(mode="after")
    def validate_after_hours_not_equal(self):
        start = (self.DEFAULT_AFTER_HOUR_START or "").strip()
        end = (self.DEFAULT_AFTER_HOUR_END or "").strip()
        if start and end and start == end:
            raise ValueError(
                f"DEFAULT_AFTER_HOUR_START ({start}) và DEFAULT_AFTER_HOUR_END ({end}) không được trùng nhau!"
            )
        return self
    NIGHT_ALLOWED_ACCESS_SOURCES: List[str] = Field(
        default=["ASSIGNED_PERSONNEL", "ACCESS_REQUEST", "GUEST_VISIT", "INCIDENT_RESPONSE"],
        validation_alias="NIGHT_ALLOWED_ACCESS_SOURCES"
    )
    # V142: tham số kỹ thuật, đọc từ .env (không còn trên màn Cấu hình). 4.0 > 2.0s ByteTrack nhớ người mất dấu,
    # để engine còn giữ danh tính khi ByteTrack trả lại đúng ID cũ (motion gating / FPS thực thấp hơn analysis_fps).
    DEFAULT_TRACK_MAX_INACTIVE_SECONDS: float = Field(default=4.0, validation_alias="DEFAULT_TRACK_MAX_INACTIVE_SECONDS")
    DEFAULT_UNKNOWN_ALERT_COOLDOWN_SECONDS: float = 30.0
    DEFAULT_UNAUTHORIZED_ALERT_COOLDOWN_SECONDS: float = Field(default=60.0, validation_alias="DEFAULT_UNAUTHORIZED_ALERT_COOLDOWN_SECONDS")
    ACCESS_RESOLUTION_GRACE_PERIOD_SECONDS: float = Field(default=1.5, validation_alias="ACCESS_RESOLUTION_GRACE_PERIOD_SECONDS")
    ACCESS_RESOLUTION_HOLD_SECONDS: float = Field(default=1.0, validation_alias="ACCESS_RESOLUTION_HOLD_SECONDS")
    CAMERA_UNKNOWN_ALERT_MIN_INTERVAL_SECONDS: float = Field(default=3.0, validation_alias="CAMERA_UNKNOWN_ALERT_MIN_INTERVAL_SECONDS")
    # Thời gian giữ dấu đỏ "Mất dấu trước khi xác thực xong" trên AI View. Từ V197 chỉnh ở .env, không còn trên màn hình quản trị
    UNKNOWN_MARKER_SECONDS: float = Field(default=3.0, validation_alias="UNKNOWN_MARKER_SECONDS")
    # Cấu hình ghi hình sự cố an ninh (Incident Recording)
    INCIDENT_RECORDING_START_DELAY_SECONDS: float = Field(default=0.0, validation_alias="INCIDENT_RECORDING_START_DELAY_SECONDS")
    INCIDENT_RECORDING_NO_DETECTION_TIMEOUT_SECONDS: float = Field(default=0.0, validation_alias="INCIDENT_RECORDING_NO_DETECTION_TIMEOUT_SECONDS")
    INCIDENT_RECORDING_MAX_DURATION_SECONDS: float = Field(default=300.0, validation_alias="INCIDENT_RECORDING_MAX_DURATION_SECONDS")
    # V125 / V151: khoảng cách tối thiểu giữa 2 cảnh báo vật chuyển động lạ trên cùng camera (mặc định 30s, sửa được trên màn Cấu hình)
    SUSPICIOUS_MOTION_COOLDOWN_SECONDS: float = Field(default=30.0, validation_alias="SUSPICIOUS_MOTION_COOLDOWN_SECONDS")
    # Chuyển động liên tục tối thiểu (giây) mới tính là chuyển động lạ. Từ V197 chỉnh ở .env
    SUSPICIOUS_MOTION_MIN_DURATION: float = Field(default=0.5, validation_alias="SUSPICIOUS_MOTION_MIN_DURATION")
    SUSPICIOUS_MOTION_GAP_TOLERANCE: float = Field(default=0.6, validation_alias="SUSPICIOUS_MOTION_GAP_TOLERANCE")
    # G1 (TH4): chuyển động đủ SUSPICIOUS_MOTION_MIN_DURATION thì chờ thêm chừng này giây; YOLO thấy người trùng vùng chuyển động -> huỷ. Từ V197 chỉnh ở .env
    SUSPICIOUS_MOTION_CONFIRM_SECONDS: float = Field(default=1.0, validation_alias="SUSPICIOUS_MOTION_CONFIRM_SECONDS")
    MAX_MOTION_TRACK_HOLD_SECONDS: float = Field(default=1.0, validation_alias="MAX_MOTION_TRACK_HOLD_SECONDS")
    MOTION_GATING_HEARTBEAT_SECONDS: float = Field(default=4.0, validation_alias="MOTION_GATING_HEARTBEAT_SECONDS")
    MIN_MOTION_AREA: int = Field(default=3000, validation_alias="MIN_MOTION_AREA")
    TIMEZONE: str = "Asia/Ho_Chi_Minh"
    AI_LOG_LEVEL: str = Field(default="INFO", validation_alias="AI_LOG_LEVEL")
    AI_LOG_TERMINAL_COLORS: bool = Field(default=True, validation_alias="AI_LOG_TERMINAL_COLORS")
    AI_LOG_VERBOSE_FRAMES: bool = Field(default=False, validation_alias="AI_LOG_VERBOSE_FRAMES")
    # G1: log DEBUG theo từng track (số frame detect, frame đầu có track_id, lúc vào / ra ROI, bước chân lớn nhất)
    # để đo tốc độ chạy tối đa hệ thống còn bắt được. Tắt mặc định; bật: AI_TRACK_DEBUG_LOG=true
    AI_TRACK_DEBUG_LOG: bool = Field(default=False, validation_alias="AI_TRACK_DEBUG_LOG")
    # Khử trùng lặp track: hai khung chồng nhau chỉ được coi là CÙNG một người khi đáy khung (chân) lệch không quá
    # giá trị này x chiều cao khung thấp hơn VÀ chiều cao hai khung lệch không quá mức đó; ngược lại là hai người
    # đứng trước sau. Tham số kỹ thuật, đo lại khi có video thật.
    AI_TRACK_DEDUP_FOOT_TOLERANCE: float = Field(default=0.15, validation_alias="AI_TRACK_DEDUP_FOOT_TOLERANCE")
    # Người chưa xác thực biến mất ngay sau lưng một người khác vẫn đang thấy (khung cũ bị khung đó che >= tỉ lệ dưới):
    # là bị che khuất, chưa phải đi mất. Chờ thêm tối đa chừng này giây (tính từ lúc mất dấu) để người đó hiện lại /
    # bộ phát hiện trà trộn kết luận, rồi mới chốt "Mất dấu trước khi xác thực". Tham số kỹ thuật.
    AI_OCCLUDED_VANISH_HOLD_SECONDS: float = Field(default=3.5, validation_alias="AI_OCCLUDED_VANISH_HOLD_SECONDS")
    AI_OCCLUDED_VANISH_MIN_COVER: float = Field(default=0.30, validation_alias="AI_OCCLUDED_VANISH_MIN_COVER")
    # So track đã mất dấu với khung mới: chân người dịch được tối đa chừng này lần chiều cao khung mỗi giây
    # (cộng thêm sai số ở trên); lùi ra xa hơn mức đó là người khác. Tham số kỹ thuật, đo lại khi có video thật.
    AI_TRACK_MAX_FOOT_SPEED_RATIO: float = Field(default=1.0, validation_alias="AI_TRACK_MAX_FOOT_SPEED_RATIO")
    # Luật ra ở mép khung: track mất dấu khi bbox chạm một trong 4 mép (trong AI_TRACK_EDGE_MARGIN_RATIO x kích thước
    # khung theo trục đó) và tâm bbox đang dịch ra phía mép ít nhất AI_TRACK_EDGE_EXIT_MIN_MOVE_RATIO x kích thước bbox trong
    # AI_TRACK_EDGE_EXIT_WINDOW_SECONDS cuối -> coi là đã ra khỏi khung: track mới xuất hiện sau đó không kế thừa
    # danh tính / cờ cảnh báo / anchor cooldown của nó theo vị trí (vẫn kế thừa khi mặt khớp cùng mã người).
    # Đổi lại: người thò ra mép rồi quay vào bị xác thực lại và có thể bị báo lại. Tham số kỹ thuật.
    AI_TRACK_EDGE_EXIT_ENABLED: bool = Field(default=True, validation_alias="AI_TRACK_EDGE_EXIT_ENABLED")
    AI_TRACK_EDGE_MARGIN_RATIO: float = Field(default=0.03, validation_alias="AI_TRACK_EDGE_MARGIN_RATIO")
    AI_TRACK_EDGE_EXIT_MIN_MOVE_RATIO: float = Field(default=0.10, validation_alias="AI_TRACK_EDGE_EXIT_MIN_MOVE_RATIO")
    AI_TRACK_EDGE_EXIT_WINDOW_SECONDS: float = Field(default=1.0, validation_alias="AI_TRACK_EDGE_EXIT_WINDOW_SECONDS")

    # Nghi ngờ người nấp / bám đuôi sau người có quyền (core/tailgating_detector.py, Co-Moving Wake & Shadow Tracking).
    # AI_TAILGATING_COOLDOWN_SECONDS do Backend gửi xuống (system_configurations); các tham số dưới đọc mặc định ở code / .env.
    # 16/12/2026: nới để dễ bắt hơn (giá trị cũ ghi ở cuối dòng). Đổi lại: hai người đi cùng nhau dễ bị báo nhầm hơn.
    AI_TAILGATING_OCCLUSION_RATIO: float = Field(default=0.10, validation_alias="AI_TAILGATING_OCCLUSION_RATIO")  # cũ 0.15
    AI_TAILGATING_MIN_DURATION_SECONDS: float = Field(default=0.3, validation_alias="AI_TAILGATING_MIN_DURATION_SECONDS")  # cũ 0.4
    AI_TAILGATING_MIN_FRAMES: float = Field(default=2, validation_alias="AI_TAILGATING_MIN_FRAMES")  # cũ 3
    AI_TAILGATING_REAPPEAR_SECONDS: float = Field(default=2.0, validation_alias="AI_TAILGATING_REAPPEAR_SECONDS")
    AI_TAILGATING_REAPPEAR_RADIUS_RATIO: float = Field(default=0.5, validation_alias="AI_TAILGATING_REAPPEAR_RADIUS_RATIO")
    AI_TAILGATING_COOLDOWN_SECONDS: float = Field(default=10.0, validation_alias="AI_TAILGATING_COOLDOWN_SECONDS")
    AI_TAILGATING_GAP_TOLERANCE_SECONDS: float = Field(default=0.7, validation_alias="AI_TAILGATING_GAP_TOLERANCE_SECONDS")
    AI_TAILGATING_MOTION_WINDOW_SECONDS: float = Field(default=1.5, validation_alias="AI_TAILGATING_MOTION_WINDOW_SECONDS")
    AI_TAILGATING_MIN_MOVE_RATIO: float = Field(default=0.04, validation_alias="AI_TAILGATING_MIN_MOVE_RATIO")  # cũ 0.08
    AI_TAILGATING_MIN_COSINE: float = Field(default=0.20, validation_alias="AI_TAILGATING_MIN_COSINE")  # cũ 0.40
    # Bán kính "đang ở gần" người dẫn đường (SWALLOWED, ảnh bằng chứng). Tên giữ từ nhánh TRAILING đã bỏ (17/12/2026).
    AI_TAILGATING_TRAILING_RADIUS_RATIO: float = Field(default=1.6, validation_alias="AI_TAILGATING_TRAILING_RADIUS_RATIO")  # cũ 1.15
    AI_TAILGATING_CLUSTER_LINK_RADIUS_RATIO: float = Field(default=1.10, validation_alias="AI_TAILGATING_CLUSTER_LINK_RADIUS_RATIO")
    AI_TAILGATING_PEEL_OFF_RADIUS_RATIO: float = Field(default=1.2, validation_alias="AI_TAILGATING_PEEL_OFF_RADIUS_RATIO")  # cũ 0.80
    AI_TAILGATING_LEAD_EXIT_GRACE_SECONDS: float = Field(default=3.0, validation_alias="AI_TAILGATING_LEAD_EXIT_GRACE_SECONDS")  # cũ 2.0
    AI_TAILGATING_SWALLOW_WINDOW_SECONDS: float = Field(default=2.0, validation_alias="AI_TAILGATING_SWALLOW_WINDOW_SECONDS")
    AI_TAILGATING_SWALLOW_CREDIT_SECONDS: float = Field(default=3.5, validation_alias="AI_TAILGATING_SWALLOW_CREDIT_SECONDS")  # cũ 5.0
    AI_TAILGATING_GROUP_BURST_SECONDS: float = Field(default=5.0, validation_alias="AI_TAILGATING_GROUP_BURST_SECONDS")
    # Ngưỡng trước đây ghi cứng trong tailgating_detector.py (giá trị mặc định giữ nguyên như cũ).
    # Ghi nhận "đang ở gần" người dẫn đường (dùng cho SWALLOWED và ảnh bằng chứng): hai khung đè nhau >= tỷ lệ này
    AI_TAILGATING_NEAR_LEAD_OCCLUSION_RATIO: float = Field(default=0.20, validation_alias="AI_TAILGATING_NEAR_LEAD_OCCLUSION_RATIO")
    # SWALLOWED: số frame tối thiểu đã ở gần người dẫn đường trước khi mất khung
    AI_TAILGATING_SWALLOW_MIN_NEAR_FRAMES: int = Field(default=2, validation_alias="AI_TAILGATING_SWALLOW_MIN_NEAR_FRAMES")
    # SWALLOWED: chân lúc mất khung cách đường đi của người dẫn <= tỷ lệ này x chiều cao, HOẶC khung chồng >= OVERLAP
    AI_TAILGATING_SWALLOW_PATH_RADIUS_RATIO: float = Field(default=0.85, validation_alias="AI_TAILGATING_SWALLOW_PATH_RADIUS_RATIO")
    AI_TAILGATING_SWALLOW_OVERLAP_RATIO: float = Field(default=0.25, validation_alias="AI_TAILGATING_SWALLOW_OVERLAP_RATIO")
    # PEEL_OFF: khung mới sinh chồng lên khung người dẫn >= tỷ lệ này (ngoài điều kiện PEEL_OFF_RADIUS_RATIO)
    AI_TAILGATING_PEEL_OFF_OVERLAP_RATIO: float = Field(default=0.25, validation_alias="AI_TAILGATING_PEEL_OFF_OVERLAP_RATIO")
    # PEEL_OFF: khung mới sinh phải chồng lên khung người dẫn ít nhất tỷ lệ này (từng bị che sau lưng);
    # sinh ra hẳn bên cạnh (đứng song song) thì không phải tách từ sau lưng
    AI_TAILGATING_PEEL_OFF_MIN_BIRTH_OVERLAP: float = Field(default=0.05, validation_alias="AI_TAILGATING_PEEL_OFF_MIN_BIRTH_OVERLAP")
    # PEEL_OFF / SWALLOWED: chân khung thấp hơn chân người dẫn quá tỷ lệ này x chiều cao -> đứng TRƯỚC người dẫn
    # (gần camera), không thể đã bị người dẫn che khuất
    AI_TAILGATING_PEEL_OFF_MAX_FRONT_RATIO: float = Field(default=0.15, validation_alias="AI_TAILGATING_PEEL_OFF_MAX_FRONT_RATIO")
    # Giới hạn bộ nhớ của bộ đệm ảnh nghi ngờ (mỗi camera). Tham số kỹ thuật, chỉ đổi qua .env.
    AI_TAILGATING_BUFFER_MAX_IMAGES: int = Field(default=8, validation_alias="AI_TAILGATING_BUFFER_MAX_IMAGES")
    AI_TAILGATING_OSD_HOLD_SECONDS: float = Field(default=5.0, validation_alias="AI_TAILGATING_OSD_HOLD_SECONDS")

    # RTSP / FFmpeg Low-Latency Configuration (P1-06)
    RTSP_TRANSPORT: str = Field(default="tcp", validation_alias="RTSP_TRANSPORT")
    FFMPEG_LOW_DELAY: bool = Field(default=True, validation_alias="FFMPEG_LOW_DELAY")
    FFMPEG_NOBUFFER: bool = Field(default=True, validation_alias="FFMPEG_NOBUFFER")
    FFMPEG_STIMEOUT_US: int = Field(default=5000000, validation_alias="FFMPEG_STIMEOUT_US")

    # CPU Threading Configuration (P1-06)
    AI_NUM_THREADS: Optional[int] = Field(default=None, validation_alias="AI_NUM_THREADS")

    # Hardware Acceleration / FP16 Inference Configuration (P2-07)
    AI_HALF: bool = Field(default=False, validation_alias="AI_HALF")
    
    # Continuous Video Recording Configuration
    RECORDING_BASE_DIR: str = Field(
        default=os.path.join(REPO_DIR, "recording"),
        validation_alias="RECORDING_BASE_DIR"
    )
    RECORDING_SEGMENT_SECONDS: int = Field(default=60, validation_alias="RECORDING_SEGMENT_SECONDS")
    RECORDING_RETENTION_HOURS: float = Field(default=0.5, validation_alias="RECORDING_RETENTION_HOURS")
    LOCAL_RECORDING_MAX_RETAINED_FILES: int = Field(default=30, validation_alias="LOCAL_RECORDING_MAX_RETAINED_FILES")
    LOCAL_RECORDING_MAX_MB: int = Field(default=2048, validation_alias="LOCAL_RECORDING_MAX_MB")
    LOCAL_EVIDENCE_MAX_MB: int = Field(default=5120, validation_alias="LOCAL_EVIDENCE_MAX_MB")
    EMERGENCY_DISK_FREE_MIN_MB: int = Field(default=500, validation_alias="EMERGENCY_DISK_FREE_MIN_MB")
    RETRY_UPLOAD_INTERVAL_SECONDS: float = Field(default=30.0, validation_alias="RETRY_UPLOAD_INTERVAL_SECONDS")
    RETRY_UPLOAD_MAX_BATCH_FILES: int = Field(default=5, validation_alias="RETRY_UPLOAD_MAX_BATCH_FILES")
    ALERT_IMAGE_WAIT_SECONDS: float = Field(default=0.8, validation_alias="ALERT_IMAGE_WAIT_SECONDS")
    ALERT_IMAGE_UPLOAD_TIMEOUT_SECONDS: float = Field(default=1.0, validation_alias="ALERT_IMAGE_UPLOAD_TIMEOUT_SECONDS")

    # Incident Video Evidence Recording Configuration
    EVIDENCE_BASE_DIR: str = Field(
        default=os.path.join(REPO_DIR, "evidence"),
        validation_alias="EVIDENCE_BASE_DIR"
    )

    # Backend Access Decision Service Integration
    BACKEND_API_URL: str = Field(default="http://localhost:8080", validation_alias="BACKEND_API_URL")
    ACCESS_CHECK_TIMEOUT_SECONDS: float = Field(default=1.5, validation_alias="ACCESS_CHECK_TIMEOUT_SECONDS")
    ACCESS_DECISION_CACHE_TTL: float = Field(default=30.0, validation_alias="ACCESS_DECISION_CACHE_TTL")
    ACCESS_DENY_CACHE_TTL: float = Field(default=5.0, validation_alias="ACCESS_DENY_CACHE_TTL")
    ACCESS_STALE_MAX_SECONDS: float = Field(default=600.0, validation_alias="ACCESS_STALE_MAX_SECONDS")
    # Backend lỗi: quyết định CHO PHÉP cũ chỉ được dùng tạm nếu hết hạn chưa quá số giây này (Lucas K8).
    # Quá hạn thì coi như không có cache -> khu hạn chế Fail-Closed, khu công cộng cho qua.
    ACCESS_STALE_ALLOWED_MAX_SECONDS: float = Field(default=60.0, validation_alias="ACCESS_STALE_ALLOWED_MAX_SECONDS")
    # Khoá dùng chung với Backend (cùng giá trị INTERNAL_SERVICE_KEY của Backend). Bắt buộc, không có mặc định:
    # thiếu hoặc ngắn hơn 32 ký tự thì service không khởi động.
    INTERNAL_SERVICE_KEY: str = Field(..., min_length=32, validation_alias="INTERNAL_SERVICE_KEY")
    AI_CORS_ALLOWED_ORIGINS: str = Field(default="http://localhost:5173,http://localhost:5174,http://localhost:3000", validation_alias="AI_CORS_ALLOWED_ORIGINS")
    
    class Config:
        env_file = (
            ".env",
            "../.env",
            os.path.join(AI_SERVICE_DIR, ".env"),
            os.path.join(os.path.dirname(AI_SERVICE_DIR), ".env"),
            os.path.join(os.path.dirname(os.path.dirname(AI_SERVICE_DIR)), ".env"),
        )
        extra = "ignore"
        # Không in giá trị đầu vào (khoá, mật khẩu) trong thông báo lỗi validate
        hide_input_in_errors = True

settings = Settings()
