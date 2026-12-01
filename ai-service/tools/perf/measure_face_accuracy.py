"""
Measure face recognition accuracy on a labelled image folder, using the production pipeline
(SCRFD detector + ArcFace embedder + FaceMatcher.match_face). Read-only: no database, MinIO or backend access.

Input folder: one sub-folder per person, each holding that person's photos.
    data/
      alice/  img1.jpg img2.jpg ...
      bob/    ...

A fixed seed splits the people into "enrolled" and "strangers". Each enrolled person gets
--gallery-per-person photos as templates (registration uses one front photo); the rest are probes.
All photos of strangers are probes that must NOT match anyone.

Output (aggregated numbers only, no names or per-person rows):
    <out>/face_accuracy_<date>.csv
    <out>/face_accuracy_<date>.md

Run from the ai-service folder:
    python tools/perf/measure_face_accuracy.py --data D:/face_eval
"""
import argparse
import csv
import os
import platform
import random
import sys
import time
from dataclasses import dataclass
from datetime import date
from typing import List, Optional, Sequence

import numpy as np

AI_SERVICE_DIR = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, AI_SERVICE_DIR)

from src.config import settings  # noqa: E402
from src.core.face_matcher import FaceMatcher  # noqa: E402
from src.core.shared_face_cache import SharedFaceCache  # noqa: E402
from src.utils.image_utils import decode_image_safely  # noqa: E402

IMAGE_EXTENSIONS = (".jpg", ".jpeg", ".png", ".bmp", ".webp", ".heic")
THRESHOLDS = [round(0.30 + 0.05 * i, 2) for i in range(9)]
MIN_PEOPLE = 20
MIN_IMAGES_PER_PERSON = 5
CSV_FIELDS = ["threshold", "precision", "recall", "far", "frr", "misid_rate",
              "tp", "wrong_identity", "rejected", "stranger_accepted", "stranger_rejected",
              "known_probes", "stranger_probes"]


@dataclass
class Probe:
    truth: Optional[str]      # enrolled code, or None for a stranger
    predicted: Optional[str]  # best gallery match, regardless of threshold
    score: float


def list_people(data_dir: str) -> List[List[str]]:
    """Sorted list of people; each entry is the sorted image paths of one sub-folder."""
    people = []
    for name in sorted(os.listdir(data_dir)):
        folder = os.path.join(data_dir, name)
        if not os.path.isdir(folder):
            continue
        images = sorted(
            os.path.join(folder, f) for f in os.listdir(folder) if f.lower().endswith(IMAGE_EXTENSIONS)
        )
        if images:
            people.append(images)
    return people


def split_dataset(people: Sequence[Sequence[str]], stranger_ratio: float, gallery_per_person: int, seed: int):
    """
    Returns (enrolled, strangers): enrolled = [(code, shuffled images)], strangers = [images].
    Codes are anonymous (P01...). People with too few photos to leave a probe are treated as strangers.
    """
    rng = random.Random(seed)
    order = list(range(len(people)))
    rng.shuffle(order)
    n_strangers = max(1, round(len(people) * stranger_ratio)) if len(people) > 1 else 0
    enrolled, strangers = [], []
    for position, index in enumerate(order):
        images = list(people[index])
        rng.shuffle(images)
        if position < n_strangers or len(images) <= gallery_per_person:
            strangers.append(images)
        else:
            enrolled.append((f"P{len(enrolled) + 1:02d}", images))
    return enrolled, strangers


def compute_metrics(probes: Sequence[Probe], threshold: float) -> dict:
    """
    Open-set identification at one threshold (accept when score >= threshold, as match_face does).
    precision = correct acceptances / all acceptances; recall = correct / known probes;
    FAR = strangers accepted / stranger probes; FRR = known rejected / known probes.
    A known person accepted as someone else counts against precision and recall (misid_rate).
    """
    tp = wrong = rejected = s_acc = s_rej = 0
    for p in probes:
        accepted = p.predicted is not None and p.score >= threshold
        if p.truth is None:
            if accepted:
                s_acc += 1
            else:
                s_rej += 1
        elif not accepted:
            rejected += 1
        elif p.predicted == p.truth:
            tp += 1
        else:
            wrong += 1
    known = tp + wrong + rejected
    stranger = s_acc + s_rej
    accepted_total = tp + wrong + s_acc

    def ratio(num, den):
        return round(num / den, 4) if den else None

    return {
        "threshold": threshold,
        "precision": ratio(tp, accepted_total),
        "recall": ratio(tp, known),
        "far": ratio(s_acc, stranger),
        "frr": ratio(rejected, known),
        "misid_rate": ratio(wrong, known),
        "tp": tp,
        "wrong_identity": wrong,
        "rejected": rejected,
        "stranger_accepted": s_acc,
        "stranger_rejected": s_rej,
        "known_probes": known,
        "stranger_probes": stranger,
    }


