#!/usr/bin/env python3
"""G4 ONNX spike: so sánh YOLO .pt và .onnx trên CPU với đúng tham số của human_detector.py.

Không import src.* (src.config đọc .env); tham số được chép lại từ ai-service/src/core/human_detector.py:
    model.track(source=frame, persist=True, classes=[0], conf=0.35, tracker=config/bytetrack_surveillance.yaml,
                device=..., verbose=False)  + bộ lọc kích thước / tỷ lệ khung hình trong detect_and_track().

Lệnh con:
    all      chạy toàn bộ (mỗi lần đo = một tiến trình riêng để RAM và thời gian nạp không bị nhiễm), rồi phân tích
    worker   một lần đo (model x video), dùng nội bộ bởi `all`
    analyze  tính lại result.json / result.md từ dữ liệu thô đã có
    q4       đọc danh sách lớp và imgsz từ file .onnx (có và không có metadata ultralytics)
"""
import argparse
import ast
import json
import os
import resource
import statistics
import subprocess
import sys
import time
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
AI_SERVICE = HERE.parents[1]
TRACKER_CFG = AI_SERVICE / "config" / "bytetrack_surveillance.yaml"

CONF = 0.35          # HumanDetector(conf_threshold=0.35)
CLASSES = [0]        # chỉ person
WARMUP = 10          # bỏ 10 khung đầu khỏi thống kê
IOU_MATCH = 0.5

DEFAULT_PT = Path.home() / "dev/SEP_backups/models/yolo26n.pt"
DEFAULT_ONNX = Path.home() / "dev/SEP_backups/models/yolo26n-640.onnx"
DEFAULT_VIDEOS = [Path.home() / "Downloads/g1-dibo.MOV", Path.home() / "Downloads/g1-chay.MOV"]
DEFAULT_OUT = Path.home() / "dev/SEP_backups/reports/g4-onnx-spike"


def passes_filter(x1, y1, x2, y2, conf):
    """Bộ lọc y hệt HumanDetector.detect_and_track()."""
    w, h = x2 - x1, y2 - y1
    if h < 25 or w < 12:
        return False
    ar = h / max(1.0, w)
    min_ar = 0.15 if conf >= 0.60 else 0.20
    return min_ar <= ar <= 7.0


