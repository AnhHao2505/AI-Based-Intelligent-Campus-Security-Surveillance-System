"""
Việc #1: người đứng gần nhau dùng chung một lần SCRFD (không giảm độ phân giải quét của ai).
Việc #2: ArcFace / MiniFASNet chạy một lần cho mọi khuôn mặt của khung hình.
"""
from types import SimpleNamespace
from unittest.mock import MagicMock, patch

import numpy as np

from src.config import settings
from src.core.entity import BoundingBox, FaceDetectionResult, Point
from src.core.face_detector import FaceDetector
from src.core.face_embedder import FaceEmbedder
from src.core.face_liveness import FaceLivenessChecker, VERDICT_LIVE, VERDICT_SPOOF
from src.core.face_matcher import FaceMatcher
from src.pipeline.track_context import FaceScanJob, TrackContext, new_identify_stats
from src.pipeline.video_pipeline import VideoPipeline

PATCHES = (
    "src.pipeline.video_pipeline.HumanDetector",
    "src.pipeline.video_pipeline.FaceDetector",
    "src.pipeline.video_pipeline.FaceMatcher",
    "src.pipeline.video_pipeline.StorageService",
    "src.pipeline.video_pipeline.get_security_mqtt_client",
)


def _with_patches(test):
    for target in PATCHES:
        test = patch(target)(test)
    return test


def _detector(fixed=480, upscale=160, max_dim=480):
    d = FaceDetector.__new__(FaceDetector)
    d.fixed_input_size, d.upscale_threshold, d.max_dim = fixed, upscale, max_dim
    return d


def _job(tid, box, crop_box, others=()):
    return FaceScanJob(track_id=tid, bbox=box, ctx=TrackContext(stats=new_identify_stats(0.0)), in_roi=True,
                       roi_label="ROI", existing=None, is_parent_inherited=False, is_reverifying=False,
                       crop_box=crop_box, other_bboxes=list(others))


# ---------------------------------------------------------------------------
# Gộp vùng quét
# ---------------------------------------------------------------------------

def test_small_nearby_crops_are_merged_and_large_ones_are_not():
    p = VideoPipeline.__new__(VideoPipeline)
    p.face_detector = _detector()
    # Hai người ở xa (crop 100x150 -> phóng 1.6 lần): vùng gộp 230x150 * 1.6 = 368 <= 480 -> gộp
    a = _job(1, None, (100, 100, 200, 250))
    b = _job(2, None, (230, 100, 330, 250))
    # Người ở gần (crop 400x300, scale 1.2 -> chạm 480): không gộp được với ai
    c = _job(3, None, (500, 50, 900, 350))
    groups = p._group_face_jobs([c, a, b])
    assert sorted(sorted(j.track_id for j in g) for g in groups) == [[1, 2], [3]]


def test_merge_keeps_resolution_of_the_most_upscaled_crop():
    d = _detector()
    s_small = d.crop_scale(80, 100)     # cạnh ngắn 80 -> phóng 2.0
    s_mid = d.crop_scale(160, 200)      # không phóng
    p = VideoPipeline.__new__(VideoPipeline)
    p.face_detector = d
    a = _job(1, None, (0, 0, 80, 100))
    b = _job(2, None, (90, 0, 250, 200))
    groups = p._group_face_jobs([a, b])
    # Gộp phải quét ở scale 2.0: vùng 250x200 * 2.0 = 500 > 480 -> KHÔNG gộp (không được hạ độ phân giải của a)
    assert s_small == 2.0 and s_mid == 1.0
    assert len(groups) == 2


def test_region_detection_maps_back_to_frame_coordinates():
    d = _detector()
    # Mặt (10,20)-(30,40) trên ảnh vùng đã phóng 2 lần -> (5,10)-(15,20) trong vùng -> cộng offset (100, 50)
    d.detect_in_image = MagicMock(return_value=[
        FaceDetectionResult(bbox=BoundingBox(10, 20, 30, 40), score=0.9, landmarks=[(20, 30)] * 5)
    ])
    frame = np.zeros((300, 400, 3), dtype=np.uint8)
    faces = d.detect_faces_in_region(frame, (100, 50, 200, 150), 2.0)
    assert len(faces) == 1
    b = faces[0].bbox
    assert (b.x1, b.y1, b.x2, b.y2) == (105.0, 60.0, 115.0, 70.0)
    assert faces[0].landmarks[0] == (110.0, 65.0)
    resized = d.detect_in_image.call_args[0][0]
    assert resized.shape[:2] == (200, 200)