def read_image(path: str) -> Optional[np.ndarray]:
    try:
        with open(path, "rb") as f:
            img, _ = decode_image_safely(f.read())
        return img
    except Exception:
        return None


def face_input(detector, img: np.ndarray, max_dim: int):
    """(image, landmarks) to give the embedder, same choice as POST /api/v1/faces/process-registration."""
    faces = detector.detect_in_image(img, max_dim=max_dim)
    if not faces:
        return None
    face = max(faces, key=lambda f: f.score)
    if face.landmarks:
        return img, list(face.landmarks)
    x1, y1, x2, y2 = face.bbox.to_int_xyxy()
    crop = img[max(0, y1):min(img.shape[0], y2), max(0, x1):min(img.shape[1], x2)]
    return (crop if crop.size else img), None


def build_matcher(templates: list, embedder) -> FaceMatcher:
    cache = SharedFaceCache(auto_refresh=False)
    cache.cached_faces = templates
    cache.last_cache_time = time.time()  # the gallery is complete: FaceMatcher must not call the backend
    matcher = FaceMatcher(cache=cache)
    matcher.embedder = embedder
    return matcher


def run_probes(enrolled, strangers, detector, embedder, gallery_per_person: int, max_dim: int,
               loader=read_image):
    """Returns (probes, counters) where counters records photos that could not be used."""
    skipped = {"unreadable": 0, "no_face": 0, "enrolled_without_template": 0}

    def prepare(path):
        img = loader(path)
        if img is None:
            skipped["unreadable"] += 1
            return None
        prepared = face_input(detector, img, max_dim)
        if prepared is None:
            skipped["no_face"] += 1
        return prepared

    templates, probe_inputs = [], []
    for code, images in enrolled:
        vectors, used = [], 0
        for path in images:
            used += 1
            prepared = prepare(path)
            if prepared is not None:
                vectors.append(np.array(embedder.extract_embedding(prepared[0], landmarks=prepared[1]),
                                        dtype=np.float32))
            if len(vectors) >= gallery_per_person:
                break
        if not vectors:
            skipped["enrolled_without_template"] += 1
            continue
        for vector in vectors:
            templates.append({"code": code, "full_name": code, "vector": vector / (np.linalg.norm(vector) + 1e-12),
                              "is_active": True, "role": "NORMAL_USER"})
        probe_inputs.extend((code, path) for path in images[used:])
    for images in strangers:
        probe_inputs.extend((None, path) for path in images)

    if not templates:
        raise SystemExit("No usable gallery photo: cannot measure.")
    matcher = build_matcher(templates, embedder)

    probes = []
    for truth, path in probe_inputs:
        prepared = prepare(path)
        if prepared is None:
            continue
        # threshold=-1 returns the best match; each threshold is then applied to its score
        match = matcher.match_face(prepared[0], threshold=-1.0, landmarks=prepared[1])
        probes.append(Probe(truth, match[0] if match else None, matcher.last_best_score))
    return probes, skipped