# --------------------------------------------------------------------------- worker
def worker(a):
    import cv2
    import psutil
    import torch
    from ultralytics import YOLO

    proc = psutil.Process()
    rss_import = proc.memory_info().rss

    t0 = time.perf_counter()
    model = YOLO(a.model)  # đúng như production: YOLO(path), không truyền task
    t_ctor = time.perf_counter() - t0
    rss_ctor = proc.memory_info().rss

    cap = cv2.VideoCapture(a.video)  # OpenCV tự áp metadata xoay (CAP_PROP_ORIENTATION_AUTO=1)
    frame_wh = None
    frames, shapes, providers = [], set(), None
    idx = 0
    t_first = None
    rss_first = None
    while True:
        ok, frame = cap.read()
        if not ok:
            break
        if frame_wh is None:
            frame_wh = [frame.shape[1], frame.shape[0]]
        extra = {"rect": False} if a.variant == "pt_sq" else {}  # pt_sq: ép letterbox vuông 640x640 như ONNX tĩnh
        t = time.perf_counter()
        results = model.track(
            source=frame,
            persist=True,
            classes=CLASSES,
            conf=CONF,
            tracker=str(TRACKER_CFG),
            device="cpu",
            verbose=False,
            **extra,
        )
        dt = (time.perf_counter() - t) * 1000.0
        r = results[0]
        det = []
        if r.boxes is not None and len(r.boxes) > 0:
            xyxy = r.boxes.xyxy.cpu().numpy()
            conf = r.boxes.conf.cpu().numpy()
            ids = r.boxes.id.cpu().numpy().astype(int) if r.boxes.id is not None else [-1] * len(xyxy)
            for b, c, i in zip(xyxy, conf, ids):
                det.append([int(i), float(b[0]), float(b[1]), float(b[2]), float(b[3]), float(c)])
        frames.append({"ms": dt, "speed": {k: float(v) for k, v in r.speed.items()}, "det": det})
        if idx == 0:
            t_first = dt
            rss_first = proc.memory_info().rss
            try:  # ghi lại shape tensor thực sự đưa vào mạng
                p = model.predictor
                orig = p.inference

                def wrapped(im, *args, **kw):
                    shapes.add(tuple(im.shape))
                    return orig(im, *args, **kw)

                p.inference = wrapped
                be = p.model
                if hasattr(be, "session"):
                    providers = list(be.session.get_providers())
            except Exception as e:  # noqa: BLE001
                shapes.add(("capture_error", str(e)))
        idx += 1
    cap.release()

    end2end = None
    try:
        end2end = bool(getattr(model.model.model[-1], "end2end", None)) if a.model.endswith(".pt") else None
    except Exception:  # noqa: BLE001
        pass

    out = {
        "variant": a.variant,
        "model": a.model,
        "video": a.video,
        "frame_wh_after_rotation": frame_wh,
        "n_frames": len(frames),
        "t_ctor_ms": t_ctor * 1000.0,
        "t_first_frame_ms": t_first,
        "rss_mb": {
            "after_import": rss_import / 1e6,
            "after_ctor": rss_ctor / 1e6,
            "after_first_frame": rss_first / 1e6 if rss_first else None,
            "peak": resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / 1e6,  # macOS: bytes
        },
        "inference_input_shapes": sorted([list(s) for s in shapes if s and s[0] != "capture_error"]),
        "ort_providers": providers,
        "torch_threads": torch.get_num_threads(),
        "end2end_head_pt": end2end,
        "names_n": len(model.names),
        "frames": frames,
    }
    Path(a.out).write_text(json.dumps(out))


# --------------------------------------------------------------------------- analysis helpers
def iou_matrix(A, B):
    if len(A) == 0 or len(B) == 0:
        return np.zeros((len(A), len(B)))
    A = np.asarray(A, float)
    B = np.asarray(B, float)
    x1 = np.maximum(A[:, None, 0], B[None, :, 0])
    y1 = np.maximum(A[:, None, 1], B[None, :, 1])
    x2 = np.minimum(A[:, None, 2], B[None, :, 2])
    y2 = np.minimum(A[:, None, 3], B[None, :, 3])
    inter = np.clip(x2 - x1, 0, None) * np.clip(y2 - y1, 0, None)
    aa = (A[:, 2] - A[:, 0]) * (A[:, 3] - A[:, 1])
    ab = (B[:, 2] - B[:, 0]) * (B[:, 3] - B[:, 1])
    return inter / (aa[:, None] + ab[None, :] - inter + 1e-9)


def match(A, B):
    """Ghép tối ưu theo IoU, chỉ giữ cặp IoU >= IOU_MATCH. Trả list (i, j, iou)."""
    from scipy.optimize import linear_sum_assignment

    M = iou_matrix(A, B)
    if M.size == 0:
        return []
    ri, ci = linear_sum_assignment(-M)
    return [(int(i), int(j), float(M[i, j])) for i, j in zip(ri, ci) if M[i, j] >= IOU_MATCH]


def filtered(frame):
    return [d for d in frame["det"] if passes_filter(d[1], d[2], d[3], d[4], d[5])]


def pct(x, q):
    return float(np.percentile(x, q)) if len(x) else None


