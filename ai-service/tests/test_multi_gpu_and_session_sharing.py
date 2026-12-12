import os
import sys
import time
from unittest.mock import MagicMock, patch
import numpy as np
import pytest

sys.path.insert(0, os.path.abspath(os.path.join(os.path.dirname(__file__), "..")))

from src.config import settings
from src.core import face_embedder as face_embedder_mod
from src.core.face_detector import FaceDetector
from src.core.face_embedder import FaceEmbedder, get_shared_face_embedder
from src.core.human_detector import HumanDetector
from src.pipeline.stream_worker import CameraStreamWorker
from src.pipeline.video_pipeline import VideoPipeline
from src.utils.hardware_accel import (
    allocate_worker_device,
    build_onnx_providers,
    clear_shared_onnx_sessions,
    create_onnx_session,
    has_hardware_accelerator,
    reset_device_round_robin,
)


@pytest.fixture(autouse=True)
def _reset_hw_caches():
    reset_device_round_robin()
    clear_shared_onnx_sessions()
    yield
    reset_device_round_robin()
    clear_shared_onnx_sessions()


def test_multi_cuda_gpu_round_robin_allocation():
    """Máy có >= 2 GPU CUDA: tự động chia đều các worker/pipeline qua tất cả GPU (0, 1, 0, 1...)."""
    with patch("torch.cuda.is_available", return_value=True), \
         patch("torch.cuda.device_count", return_value=2), \
         patch.object(settings, "AI_DEVICE", "auto"), \
         patch.object(settings, "AI_PREFER_GPU", True):
        assert allocate_worker_device() == (0, 0)
        assert allocate_worker_device() == (1, 1)
        assert allocate_worker_device() == (0, 0)
        assert allocate_worker_device() == (1, 1)


def test_explicit_device_list_round_robin_and_prefer_gpu_false():
    """Hỗ trợ AI_DEVICE='0,1' trên máy có 2 GPU, tự fallback về CPU nếu máy không có CUDA, và tôn trọng AI_PREFER_GPU=False."""
    with patch("torch.cuda.is_available", return_value=True), \
         patch("torch.cuda.device_count", return_value=2), \
         patch.object(settings, "AI_DEVICE", "0,1"):
        assert allocate_worker_device() == (0, 0)
        assert allocate_worker_device() == (1, 1)

    # Nếu .env để cứng AI_DEVICE="0,1" nhưng chạy trên laptop chỉ có Intel Iris (không có CUDA) -> fallback an toàn
    with patch("torch.cuda.is_available", return_value=False), \
         patch.object(settings, "AI_DEVICE", "0,1"):
        assert allocate_worker_device() == ("cpu", None)

    # Nếu .env để AI_DEVICE="0,1" nhưng máy chỉ có 1 card CUDA -> tự clamp GPU 1 về GPU 0
    with patch("torch.cuda.is_available", return_value=True), \
         patch("torch.cuda.device_count", return_value=1), \
         patch.object(settings, "AI_DEVICE", "cuda:1"):
        assert allocate_worker_device() == ("cuda:0", 0)

    # AI_PREFER_GPU=False phải thắng cả khi .env cấu hình cứng AI_DEVICE="0"
    with patch("torch.cuda.is_available", return_value=True), \
         patch.object(settings, "AI_DEVICE", "0"), \
         patch.object(settings, "AI_PREFER_GPU", False):
        assert allocate_worker_device() == ("cpu", None)

    # Chỉ số âm (-1 hoặc "-1") phải ánh xạ an toàn về CPU
    assert allocate_worker_device(-1) == ("cpu", None)
    assert allocate_worker_device("-1") == ("cpu", None)
    assert allocate_worker_device("cuda:-1") == ("cpu", None)


