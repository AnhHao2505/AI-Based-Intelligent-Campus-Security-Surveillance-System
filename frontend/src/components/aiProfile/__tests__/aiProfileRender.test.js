import assert from "node:assert/strict";
import { after, before, describe, it } from "node:test";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";
import react from "@vitejs/plugin-react";

// Frontend chưa có jsdom / testing-library (và không thêm thư viện): dựng component bằng Vite SSR rồi render ra HTML tĩnh,
// kiểm nội dung theo vai trò và dữ liệu API. Logic quyết định nằm ở utils/aiProfileHelpers (đã có test riêng).
const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../../../..");

let server;
let params;
let confirm;
let reasonDialogs;
let runtimePanel;
let history;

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
	params = await server.ssrLoadModule("/src/components/aiProfile/AiProfileParamsCard.jsx");
	confirm = await server.ssrLoadModule("/src/components/aiProfile/AiProfileConfirmDialog.jsx");
	reasonDialogs = await server.ssrLoadModule("/src/components/aiProfile/AiProfileReasonDialogs.jsx");
	runtimePanel = await server.ssrLoadModule("/src/components/aiProfile/AiProfileRuntimePanel.jsx");
	history = await server.ssrLoadModule("/src/components/aiProfile/AiProfileHistoryPanel.jsx");
});

after(async () => {
	await server?.close();
});

const html = (Component, props) => renderToStaticMarkup(createElement(Component, props));

const ACTIVE = {
	versionNo: 7,
	status: "ACTIVE",
	model: { name: "yolo26n", format: "pt", sha256: "9b09cc8bf347f0fc8a5f7657480587f25db09b34bf33b0652110fb03a8ad4fef" },
	createdByName: "Quản trị viên",
	createdByCode: "AD-001",
	activatedAt: "2026-12-10T01:00:00.000Z",
	params: [
		{ key: "face_match_threshold", value: 0.55, dataType: "DECIMAL", minValue: 0.5, maxValue: 0.65, unit: null, groupCode: "A", displayOrder: 1, label: "Ngưỡng trùng khớp danh tính", tooltip: "Càng cao càng khó khớp", editable: true },
		{ key: "identity_grace_seconds", value: 1.5, dataType: "DECIMAL", minValue: 0.5, maxValue: 3, unit: "giây", groupCode: "A", displayOrder: 3, label: "Thời gian chờ xác định danh tính", tooltip: "Chờ nhận diện mặt", editable: true },
		{ key: "detection_confidence", value: 0.4, dataType: "DECIMAL", minValue: 0.3, maxValue: 0.65, unit: null, groupCode: "B", displayOrder: 1, label: "Ngưỡng phát hiện người", tooltip: null, editable: true },
		{ key: "imgsz", value: 640, dataType: "INTEGER", minValue: null, maxValue: null, unit: "px", groupCode: "B", displayOrder: 2, label: "Kích thước ảnh đầu vào model", tooltip: "Cố định theo model (chỉ xem)", editable: false },
		{ key: "animal_detection_confidence", value: 0.25, dataType: "DECIMAL", minValue: 0.25, maxValue: 0.65, unit: null, groupCode: "B", displayOrder: 5, label: "Ngưỡng phát hiện động vật", editable: true },
	],
};