def timing(run):
    fr = run["frames"][WARMUP:]
    ms = [f["ms"] for f in fr]
    inf = [f["speed"].get("inference", 0.0) for f in fr]
    pre = [f["speed"].get("preprocess", 0.0) for f in fr]
    post = [f["speed"].get("postprocess", 0.0) for f in fr]
    return {
        "n": len(ms),
        "p50_ms": pct(ms, 50), "p95_ms": pct(ms, 95), "mean_ms": float(np.mean(ms)), "max_ms": float(np.max(ms)),
        "fps": 1000.0 * len(ms) / float(np.sum(ms)),
        "inference_p50_ms": pct(inf, 50), "preprocess_p50_ms": pct(pre, 50), "postprocess_p50_ms": pct(post, 50),
    }


def own_id_switches(frames):
    """Số lần một vật thể (IoU>=0.5 giữa 2 khung liên tiếp, ĐÚNG ID của chính model đó) bị đổi ID."""
    sw = 0
    prev = None
    for f in frames:
        cur = filtered(f)
        if prev is not None and cur and prev:
            for i, j, _ in match([p[1:5] for p in prev], [c[1:5] for c in cur]):
                if prev[i][0] != cur[j][0]:
                    sw += 1
        prev = cur
    return sw


def compare(ref, test):
    """So sánh `test` với `ref` trên các khung >= WARMUP (ref là chuẩn tham chiếu, KHÔNG phải ground truth)."""
    rf, tf = ref["frames"][WARMUP:], test["frames"][WARMUP:]
    n = min(len(rf), len(tf))
    rf, tf = rf[:n], tf[:n]
    cnt_r = [len(filtered(f)) for f in rf]
    cnt_t = [len(filtered(f)) for f in tf]
    raw_r = [len(f["det"]) for f in rf]
    raw_t = [len(f["det"]) for f in tf]
    diff = np.abs(np.array(cnt_r) - np.array(cnt_t))
    conf_d, iou_l, only_r, only_t = [], [], 0, 0
    # ánh xạ ID: id_ref -> id_test theo thời gian để đếm "đổi ID" tương đối so với ref
    last_map, cross_sw = {}, 0
    for fr, ft in zip(rf, tf):
        a, b = filtered(fr), filtered(ft)
        pairs = match([x[1:5] for x in a], [x[1:5] for x in b])
        only_r += len(a) - len(pairs)
        only_t += len(b) - len(pairs)
        for i, j, iou in pairs:
            conf_d.append(b[j][5] - a[i][5])
            iou_l.append(iou)
            rid, tid = a[i][0], b[j][0]
            if rid in last_map and last_map[rid] != tid:
                cross_sw += 1
            last_map[rid] = tid
    ad = np.abs(conf_d) if conf_d else np.array([])
    return {
        "frames_compared": n,
        "boxes_total_ref": int(sum(cnt_r)), "boxes_total_test": int(sum(cnt_t)),
        "boxes_per_frame_ref": float(np.mean(cnt_r)), "boxes_per_frame_test": float(np.mean(cnt_t)),
        "raw_boxes_total_ref": int(sum(raw_r)), "raw_boxes_total_test": int(sum(raw_t)),
        "frames_same_count": int((diff == 0).sum()), "frames_same_count_pct": float(100.0 * (diff == 0).mean()),
        "abs_count_diff_mean": float(diff.mean()), "abs_count_diff_max": int(diff.max()),
        "matched_pairs": len(conf_d), "only_in_ref": int(only_r), "only_in_test": int(only_t),
        "iou_mean": float(np.mean(iou_l)) if iou_l else None,
        "conf_diff_signed_mean": float(np.mean(conf_d)) if conf_d else None,
        "conf_abs_diff_mean": float(ad.mean()) if len(ad) else None,
        "conf_abs_diff_p95": pct(ad, 95), "conf_abs_diff_max": float(ad.max()) if len(ad) else None,
        "id_switches_vs_ref": cross_sw,
    }


def tracks_summary(run):
    fr = run["frames"][WARMUP:]
    ids = {d[0] for f in fr for d in filtered(f)}
    return {"unique_ids": len(ids), "own_id_switches": own_id_switches(fr)}