def test_onnx_provider_priority_cuda_openvino_directml_cpu():
    """
    Thứ tự ưu tiên ONNX EP cho mọi loại máy:
    - CUDA (device 0 giữ chuỗi đơn, device > 0 gắn dict device_id)
    - OpenVINO (Intel Iris Xe / Intel CPU)
    - DirectML (Intel Iris Xe / AMD trên Windows)
    - CPU fallback
    """
    # 1. CUDA GPU 0 vs GPU 1
    assert build_onnx_providers(
        prefer_gpu=True,
        device_id=0,
        available_providers=["CUDAExecutionProvider", "DmlExecutionProvider", "CPUExecutionProvider"],
    ) == ["CUDAExecutionProvider", "CPUExecutionProvider"]

    assert build_onnx_providers(
        prefer_gpu=True,
        device_id=1,
        available_providers=["CUDAExecutionProvider", "CPUExecutionProvider"],
    ) == [("CUDAExecutionProvider", {"device_id": 1}), "CPUExecutionProvider"]

    # 2. Intel OpenVINO
    assert build_onnx_providers(
        prefer_gpu=True,
        available_providers=["OpenVINOExecutionProvider", "CPUExecutionProvider"],
    ) == ["OpenVINOExecutionProvider", "CPUExecutionProvider"]

    # 3. Windows DirectML (Intel Iris Xe / AMD Radeon)
    assert build_onnx_providers(
        prefer_gpu=True,
        available_providers=["DmlExecutionProvider", "CPUExecutionProvider"],
    ) == ["DmlExecutionProvider", "CPUExecutionProvider"]

    # 4. CPU-only (kể cả khi có AzureExecutionProvider như bản onnxruntime mặc định)
    assert build_onnx_providers(
        prefer_gpu=True,
        available_providers=["AzureExecutionProvider", "CPUExecutionProvider"],
    ) == ["CPUExecutionProvider"]