# ---------------------------------------------------------------------------
# Pipeline: một lần SCRFD cho cả nhóm, mỗi người nhận đúng mặt của mình
# ---------------------------------------------------------------------------

FRAME = np.full((600, 800, 3), 120, dtype=np.uint8)
LEFT = BoundingBox(100.0, 100.0, 200.0, 350.0)
RIGHT = BoundingBox(215.0, 100.0, 315.0, 350.0)
LEFT_FACE = BoundingBox(130.0, 110.0, 170.0, 155.0)
RIGHT_FACE = BoundingBox(245.0, 110.0, 285.0, 155.0)


class _StubDetector:
    fixed_input_size = 480
    score_threshold = 0.45

    def __init__(self, faces):
        self.faces = faces
        self.region_calls = 0
        self.single_calls = 0

    def crop_scale(self, w, h):
        return _detector().crop_scale(w, h)

    def detect_faces_in_region(self, frame, box, scale):
        self.region_calls += 1
        return [FaceDetectionResult(bbox=b, score=s) for b, s in self.faces]

    def detect_best_face_in_crop(self, crop, offset_xy=(0, 0), face_filter=None):
        self.single_calls += 1
        return None


def _pipeline(faces):
    p = VideoPipeline(camera_code="CAM-BATCH-TEST", enable_motion_gating=False)
    p.roi_polygon = [Point(0, 0), Point(800, 0), Point(800, 600), Point(0, 600)]
    m = p.face_matcher
    m.get_cached_access.return_value = None
    m.get_camera_area_name.return_value = "Khu vực test"
    m.is_camera_public.return_value = False
    m.check_camera_access.return_value = (True, "Hợp lệ", "Khu vực test", "ACCESS_LEVEL")
    m.match_face.return_value = None
    m.last_best_score = 0.1
    p.human_detector.detect_and_track.return_value = [(1, LEFT), (2, RIGHT)]
    p.face_detector = _StubDetector(faces)
    p._is_face_blurry = lambda _c: False
    return p


@_with_patches
def test_two_people_side_by_side_use_one_detection(*_mocks):
    p = _pipeline([(LEFT_FACE, 0.8), (RIGHT_FACE, 0.9)])
    with patch.object(settings, "FACE_DETECT_MERGE_NEARBY_CROPS", True):
        p.process_frame(FRAME, current_time=0.0)
    assert p.face_detector.region_calls == 1 and p.face_detector.single_calls == 0
    assert p.analysis_engine.active_tracks[1].face_info.bbox == LEFT_FACE
    assert p.analysis_engine.active_tracks[2].face_info.bbox == RIGHT_FACE


@_with_patches
def test_merge_disabled_scans_each_person(*_mocks):
    p = _pipeline([(LEFT_FACE, 0.8), (RIGHT_FACE, 0.9)])
    p.process_frame(FRAME, current_time=0.0)       # conftest: FACE_DETECT_MERGE_NEARBY_CROPS=false
    assert p.face_detector.region_calls == 0 and p.face_detector.single_calls == 2


def test_merged_detection_does_not_give_overlapping_persons_face_to_the_wrong_one():
    """Người trước cúi (không thấy mặt), mặt người sau nằm trong vùng quét của người trước -> người trước không nhận."""
    front = BoundingBox(100.0, 130.0, 300.0, 550.0)
    behind = BoundingBox(220.0, 100.0, 420.0, 550.0)
    behind_face = BoundingBox(270.0, 115.0, 330.0, 185.0)
    p = VideoPipeline.__new__(VideoPipeline)
    p.camera_code = "CAM-T"
    p.face_detector = _StubDetector([(behind_face, 0.95)])
    jf = _job(1, front, (100, 130, 300, 382), others=[behind])
    jb = _job(2, behind, (220, 100, 420, 370), others=[front])
    p._detect_faces_merged(FRAME, [jf, jb], {})
    assert jb.face_result.bbox == behind_face
    assert jf.face_result is None and jf.skip is True
    assert jf.ctx.stats["drop_foreign_face"] == 1


# ---------------------------------------------------------------------------
# ArcFace / chống giả mạo theo lô
# ---------------------------------------------------------------------------

class _Inp:
    def __init__(self, shape, name="input"):
        self.shape, self.name = shape, name