def analyze(out_dir):
    raw_dir = out_dir / "raw"
    runs = {}
    for p in sorted(raw_dir.glob("*.json")):
        r = json.loads(p.read_text())
        key = (r["variant"], Path(r["video"]).stem, int(p.stem.rsplit("_rep", 1)[1]))
        runs[key] = r
    variants = sorted({k[0] for k in runs})
    videos = sorted({k[1] for k in runs})
    reps = sorted({k[2] for k in runs})
    res = {"warmup_frames_skipped": WARMUP, "conf": CONF, "classes": CLASSES, "videos": {}}

    for v in videos:
        vr = {"variants": {}, "compare": {}}
        for var in variants:
            rr = [runs[(var, v, k)] for k in reps if (var, v, k) in runs]
            if not rr:
                continue
            tms = [timing(x) for x in rr]
            med = lambda key: float(statistics.median(t[key] for t in tms))  # noqa: E731
            rngs = lambda key: [min(t[key] for t in tms), max(t[key] for t in tms)]  # noqa: E731
            vr["variants"][var] = {
                "reps": len(rr),
                "frame_wh_after_rotation": rr[0]["frame_wh_after_rotation"],
                "n_frames": rr[0]["n_frames"],
                "inference_input_shapes": rr[0]["inference_input_shapes"],
                "ort_providers": rr[0]["ort_providers"],
                "torch_threads": rr[0]["torch_threads"],
                "p50_ms": med("p50_ms"), "p50_ms_range": rngs("p50_ms"),
                "p95_ms": med("p95_ms"), "p95_ms_range": rngs("p95_ms"),
                "mean_ms": med("mean_ms"), "fps": med("fps"), "fps_range": rngs("fps"),
                "inference_p50_ms": med("inference_p50_ms"),
                "preprocess_p50_ms": med("preprocess_p50_ms"),
                "postprocess_p50_ms": med("postprocess_p50_ms"),
                "t_ctor_ms": float(statistics.median(x["t_ctor_ms"] for x in rr)),
                "t_first_frame_ms": float(statistics.median(x["t_first_frame_ms"] for x in rr)),
                "t_ctor_ms_all": [x["t_ctor_ms"] for x in rr],
                "t_first_frame_ms_all": [x["t_first_frame_ms"] for x in rr],
                "rss_mb": {k: float(statistics.median(x["rss_mb"][k] for x in rr)) for k in rr[0]["rss_mb"] if rr[0]["rss_mb"][k] is not None},
                "tracks": tracks_summary(rr[0]),
                "deterministic_across_reps": all(
                    [filtered(f) for f in x["frames"]] == [filtered(f) for f in rr[0]["frames"]] for x in rr[1:]
                ) if len(rr) > 1 else None,
            }
        for ref_v, tst_v, label in (("pt", "onnx", "onnx_vs_pt (production: pt rect 640x384 vs onnx 640x640)"),
                                    ("pt_sq", "onnx", "onnx_vs_pt_sq (cùng đầu vào 640x640, chỉ khác định dạng)"),
                                    ("pt", "pt_sq", "pt_sq_vs_pt (chỉ khác letterbox, cùng định dạng)")):
            if (ref_v, v, reps[0]) in runs and (tst_v, v, reps[0]) in runs:
                vr["compare"][label] = compare(runs[(ref_v, v, reps[0])], runs[(tst_v, v, reps[0])])
        # độ nhiễu nền: pt lần đầu so với pt lần cuối (nếu có >1 lượt)
        if len(reps) > 1 and ("pt", v, reps[0]) in runs and ("pt", v, reps[-1]) in runs:
            vr["compare"]["pt_vs_pt_rerun (nhiễu nền)"] = compare(runs[("pt", v, reps[0])], runs[("pt", v, reps[-1])])
        res["videos"][v] = vr
    (out_dir / "result.json").write_text(json.dumps(res, indent=2, ensure_ascii=False))
    (out_dir / "result.md").write_text(to_markdown(res))
    print(f"-> {out_dir/'result.json'}\n-> {out_dir/'result.md'}")


