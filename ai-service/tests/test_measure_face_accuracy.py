"""Kiểm tra cách chia dữ liệu và tính chỉ số của tools/perf/measure_face_accuracy.py (không cần model ONNX)."""
import csv
from types import SimpleNamespace
from unittest.mock import MagicMock

import numpy as np

from tools.perf import measure_face_accuracy as m


def test_compute_metrics_counts_each_outcome():
    probes = [
        m.Probe("P01", "P01", 0.80),   # đúng người
        m.Probe("P01", "P02", 0.70),   # nhận thành người khác
        m.Probe("P02", "P02", 0.40),   # bị từ chối ở ngưỡng 0.50
        m.Probe(None, "P01", 0.55),    # người lạ bị nhận nhầm
        m.Probe(None, "P01", 0.20),    # người lạ bị từ chối
    ]
    r = m.compute_metrics(probes, 0.50)
    assert (r["tp"], r["wrong_identity"], r["rejected"], r["stranger_accepted"], r["stranger_rejected"]) == (1, 1, 1, 1, 1)
    assert r["precision"] == round(1 / 3, 4)
    assert r["recall"] == round(1 / 3, 4)
    assert r["far"] == 0.5
    assert r["frr"] == round(1 / 3, 4)


def test_compute_metrics_without_acceptance_has_no_precision():
    r = m.compute_metrics([m.Probe("P01", "P01", 0.1)], 0.9)
    assert r["precision"] is None and r["far"] is None and r["recall"] == 0.0


def test_split_is_reproducible_and_keeps_strangers_out_of_gallery():
    people = [[f"{i}/{j}.jpg" for j in range(5)] for i in range(10)]
    first = m.split_dataset(people, 0.3, 1, seed=7)
    assert first == m.split_dataset(people, 0.3, 1, seed=7)
    enrolled, strangers = first
    assert len(enrolled) == 7 and len(strangers) == 3
    enrolled_images = {p for _, images in enrolled for p in images}
    assert not enrolled_images & {p for images in strangers for p in images}


def test_run_probes_uses_the_real_matcher():
    vectors = {"a": [1.0, 0.0], "b": [0.0, 1.0], "x": [-1.0, 0.0]}

    def loader(path):
        return np.full((4, 4, 3), ord(path[0]), dtype=np.uint8)

    detector = MagicMock()
    detector.detect_in_image.return_value = [SimpleNamespace(score=0.9, landmarks=[(0, 0)] * 5)]
    embedder = MagicMock()
    embedder.extract_embedding.side_effect = lambda img, landmarks=None: vectors[chr(img[0, 0, 0])]

    enrolled = [("P01", ["a1", "a2"]), ("P02", ["b1", "b2"])]
    probes, skipped = m.run_probes(enrolled, [["x1"]], detector, embedder, 1, 640, loader=loader)

    assert [(p.truth, p.predicted) for p in probes[:2]] == [("P01", "P01"), ("P02", "P02")]
    assert probes[2].truth is None and probes[2].score < 0.5
    assert skipped == {"unreadable": 0, "no_face": 0, "enrolled_without_template": 0}


def test_report_has_no_per_person_data(tmp_path):
    rows = [m.compute_metrics([m.Probe("P01", "P01", 0.8), m.Probe(None, "P01", 0.2)], t) for t in m.THRESHOLDS]
    info = {"people": 2, "min_images_per_person": 2}
    csv_path, md_path = m.write_report(str(tmp_path), rows, info)
    with open(csv_path, encoding="utf-8") as f:
        assert len(list(csv.DictReader(f))) == 9
    with open(md_path, encoding="utf-8") as f:
        text = f.read()
    assert "Small sample" in text and "P01" not in text