def test_embeddings_batch_runs_arcface_once():
    e = FaceEmbedder.__new__(FaceEmbedder)
    e.embedding_dim, e.input_name, e.output_name = 512, "input.1", "out"
    calls = []

    class _S:
        def run(self, _o, feed):
            x = feed["input.1"]
            calls.append(x.shape)
            return [np.ones((x.shape[0], 512), dtype=np.float32) * np.arange(1, x.shape[0] + 1)[:, None]]
    e.session = _S()
    img = np.full((120, 120, 3), 100, dtype=np.uint8)
    vecs = e.extract_embeddings_batch([(img, None), (img, None), (img, None)])
    assert calls == [(3, 3, 112, 112)]
    assert len(vecs) == 3 and abs(np.linalg.norm(vecs[2]) - 1.0) < 1e-4


def test_match_faces_batch_keeps_order_and_scores():
    m = FaceMatcher.__new__(FaceMatcher)
    a, b = np.zeros(512, np.float32), np.zeros(512, np.float32)
    a[0], b[1] = 1.0, 1.0
    m.cache = SimpleNamespace(cached_faces=[
        {"code": "A", "full_name": "Người A", "vector": a, "is_active": True, "role": "NORMAL_USER"},
        {"code": "B", "full_name": "Người B", "vector": b, "is_active": True, "role": "NORMAL_USER"},
    ], cached_matrix=None)
    m.embedder = MagicMock()
    m.embedder.extract_embeddings_batch.return_value = [list(b), list(a * 0.1 + b * 0.0 + 0.0)]
    img = np.full((50, 50, 3), 10, dtype=np.uint8)
    with patch.object(FaceMatcher, "cached_faces", new=m.cache.cached_faces, create=True), \
            patch.object(FaceMatcher, "cached_matrix", new=None, create=True):
        res = m.match_faces_batch([(img, None), (img, None)], threshold=0.5)
    assert m.embedder.extract_embeddings_batch.call_count == 1
    assert res[0][0][0] == "B" and abs(res[0][1] - 1.0) < 1e-5
    assert res[1][0][0] == "A"


def _checker_with(sessions):
    c = FaceLivenessChecker(model_paths=[], load_models=False)
    c._models = sessions
    c.model_min_face_px = 10
    c.model_threshold = 0.5
    return c


class _LvSession:
    def __init__(self, batch_dim, logits_row):
        self.batch_dim, self.row, self.feeds = batch_dim, logits_row, []

    def get_inputs(self):
        return [_Inp([self.batch_dim, 3, 80, 80])]

    def run(self, _o, feed):
        x = feed["input"]
        self.feeds.append(x.shape)
        return [np.tile(np.array(self.row, np.float32), (x.shape[0], 1))]


SKIN = np.full((480, 640, 3), (60, 110, 200), dtype=np.uint8)


def test_check_many_batches_dynamic_models():
    s1, s2 = _LvSession("batch", [0, 5, 0]), _LvSession("batch", [0, 5, 0])
    c = _checker_with([(s1, "input", 2.7), (s2, "input", 4.0)])
    res = c.check_many(SKIN, [((200, 150, 280, 250), None), ((350, 150, 430, 250), None)])
    assert [r.verdict for r in res] == [VERDICT_LIVE, VERDICT_LIVE]
    assert s1.feeds == [(2, 3, 80, 80)] and s2.feeds == [(2, 3, 80, 80)]


def test_check_many_falls_back_to_single_for_fixed_batch_models():
    s1 = _LvSession(1, [5, 0, 0])
    c = _checker_with([(s1, "input", 2.7)])
    res = c.check_many(SKIN, [((200, 150, 280, 250), None), ((350, 150, 430, 250), None)])
    assert [r.verdict for r in res] == [VERDICT_SPOOF, VERDICT_SPOOF]
    assert s1.feeds == [(1, 3, 80, 80), (1, 3, 80, 80)]


def test_batch_failure_disables_batching_for_the_session():
    """DirectML không chạy được w600k_r50 với batch > 1: lỗi lần đầu -> tắt chạy theo lô, không thử lại mỗi khung."""
    e = FaceEmbedder.__new__(FaceEmbedder)
    e.embedding_dim, e.input_name, e.output_name = 512, "input.1", "out"
    shapes = []

    class _S:
        def run(self, _o, feed):
            x = feed["input.1"]
            shapes.append(x.shape[0])
            if x.shape[0] > 1:
                raise RuntimeError("BatchNormalization: The parameter is incorrect")
            return [np.ones((1, 512), dtype=np.float32)]
    e.session = _S()
    img = np.full((120, 120, 3), 100, dtype=np.uint8)
    assert len(e.extract_embeddings_batch([(img, None), (img, None)])) == 2
    assert shapes == [2, 1, 1]
    shapes.clear()
    e.extract_embeddings_batch([(img, None), (img, None)])
    assert shapes == [1, 1]            # không thử batch lần nữa