def fmt(x, d=2):
    return "-" if x is None else f"{x:.{d}f}"


def to_markdown(res):
    L = []
    for v, vr in res["videos"].items():
        L.append(f"### {v}\n")
        L.append("| Model | khung | input mạng | p50 ms (min-max) | p95 ms (min-max) | FPS (min-max) | suy luận p50 ms | nạp YOLO() ms | khung đầu ms | RSS sau khung đầu MB | RSS đỉnh MB | ID duy nhất | đổi ID (tự thân) |")
        L.append("|---|---|---|---|---|---|---|---|---|---|---|---|---|")
        for var, d in vr["variants"].items():
            sh = ",".join("x".join(map(str, s)) for s in d["inference_input_shapes"])
            L.append(
                f"| {var} | {d['n_frames']} | {sh} | {fmt(d['p50_ms'])} ({fmt(d['p50_ms_range'][0])}-{fmt(d['p50_ms_range'][1])}) "
                f"| {fmt(d['p95_ms'])} ({fmt(d['p95_ms_range'][0])}-{fmt(d['p95_ms_range'][1])}) "
                f"| {fmt(d['fps'], 1)} ({fmt(d['fps_range'][0], 1)}-{fmt(d['fps_range'][1], 1)}) | {fmt(d['inference_p50_ms'])} "
                f"| {fmt(d['t_ctor_ms'], 0)} | {fmt(d['t_first_frame_ms'], 0)} | {fmt(d['rss_mb'].get('after_first_frame'), 0)} "
                f"| {fmt(d['rss_mb']['peak'], 0)} | {d['tracks']['unique_ids']} | {d['tracks']['own_id_switches']} |"
            )
        L.append("")
        for name, c in vr["compare"].items():
            L.append(f"**{name}** (khung >= {res['warmup_frames_skipped']}, {c['frames_compared']} khung)\n")
            L.append("| chỉ số | giá trị |\n|---|---|")
            for k, val in c.items():
                if k != "frames_compared":
                    L.append(f"| {k} | {fmt(val, 4) if isinstance(val, float) else val} |")
            L.append("")
    return "\n".join(L)


# --------------------------------------------------------------------------- orchestrator
def run_all(a):
    out = Path(a.out_dir)
    (out / "raw").mkdir(parents=True, exist_ok=True)
    (out / "logs").mkdir(parents=True, exist_ok=True)
    jobs = []
    for rep in range(a.reps):
        base = [("pt", a.pt), ("pt_sq", a.pt), ("onnx", a.onnx)]
        order = base[rep % 3:] + base[:rep % 3]  # xoay thứ tự để giảm thiên lệch do nhiệt / cache
        for video in a.videos:
            for var, mp in order:
                jobs.append((rep, var, mp, video))
    for rep, var, mp, video in jobs:
        stem = Path(video).stem
        raw = out / "raw" / f"{var}_{stem}_rep{rep}.json"
        log = out / "logs" / f"{var}_{stem}_rep{rep}.log"
        print(f"[run] rep={rep} {var} {stem}", flush=True)
        with open(log, "w") as lf:
            rc = subprocess.run(
                [sys.executable, __file__, "worker", "--variant", var, "--model", str(mp), "--video", str(video), "--out", str(raw)],
                stdout=lf, stderr=subprocess.STDOUT, cwd=str(HERE),
            ).returncode
        if rc != 0:
            print(f"  !! worker lỗi rc={rc}, xem {log}", flush=True)
    analyze(out)