def test_directml_disables_mem_pattern_and_sets_sequential_mode():
    """DirectML trên Windows (Intel Iris Xe / AMD) phải tắt enable_mem_pattern, dùng ORT_SEQUENTIAL và bọc khóa tuần tự .run()."""
    import threading
    import onnxruntime as ort
    from src.utils.hardware_accel import SerializedOrtSession

    with patch("onnxruntime.get_available_providers", return_value=["DmlExecutionProvider", "CPUExecutionProvider"]), \
         patch("onnxruntime.InferenceSession") as mock_sess_cls:
        mock_sess = MagicMock()
        mock_sess.get_providers.return_value = ["DmlExecutionProvider", "CPUExecutionProvider"]

        active_runs = 0
        max_concurrent_runs = 0
        counter_lock = threading.Lock()

        def simulated_dml_run(*args, **kwargs):
            nonlocal active_runs, max_concurrent_runs
            with counter_lock:
                active_runs += 1
                if active_runs > max_concurrent_runs:
                    max_concurrent_runs = active_runs
            time.sleep(0.02)
            with counter_lock:
                active_runs -= 1
            return ["ok"]

        mock_sess.run.side_effect = simulated_dml_run
        mock_sess_cls.return_value = mock_sess

        dml_sess = create_onnx_session("dummy.onnx", prefer_gpu=True, component_name="TestDML")
        assert isinstance(dml_sess, SerializedOrtSession)
        assert mock_sess_cls.call_count == 1
        sess_opts = mock_sess_cls.call_args.kwargs["sess_options"]
        providers = mock_sess_cls.call_args.kwargs["providers"]
        assert providers == ["DmlExecutionProvider", "CPUExecutionProvider"]
        assert sess_opts.enable_mem_pattern is False
        assert sess_opts.execution_mode == ort.ExecutionMode.ORT_SEQUENTIAL

        threads = [threading.Thread(target=lambda: dml_sess.run(["o"], {"i": 1})) for _ in range(4)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        assert max_concurrent_runs == 1, "DirectML session.run() không được chạy chồng lấn đa luồng"


def test_onnx_session_falls_back_to_cpu_when_hardware_ep_raises():
    """Nếu driver GPU/DirectML/OpenVINO lỗi lúc tạo session, tự động fallback sang CPUExecutionProvider."""
    with patch("onnxruntime.get_available_providers", return_value=["DmlExecutionProvider", "CPUExecutionProvider"]), \
         patch("onnxruntime.InferenceSession") as mock_sess_cls:
        cpu_sess = MagicMock()
        cpu_sess.get_providers.return_value = ["CPUExecutionProvider"]

        def side_effect(path, sess_options=None, providers=None):
            if providers and providers[0] != "CPUExecutionProvider":
                raise RuntimeError("DirectML adapter unavailable")
            return cpu_sess

        mock_sess_cls.side_effect = side_effect
        sess = create_onnx_session("dummy.onnx", prefer_gpu=True, component_name="TestFallback")
        assert sess is cpu_sess
        assert mock_sess_cls.call_count == 2


def test_face_detector_shares_underlying_ort_session_without_instance_leakage():
    """
    Mục 2: Nhiều FaceDetector (nhiều camera) trên cùng thiết bị chỉ nạp 1 ort.InferenceSession duy nhất,
    nhưng mỗi FaceDetector vẫn cô lập score_threshold và cho phép spy session.run cục bộ không rò rỉ.
    """
    with patch("os.path.exists", return_value=True), \
         patch("onnxruntime.get_available_providers", return_value=["CPUExecutionProvider"]), \
         patch("onnxruntime.InferenceSession") as mock_sess_cls:
        raw_sess = MagicMock()
        raw_sess.get_inputs.return_value = [MagicMock(name="input")]
        raw_sess.get_outputs.return_value = [MagicMock(name="out")]
        raw_sess.get_providers.return_value = ["CPUExecutionProvider"]
        mock_sess_cls.return_value = raw_sess

        det1 = FaceDetector(model_path="dummy_scrfd.onnx", score_threshold=0.45)
        det2 = FaceDetector(model_path="dummy_scrfd.onnx", score_threshold=0.60)

        # Chỉ khởi tạo InferenceSession đúng 1 lần cho cả 2 camera
        assert mock_sess_cls.call_count == 1
        assert det1.session.underlying_session is det2.session.underlying_session
        assert det1.score_threshold == 0.45
        assert det2.score_threshold == 0.60
        assert det1.get_active_provider() == "CPUExecutionProvider"

        # Gán spy lên det1.session.run không làm ảnh hưởng det2.session.run
        spy_called = []
        det1.session.run = lambda out, feed: spy_called.append(True) or []
        det1.session.run(["o"], {"i": None})
        det2.session.run(["o"], {"i": None})
        assert len(spy_called) == 1
        assert raw_sess.run.call_count == 1


def test_shared_face_embedder_pools_per_device_id():
    """Pool FaceEmbedder giữ 1 instance cho mỗi GPU device_id khi chạy đa GPU."""
    orig_default = face_embedder_mod._shared_embedder
    orig_pool = dict(face_embedder_mod._shared_embedders_by_device)
    try:
        face_embedder_mod._shared_embedder = None
        face_embedder_mod._shared_embedders_by_device.clear()

        created_devices = []

        def fake_init(self, model_path=None, embedding_dim=512, device_id=None):
            self.device_id = device_id
            self.session = MagicMock()
            created_devices.append(device_id)

        with patch.object(FaceEmbedder, "__init__", fake_init), \
             patch("onnxruntime.get_available_providers", return_value=["CUDAExecutionProvider", "CPUExecutionProvider"]), \
             patch.object(settings, "AI_PREFER_GPU", True):
            e0_a = get_shared_face_embedder()
            e0_b = get_shared_face_embedder(device_id=0)
            e1_a = get_shared_face_embedder(device_id=1)
            e1_b = get_shared_face_embedder(device_id=1)

            assert e0_a is e0_b
            assert e1_a is e1_b
            assert e0_a is not e1_a
            assert created_devices == [None, 1]

        # Nếu onnxruntime chỉ là bản CPU -> device_id=1 không được tạo bản model 174MB thứ hai trên CPU
        face_embedder_mod._shared_embedder = None
        face_embedder_mod._shared_embedders_by_device.clear()
        created_devices.clear()
        with patch.object(FaceEmbedder, "__init__", fake_init), \
             patch("onnxruntime.get_available_providers", return_value=["CPUExecutionProvider"]):
            cpu_0 = get_shared_face_embedder(device_id=0)
            cpu_1 = get_shared_face_embedder(device_id=1)
            assert cpu_0 is cpu_1
            assert created_devices == [None]
    finally:
        face_embedder_mod._shared_embedder = orig_default
        face_embedder_mod._shared_embedders_by_device.clear()
        face_embedder_mod._shared_embedders_by_device.update(orig_pool)


def test_human_detector_auto_selects_openvino_model_when_available(tmp_path):
    """Trên máy không có CUDA (như Intel Iris Xe), nếu có gói openvino và thư mục <stem>_openvino_model thì tự kích hoạt."""
    pt_file = tmp_path / "yolo26n.pt"
    pt_file.write_bytes(b"dummy")
    ov_dir = tmp_path / "yolo26n_openvino_model"
    ov_dir.mkdir()

    with patch("torch.cuda.is_available", return_value=False), \
         patch("importlib.util.find_spec", side_effect=lambda name: MagicMock() if name == "openvino" else None), \
         patch("src.core.human_detector.YOLO") as mock_yolo_cls, \
         patch.object(settings, "AI_DEVICE", "auto"), \
         patch.object(settings, "AI_PREFER_GPU", True), \
         patch.object(settings, "AI_HALF", True):
        mock_yolo_cls.return_value.names = {0: "person"}
        detector = HumanDetector(model_path=str(pt_file))
        assert detector.device == "intel:gpu"
        assert detector.model_path == str(ov_dir)
        # FP16 flag của PyTorch không được bật trên intel:gpu (OpenVINO tự quản lý precision trong IR)
        assert detector.half is False
        mock_yolo_cls.assert_called_once_with(str(ov_dir))


def test_video_pipeline_dispatches_consistent_gpu_across_models():
    """Trên máy 2 GPU CUDA, mỗi VideoPipeline nhận nhất quán cùng 1 GPU cho cả YOLO, SCRFD và FaceMatcher."""
    with patch("torch.cuda.is_available", return_value=True), \
         patch("torch.cuda.device_count", return_value=2), \
         patch.object(settings, "AI_DEVICE", "auto"), \
         patch.object(settings, "AI_PREFER_GPU", True), \
         patch("src.pipeline.video_pipeline.HumanDetector") as mock_hd, \
         patch("src.pipeline.video_pipeline.FaceDetector") as mock_fd, \
         patch("src.pipeline.video_pipeline.FaceMatcher") as mock_fm, \
         patch("src.pipeline.video_pipeline.StorageService"), \
         patch("src.pipeline.video_pipeline.get_security_mqtt_client"):
        p0 = VideoPipeline(camera_code="CAM-01")
        p1 = VideoPipeline(camera_code="CAM-02")

        assert p0.assigned_device == 0 and p0.assigned_device_id == 0
        assert p1.assigned_device == 1 and p1.assigned_device_id == 1

        assert mock_hd.call_args_list[0].kwargs["device"] == 0
        assert mock_fd.call_args_list[0].kwargs["device_id"] == 0
        assert mock_hd.call_args_list[1].kwargs["device"] == 1
        assert mock_fd.call_args_list[1].kwargs["device_id"] == 1
        assert mock_fm.call_args_list[1].kwargs["device_id"] == 1


def test_video_pipeline_allows_openvino_auto_upgrade_when_no_cuda():
    """Trên máy không có CUDA với AI_DEVICE='auto', VideoPipeline truyền device='auto' để HumanDetector tự chọn OpenVINO."""
    with patch("torch.cuda.is_available", return_value=False), \
         patch.object(settings, "AI_DEVICE", "auto"), \
         patch.object(settings, "AI_PREFER_GPU", True), \
         patch("src.pipeline.video_pipeline.HumanDetector") as mock_hd, \
         patch("src.pipeline.video_pipeline.FaceDetector"), \
         patch("src.pipeline.video_pipeline.FaceMatcher"), \
         patch("src.pipeline.video_pipeline.StorageService"), \
         patch("src.pipeline.video_pipeline.get_security_mqtt_client"):
        VideoPipeline(camera_code="CAM-IRIS")
        assert mock_hd.call_args.kwargs["device"] == "auto"


@patch("src.pipeline.stream_worker.VideoPipeline")
@patch("src.pipeline.stream_worker.StreamRecorder")
def test_stream_worker_zero_copy_raw_frame_handoff(mock_recorder_cls, mock_pipeline_cls):
    """
    Mục 4: _analysis_loop truyền trực tiếp tham chiếu raw_frame sang pipeline.process_frame (không gọi .copy() trong lock),
    trong khi get_current_raw_frame() vẫn trả về bản copy an toàn.
    """
    received_frames = []
    mock_pipeline = MagicMock()

    def fake_process_frame(frame, **kwargs):
        received_frames.append(frame)
        worker.is_running = False
        return frame, [], []

    mock_pipeline.process_frame.side_effect = fake_process_frame
    mock_pipeline_cls.return_value = mock_pipeline

    worker = CameraStreamWorker(
        camera_code="CAM-ZEROCOPY",
        rtsp_url="rtsp://localhost:8554/cam-zerocopy",
        analysis_max_fps=30.0,
    )

    test_frame = np.full((120, 160, 3), 77, dtype=np.uint8)
    with worker.raw_frame_lock:
        worker.raw_frame = test_frame
        worker.raw_frame_captured_ts = time.time()
        worker.frame_id = 1

    worker.is_running = True
    worker._analysis_loop()

    assert len(received_frames) == 1
    assert received_frames[0] is test_frame, "Kỳ vọng truyền trực tiếp tham chiếu frame (zero-copy), không copy mảng"

    snapshot = worker.get_current_raw_frame()
    assert snapshot is not None
    assert snapshot is not test_frame
    assert np.array_equal(snapshot, test_frame)


def test_has_hardware_accelerator_detects_directml_without_cuda():
    """Khi không có CUDA nhưng ONNX Runtime có DmlExecutionProvider (Intel Iris Xe), heartbeat vẫn nhận ra có GPU."""
    with patch("torch.cuda.is_available", return_value=False), \
         patch("onnxruntime.get_available_providers", return_value=["DmlExecutionProvider", "CPUExecutionProvider"]):
        assert has_hardware_accelerator() is True
