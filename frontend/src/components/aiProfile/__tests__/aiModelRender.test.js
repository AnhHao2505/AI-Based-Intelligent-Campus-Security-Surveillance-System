import assert from "node:assert/strict";
import { after, before, describe, it } from "node:test";
import { readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";
import react from "@vitejs/plugin-react";
import { buildClassPolicyDraft, setClassAction, setClassMinConf, toClassPoliciesPayload } from "../../../utils/aiModelHelpers.js";

// Như aiProfileRender.test.js: dựng component bằng Vite SSR rồi kiểm HTML tĩnh (frontend chưa có jsdom / testing-library).
const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../../../..");

let server;
let panel;
let switchDialog;
let runtimePanel;
let history;
let heroStrip;
let tuningTab;
let warehouseTab;
let opsHistoryTab;

before(async () => {
	server = await createServer({
		root: ROOT,
		configFile: false,
		plugins: [react()],
		appType: "custom",
		logLevel: "silent",
		server: { middlewareMode: true, hmr: false, watch: null },
		optimizeDeps: { noDiscovery: true, include: [] },
	});
	panel = await server.ssrLoadModule("/src/components/aiProfile/AiModelPanel.jsx");
	switchDialog = await server.ssrLoadModule("/src/components/aiProfile/AiModelSwitchDialog.jsx");
	runtimePanel = await server.ssrLoadModule("/src/components/aiProfile/AiProfileRuntimePanel.jsx");
	history = await server.ssrLoadModule("/src/components/aiProfile/AiProfileHistoryPanel.jsx");
	heroStrip = await server.ssrLoadModule("/src/components/aiProfile/AiHeroStatusStrip.jsx");
	tuningTab = await server.ssrLoadModule("/src/components/aiProfile/AiModelTuningTab.jsx");
	warehouseTab = await server.ssrLoadModule("/src/components/aiProfile/AiModelWarehouseTab.jsx");
	opsHistoryTab = await server.ssrLoadModule("/src/components/aiProfile/AiModelOpsHistoryTab.jsx");
});

after(async () => {
	await server?.close();
});

const html = (Component, props) => renderToStaticMarkup(createElement(Component, props));
const COCO_CLASSES = [
	"person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat", "traffic light",
	"fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat", "dog", "horse", "sheep", "cow",
	"elephant", "bear", "zebra", "giraffe", "backpack", "umbrella", "handbag", "tie", "suitcase", "frisbee",
	"skis", "snowboard", "sports ball", "kite", "baseball bat", "baseball glove", "skateboard", "surfboard", "tennis racket", "bottle",
	"wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple", "sandwich", "orange",
	"broccoli", "carrot", "hot dog", "pizza", "donut", "cake", "chair", "couch", "potted plant", "bed",
	"dining table", "toilet", "tv", "laptop", "mouse", "remote", "keyboard", "cell phone", "microwave", "oven",
	"toaster", "sink", "refrigerator", "book", "clock", "vase", "scissors", "teddy bear", "hair drier", "toothbrush",
];
const COCO_ANIMALS = COCO_CLASSES.slice(14, 24).concat("teddy bear");

// Dạng AiModelDetailResponse (nhánh feat/g4-model-upload)
function model(overrides) {
	return {
		id: "m-0",
		name: "model",
		format: "onnx",
		sha256: "aaaaaaaabbbbbbbbccccccccdddddddd",
		sizeBytes: 10 * 1024 * 1024,
		status: "VALIDATED",
		task: "detect",
		classNames: ["person", "knife"],
		imgsz: 640,
		inferMs: 18.4,
		rejectReason: null,
		note: null,
		sourceModelId: null,
		convertedModelId: null,
		rpcPending: false,
		rpcEdgeId: null,
		lastCheckStatus: null,
		lastCheckMessage: null,
		lastCheckEdgeId: null,
		lastCheckAt: null,
		versionCount: 0,
		usedByActiveVersion: false,
		...overrides,
	};
}

const MODELS = [
	model({ id: "m-built", name: "yolo26n", format: "pt", status: "BUILT_IN", sha256: "9b09cc8bf347f0fc", versionCount: 7, usedByActiveVersion: true, inferMs: null }),
	model({ id: "m-up", name: "uploaded-one", status: "UPLOADED", imgsz: null, classNames: null, inferMs: null }),
	model({ id: "m-conv", name: "converting-pt", format: "pt", status: "CONVERTING", rpcPending: true, rpcEdgeId: "edge-01", imgsz: null, classNames: null, inferMs: null }),
	model({ id: "m-pt", name: "campus-pt", format: "pt", status: "CONVERTED", convertedModelId: "m-onnx", imgsz: null, classNames: null, inferMs: null }),
	model({ id: "m-val", name: "validating-onnx", status: "VALIDATING", rpcPending: true, rpcEdgeId: "edge-02", imgsz: null, classNames: null, inferMs: null }),
	model({ id: "m-onnx", name: "campus-onnx", status: "VALIDATED", sourceModelId: "m-pt", versionCount: 1, lastCheckStatus: "FAILED", lastCheckMessage: "Edge edge-01 không phản hồi sau 300 s", lastCheckEdgeId: "edge-01", lastCheckAt: "2026-12-11T01:00:00Z" }),
	model({ id: "m-rej", name: "no-person", status: "REJECTED", rejectReason: "class_names không có person", lastCheckStatus: "FAILED", lastCheckMessage: "class_names không có person" }),
	model({ id: "m-ret", name: "deleted-one", status: "RETIRED" }),
];

const noop = () => {};

it("tooltip chạy thử phân biệt ảnh mẫu và video thực tế", () => {
	const out = html(panel.AiModelList, { models: [model()] });
	const badge = out.match(/<span[^>]*data-status="VALIDATED"[^>]*>/)[0];
	assert.match(badge, /title="Mô hình đã chạy thử thành công trên ảnh mẫu\. Độ chính xác trên video thực tế chưa được đánh giá\."/);
	assert.doesNotMatch(badge, /đạt chuẩn|đã kiểm chứng/);
});

describe("Khối Model: danh sách", () => {
	it("cột Lớp xử lý chỉ tóm tắt người và động vật; tooltip chỉ có lớp động vật", () => {
		const classes = Object.freeze([...COCO_CLASSES]);
		const out = html(panel.AiModelList, {
			models: [model({ id: "coco", name: "yolo26s", classNames: classes }), model({ id: "person", classNames: ["person"] })],
		});
		assert.match(out, />Lớp xử lý</);
		assert.match(out, new RegExp(`title="${COCO_ANIMALS.join(", ")}">Người · Động vật \\(11 loài\\)<`));
		assert.match(out, /<span>Người<\/span>/);
		assert.doesNotMatch(out, /Số lớp|>80<|knife|toothbrush/);
		assert.deepEqual(classes, COCO_CLASSES);
	});

	it("hiện đủ 8 trạng thái với badge, tên, định dạng, số lớp, imgsz, thời gian 1 khung, số version", () => {
		const out = html(panel.AiModelList, { models: MODELS, onRevalidate: noop, onDelete: noop, onJump: noop });
		["BUILT_IN", "UPLOADED", "CONVERTING", "CONVERTED", "VALIDATING", "VALIDATED", "REJECTED", "RETIRED"].forEach((s) =>
			assert.match(out, new RegExp(`data-status="${s}"`), s),
		);
		assert.match(out, />Dựng sẵn</);
		assert.match(out, />Đang chuyển sang \.onnx</);
		assert.match(out, />Đang kiểm tra</);
		assert.match(out, />Chờ kiểm tra</);
		assert.match(out, />Chạy thử thành công</);
		assert.match(out, />Bị từ chối</);
		assert.match(out, /\.onnx/);
		assert.match(out, /640 px/);
		assert.match(out, /18\.4 ms/);
		assert.match(out, />Đang chạy</);
		assert.match(out, /9b09cc8b/);
	});

	it("hiện người và thời điểm tải lên", () => {
		const uploaded = model({
			uploadedByName: "Nguyễn Văn An",
			createdAt: new Date(2026, 11, 11, 1, 2, 3).toISOString(),
		});
		const out = html(panel.AiModelList, { models: [uploaded] });
		assert.match(out, />Người tải lên</);
		assert.match(out, />Thời điểm tải lên</);
		assert.match(out, />Nguyễn Văn An</);
		assert.match(out, /01:02:03 11\/12\/2026/);
	});

	it("REJECTED hiện lý do; .pt CONVERTED có liên kết tới bản .onnx; kết quả kiểm tra FAILED là cảnh báo vàng", () => {
		const out = html(panel.AiModelList, { models: MODELS, onRevalidate: noop, onDelete: noop, onJump: noop });
		assert.match(out, /<strong>Mô hình không có lớp &quot;person&quot;/);
		assert.match(out, /Bản \.onnx: campus-onnx/);
		assert.match(out, /Chuyển từ campus-pt/);
		assert.match(out, /data-tone="warning"[^>]*>|data-tone="warning"/);
		assert.match(out, /Thiết bị biên không phản hồi trong thời gian cho phép/);
		assert.match(out, /aim-check--warning/);
	});

	it("BUILT_IN không có nút Xoá / Kiểm tra lại; model đang chờ edge không có nút Kiểm tra lại", () => {
		const built = html(panel.AiModelList, { models: [MODELS[0]], onRevalidate: noop, onDelete: noop });
		assert.doesNotMatch(built, />Xoá</);
		assert.doesNotMatch(built, />Kiểm tra lại</);
		const converting = html(panel.AiModelList, { models: [MODELS[2]], onRevalidate: noop, onDelete: noop });
		assert.doesNotMatch(converting, />Kiểm tra lại</);
		assert.match(converting, />Xoá</);
		const rejected = html(panel.AiModelList, { models: [MODELS[6]], onRevalidate: noop, onDelete: noop });
		assert.match(rejected, />Kiểm tra lại</);
		assert.match(rejected, />Xoá</);
	});

	it("khối Model chỉ giữ nút Làm mới và ghi chú tự làm mới khi còn model đang chờ edge", () => {
		const out = html(panel.default, { models: MODELS, maxUploadMb: 200, onReload: noop });
		assert.doesNotMatch(out, /Tải mô hình lên/);
		assert.match(out, /Làm mới/);
		assert.match(out, /2 mô hình đang chờ thiết bị biên xử lý; danh sách tự làm mới trong thời gian theo dõi/);
		const idle = html(panel.default, { models: [MODELS[0]], onReload: noop });
		assert.doesNotMatch(idle, /tự làm mới/);
	});
});

describe("Khối Model: tải lên", () => {
	const ONNX_HINT = "Hệ thống chỉ nhận mô hình ONNX. Hãy xuất mô hình sang .onnx trước khi tải lên.";

	it("hướng dẫn .onnx luôn hiện (chưa chọn file, chọn .onnx, có lỗi)", () => {
		const cases = [
			{},
			{ file: { name: "a.onnx", size: 1024 } },
			{ errors: { file: "Chỉ nhận file model .onnx", general: "x" } },
		];
		cases.forEach((extra) => {
			const out = html(panel.AiModelUploadDialog, { isOpen: true, maxUploadMb: 200, onClose: noop, ...extra });
			assert.ok(out.includes(ONNX_HINT), JSON.stringify(extra));
		});
	});

	it("giới hạn dung lượng theo cấu hình (prop), không viết cứng; chỉ chấp nhận .onnx", () => {
		assert.match(html(panel.AiModelUploadDialog, { isOpen: true, maxUploadMb: 150, onClose: noop }), /Dung lượng tối đa: 150 MB/);
		assert.match(html(panel.AiModelUploadDialog, { isOpen: true, maxUploadMb: 300, onClose: noop }), /Dung lượng tối đa: 300 MB/);
		const unknown = html(panel.AiModelUploadDialog, { isOpen: true, maxUploadMb: null, onClose: noop });
		assert.match(unknown, /Dung lượng tối đa theo cấu hình hệ thống/);
		assert.match(unknown, /accept="\.onnx"/);
	});

	it("AI_MODEL_DUPLICATE: 'Mô hình đã tồn tại' + liên kết tới model cũ; lỗi theo ô name", () => {
		const out = html(panel.AiModelUploadDialog, {
			isOpen: true,
			errors: { general: "Mô hình đã tồn tại", name: "Tên model tối đa 100 ký tự" },
			duplicate: { id: "m-onnx", name: "campus-onnx" },
			onClose: noop,
		});
		assert.match(out, /Mô hình đã tồn tại/);
		assert.match(out, /Xem mô hình cũ: campus-onnx/);
		assert.match(out, /Tên model tối đa 100 ký tự/);
	});

	it("xoá có hộp thoại xác nhận; lỗi AI_MODEL_IN_USE hiện trong hộp thoại", () => {
		const out = html(panel.AiModelDeleteDialog, {
			model: MODELS[5],
			error: "Mô hình đang được 1 phiên bản cấu hình AI dùng, không xoá được",
			onConfirm: noop,
			onClose: noop,
		});
		assert.match(out, /Xoá mô hình <strong>campus-onnx<\/strong>/);
		assert.match(out, /Mô hình đang được 1 phiên bản cấu hình AI dùng, không xoá được/);
	});
});

describe("Đổi model khi lưu version", () => {
	it("nút tải lên nằm sau dropdown trong form của ADMIN (Tab 1 Mô hình & Độ nhạy)", () => {
		const out = html(panel.AiModelSelect, { models: MODELS, onReload: noop });
		assert.match(out, /<\/select>.*<button[^>]*>.*Tải mô hình lên/s);
		const tuning = readFileSync(path.join(ROOT, "src/components/aiProfile/AiModelTuningTab.jsx"), "utf8");
		assert.match(tuning, /canLoadModels \? \(\s*<AiModelSelect[^>]*onReload=\{onReloadModels\}/);
		const section = readFileSync(path.join(ROOT, "src/components/aiProfile/AiProfileSection.jsx"), "utf8");
		assert.match(section, /canLoadModels = canSeeModelBlock\(role, parts\) && modelsTab/);
		const css = readFileSync(path.join(ROOT, "src/styles/AiProfile.css"), "utf8");
		assert.match(css, /\.aim-select\s*\{[^}]*display: flex;[^}]*flex-wrap: wrap;/);
	});

	it("model ACTIVE không hợp lệ chỉ để hiển thị", () => {
		const activeModel = model({ status: "REJECTED" });
		for (const models of [[activeModel], []]) {
			const out = html(panel.AiModelSelect, { models, activeModel, value: activeModel.id });
			assert.match(out, /<option[^>]*value="m-0"[^>]*disabled/);
		}
	});

	it("ô chọn Model chỉ có model VALIDATED / BUILT_IN, mặc định model đang chạy", () => {
		const out = html(panel.AiModelSelect, { models: MODELS, activeModel: { id: "m-built", name: "yolo26n" }, value: "m-built", onChange: noop });
		const options = [...out.matchAll(/<option[^>]*value="([^"]+)"/g)].map((m) => m[1]);
		assert.deepEqual(options, ["m-built", "m-onnx"]);
		assert.match(out, /<option value="m-built" selected="">/);
	});

	const PARAMS = [
		{ key: "face_match_threshold", value: 0.55, groupCode: "A", label: "Ngưỡng trùng khớp danh tính", editable: true },
		{ key: "identity_grace_seconds", value: 1.5, unit: "giây", groupCode: "A", label: "Thời gian chờ xác định danh tính", editable: true },
		{ key: "detection_confidence", value: 0.4, groupCode: "B", label: "Ngưỡng phát hiện người", editable: true, minValue: 0.3, maxValue: 0.65 },
		{ key: "imgsz", value: 640, unit: "px", groupCode: "B", label: "Kích thước ảnh đầu vào model", editable: false },
	];
	const EDITED = { face_match_threshold: "0.55", identity_grace_seconds: "1.5", detection_confidence: "0.4", imgsz: "640" };
	const ACTIVE_MODEL = { id: "m-built", name: "yolo26n", sha256: "9b09cc8bf347f0fc", imgsz: 640 };
	const NEW_MODEL = { id: "m-onnx", name: "campus-onnx", sha256: "aaaaaaaabbbb", imgsz: 960, classNames: COCO_CLASSES };
	const PERSON_ONLY = [{ class_name: "person", action: "EVALUATE_ACCESS" }];
	const confidence = { key: "animal_detection_confidence", minValue: 0.23, maxValue: 0.72, value: 0.31 };
	const DRAFT = buildClassPolicyDraft(PERSON_ONLY, NEW_MODEL.classNames, COCO_CLASSES, confidence.value);
	const renderGroupC = (draft, extra = {}) => html(switchDialog.default, {
		isOpen: true, activeModel: ACTIVE_MODEL, newModel: NEW_MODEL, draft, params: [confidence], onClose: noop, ...extra,
	}).split('data-testid="aim-switch-group-c"')[1].split("</section>")[0];

	it("nhóm A chỉ hiển thị; nhóm B có 'Giữ giá trị cũ' (mặc định tích); imgsz theo mô hình mới, có ghi chú khi khác", () => {
		const out = html(switchDialog.default, {
			isOpen: true, activeModel: ACTIVE_MODEL, newModel: NEW_MODEL, params: PARAMS, edited: EDITED,
			keepB: { detection_confidence: true }, draft: DRAFT, onClose: noop,
		});
		assert.match(out, /Mô hình đang dùng <strong>yolo26n<\/strong>, mô hình mới <strong>campus-onnx<\/strong>/);
		const groupA = out.split('data-testid="aim-switch-group-a"')[1].split("</section>")[0];
		assert.match(groupA, /Ngưỡng trùng khớp danh tính/);
		assert.match(groupA, /1\.5 giây/);
		assert.doesNotMatch(groupA, /<input/);
		const groupB = out.split('data-testid="aim-switch-group-b"')[1].split("</section>")[0];
		assert.match(groupB, /Giữ giá trị cũ \(0\.4\)/);
		assert.match(groupB, /type="checkbox"[^>]*checked=""/);
		assert.doesNotMatch(groupB, /name="switch-detection_confidence"/);
		assert.match(groupB, /960 px · chỉ đọc, theo mô hình mới/);
		assert.match(groupB, /Mô hình mới dùng ảnh đầu vào 960 px \(mô hình đang chạy 640 px\)/);
		const unticked = html(switchDialog.default, {
			isOpen: true, activeModel: ACTIVE_MODEL, newModel: NEW_MODEL, params: PARAMS, edited: EDITED,
			keepB: { detection_confidence: false }, draft: DRAFT, onClose: noop,
		});
		assert.match(unticked, /name="switch-detection_confidence"/);
	});

	it("COCO hiện đủ 80 lớp, ghim person trước khung cuộn và đếm 11 lớp đang phát hiện", () => {
		const out = renderGroupC(DRAFT);
		assert.deepEqual([...out.matchAll(/data-class="([^"]+)"/g)].map((m) => m[1]), COCO_CLASSES);
		assert.ok(out.indexOf('data-class="person"') < out.indexOf('class="aimp-picker__scroll"'));
		assert.match(out, /Xét quyền ra vào \(cố định\)/);
		assert.match(out, /Đang phát hiện: Người \+ <strong>11 \/ 79<\/strong>/);
		assert.match(out, /Tất cả \(79\).*Đang phát hiện \(11\).*Động vật \(11\)/);
		assert.match(out, /type="search"/);
		assert.match(out, /Phát hiện tất cả động vật.*Bỏ qua tất cả lớp/);
		assert.match(out, /Lớp mới mặc định là “Bỏ qua”/);
		assert.equal((out.match(/aria-pressed=/g) || []).length, 79 * 2 + 3);
		assert.equal((out.match(/type="range"/g) || []).length, 11);
		assert.doesNotMatch(out, /Chỉ ghi nhật ký|Cảnh báo/);
	});

	it("payload COCO có đủ 80 lớp, min_conf chỉ gửi khi Phát hiện", () => {
		const payload = toClassPoliciesPayload(DRAFT);
		assert.equal(payload.length, 80);
		assert.deepEqual(payload.map(({ class_name }) => class_name), COCO_CLASSES);
		for (const policy of payload) {
			const animal = COCO_ANIMALS.includes(policy.class_name);
			assert.equal(policy.action, policy.class_name === "person" ? "EVALUATE_ACCESS" : animal ? "ALERT" : "IGNORE");
			assert.equal(policy.min_conf, animal ? confidence.value : undefined);
		}
	});

	it("lớp mới chưa bật không có slider, chọn Phát hiện hiện slider riêng cả khi không phải động vật", () => {
		const draft = buildClassPolicyDraft(PERSON_ONLY, ["person", "fire"], ["person", "dog", "knife"], 0.31);
		assert.doesNotMatch(renderGroupC(draft), /type="range"/);
		draft.rows = setClassAction(draft.rows, "fire", "ALERT");
		const out = renderGroupC(draft);
		assert.match(out, /Lớp mới.*Đã đổi|Đã đổi.*Lớp mới/);
		assert.match(out, /aria-label="Độ nhạy lớp fire".*min="0.23".*max="0.72".*value="0.31"/);
		assert.match(out, /Lớp không còn trong mô hình mới \(bỏ chính sách\): dog, knife/);
	});

	it("lớp cũ LOG_ONLY hiện nút khóa, không ảnh hưởng lựa chọn của lớp khác", () => {
		const draft = buildClassPolicyDraft([...PERSON_ONLY, { class_name: "knife", action: "LOG_ONLY" }], ["person", "knife", "dog"]);
		const out = renderGroupC(draft);
		assert.match(out, /<button[^>]*disabled=""[^>]*aria-pressed="true">Chỉ ghi nhật ký \(cấu hình cũ\)/);
		assert.equal(out.match(/cấu hình cũ/g).length, 1);
	});

	it("mô hình mới không có person → báo rõ và khoá nút Tiếp tục", () => {
		const out = html(switchDialog.default, {
			isOpen: true, activeModel: ACTIVE_MODEL, newModel: { ...NEW_MODEL, classNames: ["car"] }, params: PARAMS, edited: EDITED,
			keepB: {},
			draft: buildClassPolicyDraft(PERSON_ONLY, ["car"]),
			onClose: noop,
		});
		assert.match(out, /data-testid="aim-switch-blocked"/);
		assert.match(out, /Mô hình mới không có lớp &quot;person&quot;/);
		assert.match(out, /<button[^>]*disabled=""[^>]*>[\s\S]*?Tiếp tục/);
	});

	it("lỗi nằm đúng dòng dog và lỗi lớp ngoài model vẫn hiện trong cảnh báo", () => {
		const out = html(switchDialog.default, {
			isOpen: true, activeModel: ACTIVE_MODEL, newModel: NEW_MODEL, params: PARAMS, edited: EDITED,
			keepB: {}, draft: DRAFT, errors: { classes: { dog: "Lỗi chính sách chó", fire: 'Model campus-onnx không có lớp "fire"' } }, onClose: noop,
		});
		const dog = out.split('data-class="dog"')[1].split('data-class="horse"')[0];
		assert.match(dog, /Lỗi chính sách chó/);
		assert.match(out, /aim-switch-error[^]*không có lớp &quot;fire&quot;/);
	});
});

it("giữ nguyên tên mô hình và văn bản người dùng trong danh sách, hộp đổi và lịch sử", () => {
	const name = "Version Model Rollback ACTIVE";
	const oldModel = model({ id: "old", name });
	const newModel = model({ id: "new", name: "Mô hình thử nghiệm" });
	const list = html(panel.AiModelList, { models: [{ ...oldModel, note: "Ghi chú Rollback ACTIVE" }] });
	assert.match(list, /<strong>Version Model Rollback ACTIVE<\/strong>/);
	assert.match(list, />Ghi chú Rollback ACTIVE</);
	const dialog = html(switchDialog.default, {
		isOpen: true, activeModel: oldModel, newModel, params: [], edited: {}, keepB: {},
		draft: { rows: [], removed: [] }, onClose: noop,
	});
	assert.match(dialog, /Mô hình đang dùng <strong>Version Model Rollback ACTIVE<\/strong>/);
	const historyPage = html(history.AiProfileHistoryPanel, {
		page: { content: [{ versionNo: 1, status: "ACTIVE", modelName: name, changeReason: "Lý do Rollback ACTIVE" }], totalPages: 1 },
		role: "ADMIN", onDetail: noop, onRollback: noop,
	});
	assert.match(historyPage, />Version Model Rollback ACTIVE</);
	assert.match(historyPage, />Lý do Rollback ACTIVE</);
});

it("Việt hóa lỗi hệ thống nhưng giữ tên mô hình xuất hiện trong lỗi", () => {
	const out = html(panel.AiModelList, { models: [model({
		status: "REJECTED",
		rejectReason: "Bản .onnx sau chuyển đổi trùng model Version Model Rollback ACTIVE (00000000-0000-0000-0000-000000000001)",
		lastCheckStatus: "FAILED",
		lastCheckMessage: "Edge edge-01 báo lỗi khi kiểm tra model",
	})] });
	assert.match(out, /Bản \.onnx sau chuyển đổi trùng mô hình Version Model Rollback ACTIVE/);
	assert.match(out, /Thiết bị biên báo lỗi khi kiểm tra mô hình/);
});

it("giấu lỗi gốc của cả hai cột trong chi tiết đóng, giữ nguyên kết quả đạt", () => {
	const raw = "Edge edge-mac-lucas-01 báo lỗi khi kiểm tra model: AssertionError: torch.Size([0, 1]) (ERR_MODEL_LOAD)";
	const out = html(panel.AiModelList, { models: [
		model({ id: "a", status: "REJECTED", rejectReason: raw }),
		model({ id: "b", status: "VALIDATED", lastCheckStatus: "FAILED", lastCheckMessage: raw }),
		model({ id: "c", status: "VALIDATED", lastCheckStatus: "PASSED", lastCheckMessage: "Chạy thử đạt" }),
	] });
	const details = out.match(/<details[^>]*>[\s\S]*?<\/details>/g);
	assert.ok(details.length >= 2);
	for (const item of details) {
		assert.ok(item.startsWith("<details><summary>Chi tiết kỹ thuật</summary>"));
		assert.ok(item.includes(`>${raw}</pre>`));
	}
	const visible = out.replace(/<details[^>]*>[\s\S]*?<\/details>/g, "");
	assert.doesNotMatch(visible, /AssertionError|torch|ERR_MODEL_LOAD|edge-mac-lucas/);
	assert.match(visible, /<strong>Thiết bị biên không chạy thử được mô hình.<\/strong>/);
	assert.match(visible, /xuất lại tệp .onnx/);
	assert.match(visible, /Chạy thử đạt/);
});

describe("Chỗ khác", () => {
	it("model đang chạy chỉ hiện tên, tooltip giữ trọn SHA", () => {
		const out = html(runtimePanel.AiProfileRuntimePanel, {
			runtime: {
				activeVersionNo: 8,
				cameras: [{ cameraId: "c1", cameraCode: "CAM-01", status: "APPLIED", runningProfileVersion: 8, runningModelName: "campus-onnx", runningModelSha256: "aaaaaaaabbbbbbbb" }],
			},
			canManage: true,
			onRepublish: noop,
		});
		assert.match(out, /Mô hình camera đang dùng/);
		assert.match(out, /title="aaaaaaaabbbbbbbb">campus-onnx<\/span>/);
	});

	it("căn giữa tiêu đề và giá trị version đang chạy", () => {
		const out = html(runtimePanel.AiProfileRuntimePanel, {
			runtime: { cameras: [{ cameraId: "c1", runningProfileVersion: 8 }] },
		});
		assert.match(out, /<th [^>]*text-align:center[^>]*>Phiên bản camera đang dùng<\/th>/);
		assert.match(out, /<td [^>]*text-align:center[^>]*>v8<\/td>/);
	});

	it("so SHA với version ACTIVE không phân biệt chữ hoa thường", () => {
		const out = html(runtimePanel.AiProfileRuntimePanel, {
			activeModel: { sha256: "AABBCCDD11223344" },
			runtime: {
				activeVersionNo: 8,
				cameras: [
					{ cameraId: "c1", cameraCode: "CAM-SAME", runningModelSha256: "aabbccdd11223344" },
					{ cameraId: "c2", cameraCode: "CAM-DIFFERENT", runningModelSha256: "aabbccdd11223345" },
					{ cameraId: "c3", cameraCode: "CAM-UNKNOWN", runningModelSha256: null },
				],
			},
		});
		const rows = out.match(/<tr\b[^>]*>[\s\S]*?<\/tr>/g);
		const cameraRow = (code) => rows.find((row) => row.includes(code));
		assert.doesNotMatch(cameraRow("CAM-SAME"), /Khác phiên bản đã kích hoạt/);
		assert.match(cameraRow("CAM-DIFFERENT"), /Khác phiên bản đã kích hoạt/);
		assert.doesNotMatch(cameraRow("CAM-UNKNOWN"), /Khác phiên bản đã kích hoạt/);
	});

	it("tách Quản lý model AI & AI_MODEL ra khỏi SystemConfigPage (8 tab riêng) và dựng Hero + 3 tab mới", () => {
		const page = readFileSync(path.join(ROOT, "src/pages/system/SystemConfigPage.jsx"), "utf8");
		const aiPage = readFileSync(path.join(ROOT, "src/pages/system/AiModelManagementPage.jsx"), "utf8");
		const helpers = readFileSync(path.join(ROOT, "src/utils/systemConfigHelpers.js"), "utf8");
		const uiHelpers = readFileSync(path.join(ROOT, "src/utils/aiModelUiHelpers.js"), "utf8");
		assert.match(helpers, /"CAMERA_RECORDING"/);
		assert.match(page, /configGroup !== "AI_MODEL"/);
		assert.doesNotMatch(page, /<AiProfileSection\b/);
		assert.equal((aiPage.match(/<AiProfileSection\b/g) || []).length, 1);
		assert.match(uiHelpers, /AI_MODEL_OPS_GROUP = "AI_MODEL"/);
		assert.match(uiHelpers, /Mô hình & Độ nhạy/);
		assert.match(uiHelpers, /Kho mô hình & Thiết bị biên/);
		assert.match(uiHelpers, /Vận hành & Lịch sử/);
	});

	it("Hero Status Strip + Tab 1 (Lớp phát hiện và độ nhạy) + Tab 2 (Dropzone & Filter) + Tab 3 (Timeline diff) render chuẩn", () => {
		const hero = heroStrip.default;
		const tuning = tuningTab.default;
		const warehouse = warehouseTab.default;
		const ops = opsHistoryTab.default;

		const heroHtml = html(hero, {
			active: { versionNo: 12, model: { name: "yolo26n", format: "onnx", imgsz: 640, sha256: "12345678abcd" }, activatedByName: "Admin" },
			runtime: { activeVersionNo: 12, cameras: [{ cameraId: "c1", status: "APPLIED" }, { cameraId: "c2", status: "FAILED" }] },
			onViewDevices: noop,
		});
		assert.match(heroHtml, /Phiên bản #12/);
		assert.match(heroHtml, /yolo26n · ONNX · 640px/);
		assert.match(heroHtml, /50%/);
		assert.match(heroHtml, /Xem thiết bị/);

		const tuningHtml = html(tuning, {
			activeModel: { id: "m1", name: "yolo26n", imgsz: 640 },
			selectedModel: { id: "m1", name: "yolo26n", imgsz: 640 },
			models: MODELS,
			canManage: true,
			canLoadModels: true,
			classDraft: buildClassPolicyDraft([{ class_name: "knife", action: "ALERT", min_conf: 0.4 }], ["person", "knife"]),
			params: [
				{ key: "animal_detection_confidence", value: 0.31, minValue: 0.23, maxValue: 0.72 },
				{ key: "imgsz", value: 640, editable: false },
				{ key: "detection_confidence", value: 0.35, minValue: 0.3, maxValue: 0.65, label: "Ngưỡng phát hiện người", editable: true },
			],
			edited: { detection_confidence: "0.35" },
			isDirty: false,
		});
		assert.match(tuningHtml, /Xét quyền ra vào/);
		assert.match(tuningHtml, /Lớp phát hiện của mô hình đang dùng · yolo26n/);
		assert.match(tuningHtml, /Độ nhạy theo lớp đang phát hiện \(1\)/);
		assert.match(tuningHtml, /Mặc định 0.31 · khoảng 0.23 – 0.72/);
		assert.match(tuningHtml, /aria-label="Độ nhạy lớp knife"[^>]*value="0.4"/);
		assert.doesNotMatch(tuningHtml, /Chưa lưu/);
		assert.match(tuningHtml, /type="range"/);
		assert.match(tuningHtml, /640 × 640 px/);

		const whHtml = html(warehouse, {
			canManage: true,
			canLoadModels: true,
			maxUploadMb: 200,
			models: MODELS,
			runtime: { activeVersionNo: 12, cameras: [{ cameraId: "c1", cameraCode: "CAM-01", status: "APPLIED" }] },
		});
		assert.match(whHtml, /Kéo thả tệp mô hình/);
		assert.match(whHtml, /aim-badge--pulse/);
		assert.match(whHtml, /Đang chờ/);
		assert.match(whHtml, /Lỗi/);

		const opsHtml = html(ops, {
			historyPage: {
				number: 0,
				totalPages: 1,
				totalElements: 2,
				content: [
					{ versionNo: 12, status: "ACTIVE", modelName: "yolo26s", params: { detection_confidence: 0.4 }, changeReason: "Nâng cấp" },
					{ versionNo: 11, status: "SUPERSEDED", modelName: "yolo26n", params: { detection_confidence: 0.35 }, changeReason: "Cũ" },
				],
			},
			params: [{ key: "detection_confidence", label: "Ngưỡng phát hiện người" }],
			role: "ADMIN",
		});
		assert.match(opsHtml, /Đổi mô hình: yolo26n → yolo26s/);
		assert.match(opsHtml, /Ngưỡng phát hiện người: 0\.35 → 0\.4/);
	});

	it("hiện lỗi và nhãn Chưa lưu đúng lớp trên thẻ ADMIN, ẩn thẻ khi đổi model hoặc chỉ xem", () => {
		const activeModel = { id: "a", name: "Current", classNames: ["person", "dog", "knife"] };
		const classDraft = buildClassPolicyDraft([], activeModel.classNames, activeModel.classNames, 0.29);
		classDraft.rows = setClassMinConf(classDraft.rows, "dog", 0.33);
		const props = { activeModel, classDraft, canManage: true, isDirty: true,
			params: [{ key: "animal_detection_confidence", value: 0.29, minValue: 0.23, maxValue: 0.72 }] };
		const out = html(tuningTab.default, { ...props, classErrors: { dog: "Sai độ nhạy chó" } });
		assert.match(out.split('data-class="dog"')[1].split('data-class="knife"')[0], /Chưa lưu.*Sai độ nhạy chó/);
		assert.doesNotMatch(out, /Bỏ qua tất cả lớp|Phát hiện tất cả động vật/);
		for (const extra of [{ modelChanged: true }, { canManage: false }]) {
			assert.doesNotMatch(html(tuningTab.default, { ...props, ...extra }), /aimp-class-policies|Độ nhạy theo lớp đang phát hiện/);
		}
	});

	it("đang đổi model vẫn hiện cảnh báo thiếu person và lỗi theo lớp", () => {
		const common = {
			activeModel: { id: "m1", name: "Current", imgsz: 640 },
			modelChanged: true,
			canManage: true,
			isDirty: true,
		};
		const out = html(tuningTab.default, {
			...common,
			classDraft: {
				rows: [{ className: "dog", action: "IGNORE" }],
				blocked: true,
				blockMessage: "Mô hình thiếu lớp person.",
			},
			classErrors: { dog: "Lỗi chính sách cho lớp dog." },
		});
		assert.doesNotMatch(out, /aimp-class-policies|data-class="dog"/);
		assert.match(out, /aim-switch-blocked/);
		assert.match(out, /Mô hình thiếu lớp person/);
		assert.match(out, /aimp-class-policy-errors[^]*Lỗi chính sách cho lớp dog/);
		assert.match(out, /<button[^>]*disabled[^>]*>(?:(?!<button)[^])*Lưu &amp; kích hoạt/);
	});

	it("lịch sử version hiện model của từng version", () => {
		const out = html(history.AiProfileHistoryPanel, {
			page: { content: [{ versionNo: 8, status: "ACTIVE", modelName: "campus-onnx" }, { versionNo: 7, status: "SUPERSEDED", modelName: "yolo26n" }], totalPages: 1 },
			role: "ADMIN",
			onDetail: noop,
			onRollback: noop,
		});
		assert.match(out, />Mô hình</);
		assert.match(out, /campus-onnx/);
		assert.match(out, /yolo26n/);
	});

	it("route /admin/system-configurations chỉ ADMIN và /admin/ai-models cho ADMIN + FM", () => {
		const app = readFileSync(path.join(ROOT, "src/App.jsx"), "utf8");
		const route = app.match(/path="\/admin\/system-configurations"[\s\S]*?<\/ProtectedRoute>/)[0];
		assert.match(route, /allowedRoles=\{\[ROLES\.ADMIN\]\}/);
		const aiRoute = app.match(/path="\/admin\/ai-models"[\s\S]*?<\/ProtectedRoute>/)[0];
		assert.match(aiRoute, /ROLES\.ADMIN/);
		assert.match(aiRoute, /ROLES\.FACILITY_MANAGER/);
	});
});