def write_report(out_dir: str, rows: List[dict], info: dict) -> List[str]:
    os.makedirs(out_dir, exist_ok=True)
    stem = os.path.join(out_dir, f"face_accuracy_{date.today().isoformat()}")
    with open(stem + ".csv", "w", encoding="utf-8", newline="") as f:
        writer = csv.DictWriter(f, fieldnames=CSV_FIELDS)
        writer.writeheader()
        writer.writerows(rows)

    def cell(value):
        return "n/a" if value is None else f"{value:.4f}"

    lines = ["# Face recognition accuracy", "", "## Setup", ""]
    lines += [f"- {key}: {value}" for key, value in info.items()]
    if info["people"] < MIN_PEOPLE or info["min_images_per_person"] < MIN_IMAGES_PER_PERSON:
        lines += ["", f"**Small sample:** below {MIN_PEOPLE} people with {MIN_IMAGES_PER_PERSON} photos each. "
                      "Treat the figures as indicative only."]
    lines += ["", "## Results", "",
              "| Threshold | Precision | Recall | FAR | FRR | Wrong identity | Known probes | Stranger probes |",
              "|---|---|---|---|---|---|---|---|"]
    lines += [f"| {r['threshold']:.2f} | {cell(r['precision'])} | {cell(r['recall'])} | {cell(r['far'])} | "
              f"{cell(r['frr'])} | {cell(r['misid_rate'])} | {r['known_probes']} | {r['stranger_probes']} |"
              for r in rows]
    lines += ["", "## Reading the threshold", "", "_To be written after reviewing the table._", "",
              "## Limitations", "",
              "- Still photos, not live camera frames; motion blur, distance and viewing angle are not covered.",
              "- No anti-spoofing / liveness check exists, and it is not measured here.",
              "- The system only allows thresholds from 0.50 to 0.65; values outside are shown for context.", ""]
    with open(stem + ".md", "w", encoding="utf-8", newline="\n") as f:
        f.write("\n".join(lines))
    return [stem + ".csv", stem + ".md"]


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--data", required=True, help="Folder with one sub-folder of photos per person")
    ap.add_argument("--out", default=os.path.join(AI_SERVICE_DIR, "tools", "perf", "results"))
    ap.add_argument("--seed", type=int, default=42)
    ap.add_argument("--gallery-per-person", type=int, default=1)
    ap.add_argument("--stranger-ratio", type=float, default=0.3, help="Share of people kept out of the gallery")
    args = ap.parse_args(argv)
    if args.gallery_per_person < 1 or not 0 < args.stranger_ratio < 1:
        ap.error("--gallery-per-person must be >= 1 and --stranger-ratio between 0 and 1")

    people = list_people(args.data)
    if len(people) < 2:
        print("Need at least 2 people (sub-folders with photos).")
        return 2

    from src.core.face_detector import FaceDetector
    from src.core.face_embedder import get_shared_face_embedder

    embedder = get_shared_face_embedder()
    detector = FaceDetector()
    # Without the ONNX models the code silently falls back to heuristics: those numbers would be meaningless
    if getattr(embedder, "session", None) is None or getattr(detector, "session", None) is None:
        print("SCRFD or ArcFace model not loaded. Set MODEL_FACE_DETECTOR_PATH / MODEL_ARCFACE_PATH.")
        return 2

    enrolled, strangers = split_dataset(people, args.stranger_ratio, args.gallery_per_person, args.seed)
    max_dim = int(getattr(settings, "FACE_REGISTRATION_MAX_DIM", 640))
    probes, skipped = run_probes(enrolled, strangers, detector, embedder, args.gallery_per_person, max_dim)
    rows = [compute_metrics(probes, t) for t in THRESHOLDS]

    info = {
        "date": date.today().isoformat(),
        "people": len(people),
        "images": sum(len(p) for p in people),
        "min_images_per_person": min(len(p) for p in people),
        "enrolled_people": len(enrolled),
        "stranger_people": len(strangers),
        "gallery_photos_per_person": args.gallery_per_person,
        "seed": args.seed,
        "stranger_ratio": args.stranger_ratio,
        "unreadable_images": skipped["unreadable"],
        "images_without_face": skipped["no_face"],
        "enrolled_without_template": skipped["enrolled_without_template"],
        "detector_confidence": detector.score_threshold,
        "arcface_provider": embedder.get_active_provider(),
        "machine": f"{platform.system()} {platform.release()}, {platform.processor()}",
    }
    paths = write_report(args.out, rows, info)

    print(f"{'thr':>5} {'precision':>9} {'recall':>7} {'FAR':>7} {'FRR':>7} {'known':>6} {'stranger':>8}")
    for r in rows:
        print(f"{r['threshold']:5.2f} {str(r['precision']):>9} {str(r['recall']):>7} {str(r['far']):>7} "
              f"{str(r['frr']):>7} {r['known_probes']:6d} {r['stranger_probes']:8d}")
    print("Written:", *paths, sep="\n  ")
    return 0


if __name__ == "__main__":
    sys.exit(main())