describe("Khối 1: tham số nhận diện (có version)", () => {
	it("thẻ trên cùng: Đang chạy v{N} · model (format, sha256 8 ký tự) · kích hoạt bởi", () => {
		const out = html(params.AiProfileActiveCard, { active: ACTIVE });
		assert.match(out, /Đang chạy v7/);
		assert.match(out, /Mô hình yolo26n \(pt, 9b09cc8b\)/);
		assert.match(out, /kích hoạt bởi Quản trị viên \(AD-001\) lúc /);
		assert.doesNotMatch(out, /9b09cc8bf3/);
	});

	it("ẩn mục tiêu tổng thời gian, vẫn hiện ô chờ xác định danh tính", () => {
		const target = { key: "alert_target_seconds", label: "Mục tiêu tổng thời gian ra cảnh báo", groupCode: "A", value: 5, editable: true };
		const active = { ...ACTIVE, params: [...ACTIVE.params, target] };
		const out = html(params.AiProfileParamsForm, { active, edited: {}, canManage: true });
		assert.doesNotMatch(out, /alert_target_seconds|Mục tiêu tổng thời gian ra cảnh báo/);
		assert.match(out, /identity_grace_seconds/);
		assert.ok(active.params.includes(target));
	});

	it("ADMIN: form theo specs (nhãn, tooltip, đơn vị, min/max từ API), imgsz chỉ đọc, có nút lưu", () => {
		const out = html(params.AiProfileParamsForm, {
			active: ACTIVE, edited: { face_match_threshold: "0.55", identity_grace_seconds: "1.5", detection_confidence: "0.4", imgsz: "640" },
			canManage: true, dirty: true, onChange() {}, onSave() {}, onReset() {}, onReload() {},
		});
		assert.match(out, /Các tham số này được lưu theo phiên bản; mỗi lần lưu cần nhập lý do\./);
		assert.match(out, /Nhận diện danh tính/);
		assert.match(out, /Phát hiện người/);
		assert.match(out, /Ngưỡng trùng khớp danh tính/);
		assert.match(out, /data-tooltip="Càng cao càng khó khớp"/);
		assert.match(out, /tối thiểu 0\.5 — tối đa 0\.65/);
		assert.match(out, /tối thiểu 0\.5 — tối đa 3 giây/);
		assert.match(out, /min="0\.5"[^>]*max="0\.65"|max="0\.65"[^>]*min="0\.5"/);
		// imgsz: chỉ đọc (disabled + tag), không có hint giới hạn
		const imgszInput = out.match(/<input[^>]*name="imgsz"[^>]*>/)[0];
		assert.match(imgszInput, /disabled/);
		assert.match(out, /Kích thước ảnh đầu vào mô hình/);
		assert.match(out, /Chỉ đọc/);
		// Tham số sửa được không bị khoá
		const faceInput = out.match(/<input[^>]*name="face_match_threshold"[^>]*>/)[0];
		assert.doesNotMatch(faceInput, /disabled/);
		assert.match(out, /Lưu thành phiên bản mới/);
	});

	it("FACILITY_MANAGER: form ở chế độ chỉ đọc, không có nút lưu / hoàn tác", () => {
		const out = html(params.AiProfileParamsForm, {
			active: ACTIVE, edited: { face_match_threshold: "0.55", identity_grace_seconds: "1.5", detection_confidence: "0.4", imgsz: "640" },
			canManage: false, dirty: true, onChange() {}, onSave() {}, onReset() {}, onReload() {},
		});
		assert.doesNotMatch(out, /Lưu thành phiên bản mới/);
		assert.doesNotMatch(out, /Hoàn tác/);
		for (const name of ["face_match_threshold", "identity_grace_seconds", "detection_confidence", "imgsz", "animal_detection_confidence"]) {
			assert.match(out.match(new RegExp(`<input[^>]*name="${name}"[^>]*>`))[0], /disabled/);
		}
	});

	it("ADMIN thấy ngưỡng phát hiện động vật trong nhóm phát hiện và sửa được", () => {
		const out = html(params.AiProfileParamsForm, {
			active: ACTIVE, edited: { animal_detection_confidence: "0.25" },
			canManage: true, groupCodes: ["B"], onChange() {},
		});
		assert.match(out, />Phát hiện người và động vật<\/h3>/);
		assert.match(out, /Ngưỡng phát hiện động vật/);
		const input = out.match(/<input[^>]*name="animal_detection_confidence"[^>]*>/)?.[0];
		assert.ok(input);
		for (const attr of ['type="number"', 'min="0.25"', 'max="0.65"', 'value="0.25"']) {
			assert.ok(input.includes(attr));
		}
		assert.doesNotMatch(input, /disabled|readOnly/i);
	});

	it("lỗi từng ô hiện dưới ô theo param_key; xung đột hiện câu + nút Tải lại", () => {
		const out = html(params.AiProfileParamsForm, {
			active: ACTIVE, edited: { face_match_threshold: "0.9", identity_grace_seconds: "1.5", detection_confidence: "0.4", imgsz: "640" },
			errors: { face_match_threshold: "Giá trị phải từ 0.5 đến 0.65" },
			alert: { kind: "conflict", message: "Có người vừa lưu phiên bản mới. Tải lại để xem" },
			canManage: true, dirty: true, onChange() {}, onSave() {}, onReset() {}, onReload() {},
		});
		assert.match(out, /Giá trị phải từ 0\.5 đến 0\.65/);
		assert.match(out, /Có người vừa lưu phiên bản mới\. Tải lại để xem/);
		assert.match(out, />Tải lại</);
	});

	it("dialog xác nhận: bảng Tham số | Hiện tại | Mới, ô lý do, KHÔNG có ô mật khẩu", () => {
		const out = html(confirm.default, {
			isOpen: true, title: "Lưu thành phiên bản mới", intro: "Xác nhận...",
			rows: [
				{ key: "face_match_threshold", label: "Ngưỡng trùng khớp danh tính", current: "0.55", next: "0.6" },
				{ key: "min_conf:dog", label: "Độ nhạy lớp dog", current: "0.25", next: "0.40" },
			],
			reason: "", errors: {}, onChangeReason() {}, onSubmit() {}, onClose() {},
		});
		assert.match(out, /<th>Tham số<\/th><th>Hiện tại<\/th><th>Mới<\/th>/);
		assert.match(out, /<td>Ngưỡng trùng khớp danh tính<\/td><td>0\.55<\/td><td class="aip-change-table__new">0\.6<\/td>/);
		assert.match(out, /<td>Độ nhạy lớp dog<\/td><td>0\.25<\/td><td class="aip-change-table__new">0\.40<\/td>/);
		assert.match(out, /<textarea/);
		assert.doesNotMatch(out, /type="password"/);
		assert.doesNotMatch(out, /Mật khẩu/);
	});

	it("dialog: nút xác nhận khoá khi submitDisabled, mở khi không", () => {
		const props = {
			isOpen: true, title: "Lưu thành version mới", rows: [], reason: "ngắn", submitLabel: "Lưu & kích hoạt",
			errors: { reason: "Lý do thay đổi phải có từ 10 đến 500 ký tự (hiện có 4)." },
			onChangeReason() {}, onSubmit() {}, onClose() {},
		};
		const locked = html(confirm.default, { ...props, submitDisabled: true });
		assert.match(locked, /data-testid="aip-reason-error">Lý do thay đổi phải có từ 10 đến 500 ký tự/);
		assert.match(buttonFor(locked, "Lưu &amp; kích hoạt"), /disabled/);

		const open = html(confirm.default, { ...props, reason: "Đổi cấu hình cho camera cổng", errors: {}, submitDisabled: false });
		assert.doesNotMatch(buttonFor(open, "Lưu &amp; kích hoạt"), /disabled/);
	});

	it("dialog: lỗi lý do (câu của backend, không giới hạn viết cứng) và lỗi chung hiện đúng ô", () => {
		const out = html(confirm.default, {
			isOpen: true, title: "t", rows: [], reason: "ngắn",
			errors: { reason: "Lý do thay đổi phải từ 10 đến 500 ký tự", general: "Có lỗi khác từ backend" },
			onChangeReason() {}, onSubmit() {}, onClose() {},
		});
		assert.match(out, /data-testid="aip-reason-error">Lý do thay đổi phải từ 10 đến 500 ký tự</);
		assert.match(out, /Có lỗi khác từ backend/);
		// Component không tự đặt giới hạn: không có minLength / maxLength trên ô lý do
		assert.doesNotMatch(out.match(/<textarea[^>]*>/)[0], /minlength|maxlength/i);
	});
});