# --------------------------------------------------------------------------- q4
def q4(a):
    import onnx
    import onnxruntime as ort
    from ultralytics import YOLO

    res = {}
    path = Path(a.onnx)
    m = onnx.load(str(path))
    meta = {p.key: p.value for p in m.metadata_props}
    inp = [(i.name, [d.dim_value or d.dim_param for d in i.type.tensor_type.shape.dim]) for i in m.graph.input]
    outp = [(o.name, [d.dim_value or d.dim_param for d in o.type.tensor_type.shape.dim]) for o in m.graph.output]
    res["onnx_file"] = {
        "metadata_keys": sorted(meta),
        "names_from_metadata": ast.literal_eval(meta["names"]) if "names" in meta else None,
        "imgsz_from_metadata": meta.get("imgsz"), "stride": meta.get("stride"), "task": meta.get("task"),
        "end2end": meta.get("end2end"), "graph_inputs": inp, "graph_outputs": outp,
    }
    sess = ort.InferenceSession(str(path), providers=["CPUExecutionProvider"])
    res["onnxruntime_custom_metadata_has_names"] = "names" in sess.get_modelmeta().custom_metadata_map
    y = YOLO(str(path))
    res["ultralytics_YOLO_onnx"] = {"task": y.task, "n_names": len(y.names), "names_0_1_2": [y.names[i] for i in (0, 1, 2)],
                                    "names_match_metadata": dict(y.names) == res["onnx_file"]["names_from_metadata"]}
    yp = YOLO(str(a.pt))
    res["ultralytics_YOLO_pt"] = {"task": yp.task, "n_names": len(yp.names), "names_equal_onnx": dict(yp.names) == dict(y.names),
                                  "train_imgsz": (yp.model.args or {}).get("imgsz") if hasattr(yp.model, "args") else None}
    # file ONNX KHÔNG có metadata ultralytics (giả lập model xuất từ công cụ khác)
    nometa = path.with_name(path.stem + "-nometa.onnx")
    m2 = onnx.load(str(path))
    del m2.metadata_props[:]
    onnx.save(m2, str(nometa))
    r = {"file": str(nometa)}
    try:
        y2 = YOLO(str(nometa))
        r.update({"task": y2.task, "n_names": len(y2.names), "names_0_1": [y2.names.get(0), y2.names.get(1)]})
        import cv2
        cap = cv2.VideoCapture(str(a.video))
        ok, fr = cap.read()
        t = y2.track(source=fr, persist=True, classes=[0], conf=CONF, tracker=str(TRACKER_CFG), device="cpu", verbose=False)
        r["track_ok_boxes"] = 0 if t[0].boxes is None else len(t[0].boxes)
    except Exception as e:  # noqa: BLE001
        r["error"] = f"{type(e).__name__}: {e}"
    res["onnx_without_metadata"] = r
    out = Path(a.out_dir) / "q4.json"
    out.write_text(json.dumps(res, indent=2, ensure_ascii=False, default=str))
    print(json.dumps(res, indent=2, ensure_ascii=False, default=str))


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    w = sub.add_parser("worker")
    w.add_argument("--variant", required=True)
    w.add_argument("--model", required=True)
    w.add_argument("--video", required=True)
    w.add_argument("--out", required=True)
    for name in ("all", "analyze", "q4"):
        p = sub.add_parser(name)
        p.add_argument("--out-dir", default=str(DEFAULT_OUT))
        p.add_argument("--pt", default=str(DEFAULT_PT))
        p.add_argument("--onnx", default=str(DEFAULT_ONNX))
        p.add_argument("--videos", nargs="+", default=[str(v) for v in DEFAULT_VIDEOS])
        p.add_argument("--video", default=str(DEFAULT_VIDEOS[0]))
        p.add_argument("--reps", type=int, default=3)
    a = ap.parse_args()
    if a.cmd == "worker":
        worker(a)
    elif a.cmd == "all":
        run_all(a)
    elif a.cmd == "analyze":
        analyze(Path(a.out_dir))
    elif a.cmd == "q4":
        q4(a)


if __name__ == "__main__":
    main()