/** Tag <button> có nội dung chữ đúng bằng label (bỏ thẻ con); ném lỗi nếu không thấy. */
function buttonFor(out, label) {
	const found = out.split("<button").slice(1).map((seg) => "<button" + seg.split("</button>")[0])
		.find((tag) => tag.replace(/<[^>]+>/g, "").trim() === label);
	assert.ok(found, `Không thấy nút "${label}"`);
	return found;
}

describe("AiProfileReasonDialogs: cả ba luồng xác nhận bằng lý do, không mật khẩu", () => {
	const LIMITS = { min: 10, max: 500, loaded: true };
	const base = {
		saveDialog: null, rollbackTarget: null, modelChanged: false,
		dialog: { reason: "", errors: {}, submitting: false }, reasonLimits: LIMITS,
		onChangeReason() {}, onSubmitSave() {}, onSubmitRollback() {}, onClose() {},
	};
	const FLOWS = [
		{ name: "lưu version (chỉ tham số)", label: "Lưu &amp; kích hoạt", subject: "Lý do thay đổi", props: { saveDialog: { rows: [] } } },
		{ name: "lưu version kèm đổi model", label: "Lưu &amp; kích hoạt", subject: "Lý do thay đổi", props: { saveDialog: { rows: [] }, modelChanged: true } },
		{ name: "khôi phục phiên bản", label: "Khôi phục phiên bản này", subject: "Lý do khôi phục", props: { rollbackTarget: { versionNo: 6 } } },
	];
	const render = (flow, dialog, extra = {}) => html(reasonDialogs.default, { ...base, ...flow.props, dialog: { ...base.dialog, ...dialog }, ...extra });

	for (const flow of FLOWS) {
		it(`${flow.name}: không có ô mật khẩu, có ô lý do`, () => {
			const out = render(flow, { reason: "Đổi cấu hình cho camera cổng" });
			assert.doesNotMatch(out, /type="password"/);
			assert.doesNotMatch(out, /Mật khẩu/);
			assert.match(out, /<textarea/);
		});

		it(`${flow.name}: nút khoá khi lý do trống / quá ngắn / quá dài / có ký tự cấm, báo đúng lỗi; mở khi hợp lệ`, () => {
			const empty = render(flow, { reason: "" });
			assert.match(buttonFor(empty, flow.label), /disabled/);
			assert.doesNotMatch(empty, /data-testid="aip-reason-error"/);

			const spaces = render(flow, { reason: "            " });
			assert.match(buttonFor(spaces, flow.label), /disabled/);

			const short = render(flow, { reason: "ngắn" });
			assert.match(buttonFor(short, flow.label), /disabled/);
			assert.match(short, new RegExp(`aip-reason-error">${flow.subject} phải có từ 10 đến 500 ký tự \\(hiện có 4\\)\\.<`));

			const long = render(flow, { reason: "a".repeat(501) });
			assert.match(buttonFor(long, flow.label), /disabled/);
			assert.match(long, /từ 10 đến 500 ký tự \(hiện có 501\)/);

			for (const bad of ["Đổi cấu hình <b>đậm</b> nhé", "Dòng một\ndòng hai đủ dài", "Đường dẫn C:\\x\\y đủ dài", "..........."]) {
				const out = render(flow, { reason: bad });
				assert.match(buttonFor(out, flow.label), /disabled/, JSON.stringify(bad));
				assert.match(out, /aip-reason-error">Lý do chỉ được dùng chữ cái, chữ số, dấu cách/, JSON.stringify(bad));
			}

			const good = render(flow, { reason: "Đổi cấu hình cho camera cổng chính" });
			assert.doesNotMatch(buttonFor(good, flow.label), /disabled/);
			assert.doesNotMatch(good, /data-testid="aip-reason-error"/);
		});

		it(`${flow.name}: lỗi lý do từ backend được ưu tiên và hiện dưới ô lý do`, () => {
			const out = render(flow, { reason: "Đổi cấu hình cho camera cổng chính", errors: { reason: "Câu lỗi từ backend" } });
			assert.match(out, /aip-reason-error">Câu lỗi từ backend</);
		});
	}

	it("chưa đọc được giới hạn độ dài: chỉ khoá theo ký tự, không báo lỗi độ dài (backend quyết định)", () => {
		const unloaded = { min: 10, max: 500, loaded: false };
		const out = render(FLOWS[0], { reason: "ngắn" }, { reasonLimits: unloaded });
		assert.doesNotMatch(buttonFor(out, FLOWS[0].label), /disabled/);
		assert.doesNotMatch(out, /data-testid="aip-reason-error"/);
	});

	it("mỗi thao tác hiện đúng hộp thoại và lời dẫn theo phiên bản", () => {
		const save = render(FLOWS[0], { reason: "" });
		assert.match(save, /Lưu thành phiên bản mới/);
		assert.match(save, /thay đổi cấu hình dưới đây sẽ được kích hoạt thành phiên bản mới/);
		assert.doesNotMatch(save, /Khôi phục phiên bản/);

		const switchModel = render(FLOWS[1], { reason: "" });
		assert.match(switchModel, /đổi mô hình và các thay đổi dưới đây sẽ được kích hoạt thành phiên bản mới/);

		const rollback = render(FLOWS[2], { reason: "" });
		assert.match(rollback, /Khôi phục phiên bản 6/);
		assert.match(rollback, /Hệ thống sẽ tạo một phiên bản mới từ cấu hình này\./);
		assert.doesNotMatch(rollback, /Lưu thành phiên bản mới/);
	});
});

const RUNTIME = {
	activeVersionNo: 7,
	activatedAt: "2026-12-10T01:00:00.000Z",
	applyTimeoutSeconds: 180,
	cameras: [
		{ cameraId: "c1", cameraCode: "CAM-001", status: "APPLIED", runningProfileVersion: 7, reportedAt: "2026-12-10T01:00:05.000Z", reason: null },
		{ cameraId: "c2", cameraCode: "CAM-002", status: "PENDING", runningProfileVersion: 6, reportedAt: null, reason: null },
		{ cameraId: "c3", cameraCode: "CAM-003", status: "WAITING_CAMERA", runningProfileVersion: null, reportedAt: null, reason: null },
		{ cameraId: "c4", cameraCode: "CAM-004", status: "UNKNOWN_VERSION", runningProfileVersion: null, reportedAt: null, reason: null },
		{ cameraId: "c5", cameraCode: "CAM-005", status: "FAILED", runningProfileVersion: 6, reportedAt: "2026-12-10T01:00:09.000Z", reason: "Model không nạp được" },
	],
};

describe("Khối 2: trạng thái áp dụng", () => {
	it("bảng hiện đủ 5 trạng thái, cột mã camera / version / trạng thái / báo lúc / lỗi", () => {
		const out = html(runtimePanel.AiProfileRuntimePanel, { runtime: RUNTIME, canManage: true, onRepublish() {} });
		for (const title of ["Mã camera", "Phiên bản camera đang dùng", "Trạng thái", "Báo lúc", "Lỗi"]) assert.match(out, new RegExp(`>${title}<`));
		assert.match(out, /data-status="APPLIED"[^>]*>.*?<span class="ui-badge__label">v7</);
		assert.match(out, /Đang chờ v7 \(tối đa 180 s\)/);
		assert.match(out, /Chờ camera trực tuyến/);
		assert.match(out, /Thiết bị biên chưa báo phiên bản/);
		assert.match(out, /Lỗi áp dụng/);
		assert.match(out, /Mô hình không nạp được/);
		assert.match(out, /ui-badge--success/);
		assert.match(out, /ui-badge--warning/);
		assert.match(out, /ui-badge--danger/);
		assert.match(out, /ui-badge--neutral/);
	});

	it("hiển thị giới hạn chờ do backend trả về cho từng version", () => {
		const out = html(runtimePanel.AiProfileRuntimePanel, {
			runtime: { ...RUNTIME, applyTimeoutSeconds: 60 },
		});
		assert.match(out, /data-status="PENDING"[^>]*>.*?Đang chờ v7 \(tối đa 60 s\)/);
	});

	it("nút Gửi lại chỉ ADMIN thấy", () => {
		assert.match(html(runtimePanel.AiProfileRuntimePanel, { runtime: RUNTIME, canManage: true }), />Gửi lại</);
		assert.doesNotMatch(html(runtimePanel.AiProfileRuntimePanel, { runtime: RUNTIME, canManage: false }), />Gửi lại</);
	});

	it("banner x/y camera chưa áp dụng khi có FAILED; không có thì không hiện", () => {
		const banner = html(runtimePanel.AiProfileRuntimeBanner, { runtime: RUNTIME, onJump() {} });
		assert.match(banner, /1\/5 camera chưa áp dụng v7/);
		const none = html(runtimePanel.AiProfileRuntimeBanner, {
			runtime: { ...RUNTIME, cameras: RUNTIME.cameras.filter((c) => c.status !== "FAILED") },
			onJump() {},
		});
		assert.equal(none, "");
	});
});

describe("Khối 3: lịch sử version", () => {
	const PAGE = {
		content: [
			{ versionNo: 8, status: "ACTIVE", createdByName: "Quản trị viên", createdByCode: "AD-001", createdAt: "2026-12-10T01:00:00.000Z", changeReason: "Giảm báo nhầm người lạ", rollbackOfVersionNo: 5 },
			{ versionNo: 7, status: "SUPERSEDED", createdByName: "Quản trị viên", createdByCode: "AD-001", createdAt: "2026-12-09T01:00:00.000Z", changeReason: "Tăng ngưỡng", rollbackOfVersionNo: null },
		],
		number: 0, totalPages: 1, totalElements: 2, size: 10,
	};

	it("ADMIN: badge ACTIVE / Khôi phục từ phiên bản X, nút Rollback chỉ ở version không ACTIVE", () => {
		const out = html(history.AiProfileHistoryPanel, { page: PAGE, role: "ADMIN", onDetail() {}, onRollback() {}, onPageChange() {} });
		assert.match(out, />Phiên bản đã kích hoạt</);
		assert.match(out, />Khôi phục từ phiên bản 5</);
		assert.match(out, /Giảm báo nhầm người lạ/);
		assert.equal((out.match(/>Khôi phục phiên bản này</g) || []).length, 1);
		assert.equal((out.match(/>Chi tiết</g) || []).length, 2);
	});

	it("FACILITY_MANAGER: xem chi tiết được nhưng không có nút Rollback", () => {
		const out = html(history.AiProfileHistoryPanel, { page: PAGE, role: "FACILITY_MANAGER", onDetail() {}, onRollback() {}, onPageChange() {} });
		assert.doesNotMatch(out, />Khôi phục phiên bản này</);
		assert.equal((out.match(/>Chi tiết</g) || []).length, 2);
	});

	it("chi tiết version: bảng khác biệt với version trước; version đầu thì báo không có version trước", () => {
		const detail = {
			version: { versionNo: 8, model: ACTIVE.model, createdByName: "Quản trị viên", createdByCode: "AD-001", createdAt: "2026-12-10T01:00:00.000Z", changeReason: "Giảm báo nhầm" },
			previousVersionNo: 7,
			diff: [
				{ key: "face_match_threshold", label: "Ngưỡng trùng khớp danh tính", oldValue: 0.55, newValue: 0.6 },
				{ key: "animal_detection_confidence", label: "Ngưỡng phát hiện động vật", oldValue: 0.25, newValue: 0.6 },
			],
		};
		const out = html(history.AiProfileVersionDetailModal, { isOpen: true, detail, onClose() {} });
		assert.match(out, /Khác biệt so với v7/);
		assert.match(out, /<td>Ngưỡng trùng khớp danh tính<\/td><td>0\.55<\/td><td class="aip-change-table__new">0\.6<\/td>/);
		assert.match(out, /<td>Ngưỡng phát hiện động vật<\/td><td>0\.25<\/td><td class="aip-change-table__new">0\.6<\/td>/);
		const first = html(history.AiProfileVersionDetailModal, { isOpen: true, detail: { ...detail, previousVersionNo: null, diff: [] }, onClose() {} });
		assert.match(first, /Phiên bản đầu tiên/);
	});
});

it("cập nhật tổng ba thời gian chờ khi nhập, chỉ chặn lưu nếu vượt giới hạn", () => {
	const active = { params: [
		{ key: "identity_grace_seconds", value: 1.5 },
		{ key: "identity_hold_seconds", value: 1 },
		{ key: "access_check_timeout_seconds", value: 1.5 },
		{ key: "alert_target_seconds", value: 5 },
	].map((p) => ({ ...p, groupCode: "A", label: p.key })) };
	const render = (value) => html(params.AiProfileParamsForm, {
		active, edited: { identity_hold_seconds: value }, canManage: true, dirty: true,
	});
	const over = render("2.1");
	assert.match(over, /Tổng ba thời gian chờ: 5,1 giây. Giới hạn của cấu hình: 5 giây./);
	assert.match(over, /role="alert">Tổng thời gian chờ vượt giới hạn/);
	assert.match(buttonFor(over, "Lưu thành phiên bản mới"), /disabled/);
	for (const value of ["2", "1.9"]) {
		assert.doesNotMatch(render(value), /vượt giới hạn|<button[^>]*disabled|alert_target_seconds/);
	}
});

it("tổng đã vượt giới hạn vẫn cho lưu khi chỉ đổi tham số khác hoặc trả ô chờ về giá trị đã lưu", () => {
	const active = { params: [
		{ key: "identity_grace_seconds", value: 2 },
		{ key: "identity_hold_seconds", value: 2 },
		{ key: "access_check_timeout_seconds", value: 1.5 },
		{ key: "alert_target_seconds", value: 5 },
		{ key: "face_match_threshold", value: 0.5 },
	].map((p) => ({ ...p, groupCode: "A", label: p.key })) };
	for (const edited of [
		{ face_match_threshold: "0.55" },
		{ face_match_threshold: "0.55", identity_grace_seconds: "2.00" },
	]) {
		const out = html(params.AiProfileParamsForm, { active, edited, canManage: true, dirty: true });
		assert.match(out, /Tổng ba thời gian chờ: 5,5 giây\. Giới hạn của cấu hình: 5 giây\./);
		assert.match(out, /Lưu thành phiên bản mới/);
		assert.doesNotMatch(out, /vượt giới hạn|<button[^>]*disabled/);
	}
});
