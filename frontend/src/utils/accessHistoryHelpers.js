import { ShieldCheck, ShieldAlert, Clock, UserX, AlertTriangle } from "lucide-react";

/**
 * 5 nhóm kết quả nhật ký ra vào (enum AccessResult của backend) — nhãn NGẮN (badge / bộ lọc) + icon dùng chung cho
 * các trang lịch sử ra vào và tra cứu sự cố. Nhãn đầy đủ: AccessResult.description.
 */
export const ACCESS_RESULT_META = {
	// 5 Tag Chuẩn hóa toàn hệ thống
	AUTHORIZED_PERSON: { label: "Hợp lệ", icon: ShieldCheck, badge: "success" },
	UNAUTHORIZED_PERSON: { label: "Không có quyền", icon: ShieldAlert, badge: "danger" },
	UNKNOWN_PERSON: { label: "Người lạ", icon: UserX, badge: "neutral" },
	PERSON_INTRUSION: { label: "Đột nhập ngoài giờ", icon: AlertTriangle, badge: "danger" },
	SUSPICIOUS_MOVING_OBJECT: { label: "Vật thể bất thường", icon: AlertTriangle, badge: "warning" },
	ANIMAL_INTRUSION: { label: "Động vật xâm nhập", icon: AlertTriangle, badge: "warning" },
	FACE_SPOOF: { label: "Giả mạo khuôn mặt", icon: ShieldAlert, badge: "danger" },
	TAILGATING: { label: "Trà trộn", icon: ShieldAlert, badge: "warning" },

	// Legacy mappings for backwards compatibility: nhãn của mã mới tương ứng
	AUTHORIZED_ACCESS: { label: "Hợp lệ", icon: ShieldCheck, badge: "success" },
	UNAUTHORIZED_ACCESS: { label: "Không có quyền", icon: ShieldAlert, badge: "danger" },
	// Sai khung giờ gộp vào UNAUTHORIZED_PERSON từ 03/11; giữ để hiển thị dòng chưa migrate
	ACCESS_OUT_OF_TIME: { label: "Không có quyền", icon: Clock, badge: "warning" },
	INTRUSION: { label: "Đột nhập ngoài giờ", icon: AlertTriangle, badge: "danger" },
};

/**
 * Rút gọn lý do từ chối / cảnh báo thành cụm từ tối giản (Minimal Reason).
 * Lý do không khớp nhãn nào được giữ nguyên văn (đã bỏ tiền tố kỹ thuật), không còn quy về "Không có quyền" vì
 * như vậy làm người lạ bị mất dấu hiện thành "Không có quyền". Chỉ khi không có lý do nào mới dùng "Không có quyền".
 */
export function minimizeReason(reason) {
	if (!reason) return "Không có quyền";
	const r = String(reason).toLowerCase();

	if (r.includes("mất dấu trước khi xác thực")) return "Mất dấu trước khi xác thực";

	if (r.includes("cấp độ") || r.includes("level")) return "Cấp độ không đủ";
	if (r.includes("chưa tới") && (r.includes("đơn") || r.includes("giờ") || r.includes("khung"))) return "Chưa tới giờ duyệt";
	if (r.includes("hết hạn") && (r.includes("đơn") || r.includes("lượt") || r.includes("sử dụng"))) return "Hết hạn đơn duyệt";
	if (r.includes("phân công") && (r.includes("chưa tới") || r.includes("chưa đến"))) return "Chưa tới ngày trực";
	if (r.includes("phân công") && r.includes("hết hạn")) return "Hết hạn phân công";
	if (r.includes("vô hiệu") || r.includes("khoá") || r.includes("khóa")) return "Tài khoản bị khóa";
	if (r.includes("ngừng hoạt động") || r.includes("tạm dừng") || r.includes("tạm đóng")) return "Khu vực tạm đóng";
	if (r.includes("ngoài giờ") || r.includes("đột nhập") || r.includes("after_hours")) return "Ngoài giờ hoạt động";
	if (r.includes("khách")) return "Ngoài giờ tiếp khách";
	if (r.includes("không tồn tại") || r.includes("chưa đăng ký")) return "Chưa đăng ký";

	const original = stripRoiEntryPrefix(String(reason)).replace(/[.\s]+$/, "");
	if (!original || /^không có quyền/i.test(original)) return "Không có quyền";
	return original;
}

/**
 * Lý do "Không có quyền" của sự cố UNAUTHORIZED_PERSON chỉ lặp lại nhãn loại sự cố nên không cần hiện thêm.
 * Lý do khác (cấp độ, hết hạn, ngoài giờ...) vẫn được hiển thị.
 */
export function isReasonRedundantWithType(eventType, reason) {
	return (
		String(eventType || "").toUpperCase() === "UNAUTHORIZED_PERSON" &&
		/^không có quyền[.\s]*$/i.test(String(reason || "").trim())
	);
}

const TAILGATING_AI_NOTE_RE =
	/^(?:\[(?:TAILGATING|TAILGATING_SUSPECTED)\]\s*)?(?:Tình huống:\s*)?(?:(?:người|đối tượng)\s+)?(?:nấp kín sau lưng người có quyền|tách ra từ sau(?:\s+lưng)? người có quyền|(?:đi\s+)?bám sát phía sau người có quyền)(?:\s+rồi mất dấu)?(?:\s*\((?:SWALLOWED|PEEL_OFF|TRAILING)\))?[.\s]*$/i;

const TAILGATING_FALLBACK_NOTE_RE =
	/^(?:\[(?:TAILGATING|TAILGATING_SUSPECTED)\]\s*)?phát hiện người trà trộn sau người có quyền(?:\s+tại\s+[^.\n]+)?[.\s]*$/i;

const ANIMAL_INTRUSION_AI_NOTE_RE =
	/^(?:\[ANIMAL_INTRUSION\]\s*)?phát hiện động vật xâm nhập(?:\s+khu vực|\s+vào\s+[^.\n]+)?[.\s]*$/i;

const isTailgatingEventType = (eventType) => {
	const ev = String(eventType || "").toUpperCase();
	return ev === "TAILGATING" || ev === "TAILGATING_SUSPECTED";
};

/**
 * Nhận diện câu mô tả trigger tự động của AI / fallback backend cho sự cố TAILGATING
 * để chỉ ẩn phần mô tả này trên UI mà không ảnh hưởng ghi chú bảo vệ hay dòng "Tự đóng:".
 */
export function isTailgatingAiNote(eventType, text) {
	if (!isTailgatingEventType(eventType)) return false;
	const trimmed = String(text || "").trim();
	if (!trimmed) return false;
	return TAILGATING_AI_NOTE_RE.test(trimmed) || TAILGATING_FALLBACK_NOTE_RE.test(trimmed);
}

/**
 * Nhận diện câu mô tả tự động bị lặp với nhãn loại sự cố ANIMAL_INTRUSION ở Tra cứu sự cố.
 */
export function isAnimalIntrusionRedundantNote(eventType, text) {
	if (String(eventType || "").toUpperCase() !== "ANIMAL_INTRUSION") return false;
	const trimmed = String(text || "").trim();
	if (!trimmed) return false;
	return ANIMAL_INTRUSION_AI_NOTE_RE.test(trimmed);
}

/**
 * Lọc các dòng ghi chú phụ cần ẩn khi hiển thị trên UI mà vẫn giữ nguyên dữ liệu gốc.
 */
export function filterIncidentExtraLines(eventType, lines, { hideAnimalRedundant = false } = {}) {
	if (!Array.isArray(lines) || lines.length === 0) return [];
	return lines.filter((line) => {
		if (isTailgatingAiNote(eventType, line)) return false;
		if (hideAnimalRedundant && isAnimalIntrusionRedundantNote(eventType, line)) return false;
		return true;
	});
}

/**
 * Mã giữ chỗ backend ghi vào userCode khi lượt ra vào không gắn được với tài khoản nào.
 * Đây không phải mã người dùng nên hiển thị bằng nhãn, không hiển thị như mã.
 */
export const PLACEHOLDER_USER_CODE_LABELS = {
	UNKNOWN: "Người lạ",
};

/** Nhãn của mã giữ chỗ (UNKNOWN, VIOLATION), null nếu là mã người dùng thật. */
export function placeholderUserCodeLabel(userCode) {
	if (typeof userCode !== "string") return null;
	return PLACEHOLDER_USER_CODE_LABELS[userCode.trim().toUpperCase()] || null;
}

/** Loại sự cố / kết quả ra vào không gắn với người: động vật, vật thể bất thường. */
const NON_PERSON_DETECTION_CODES = new Set(["ANIMAL_INTRUSION", "SUSPICIOUS_MOVING_OBJECT"]);

/**
 * Mã (eventType của sự cố hoặc accessResult của nhật ký ra vào) là động vật / vật thể, không phải người.
 * Dòng này không có người nên ô "Người" hiện "—", không hiện "Người lạ".
 */
export function isNonPersonDetection(code) {
	if (typeof code !== "string") return false;
	return NON_PERSON_DETECTION_CODES.has(code.trim().toUpperCase());
}

const ROI_PREFIX_RE = /\[VÀO ROI:[^\]]*\]\s*/gi;

/**
 * Loại bỏ các nhãn tiền tố kỹ thuật dư thừa ([VÀO ROI: ...]) khỏi chuỗi lý do hiển thị.
 */
export function stripRoiEntryPrefix(reason) {
	if (typeof reason !== "string") return "";
	return reason.replace(ROI_PREFIX_RE, "").trim();
}

const INCIDENT_NOTE_LABEL_RE = /(?:^|[\n,])\s*(Tên|Người|Lý do|Vị trí)\s*:\s*/gi;
const INCIDENT_INLINE_MARKER_RE = /\s+(?=(?:Tên|Người|Lý do|Vị trí)\s*:)/gi;

/**
 * Tách chuỗi resolutionNotes (log AI có nhãn Tên / Người / Lý do / Vị trí và/hoặc ghi chú bảo vệ)
 * thành các phần có cấu trúc để tránh lặp tên/vị trí vốn đã có ở cột bảng.
 */
export function parseIncidentNotes(rawNotes) {
	if (typeof rawNotes !== "string" || !rawNotes.trim()) {
		return { subject: null, reason: null, location: null, extraLines: [], raw: "" };
	}
	const raw = stripRoiEntryPrefix(rawNotes.trim());
	const lines = raw.split(/\r?\n/).map((line) => line.trim()).filter(Boolean);

	let subject = null;
	let reason = null;
	let location = null;
	const extraLines = [];

	for (const line of lines) {
		const cleanedLine = line.replace(/^\[[A-Z0-9_]+\]\s*/, "").trim();
		if (!cleanedLine) continue;

		const expanded = cleanedLine.replace(INCIDENT_INLINE_MARKER_RE, "\n");
		const segments = expanded.split("\n").map((s) => s.trim()).filter(Boolean);
		let matchedTagInLine = false;

		for (const seg of segments) {
			INCIDENT_NOTE_LABEL_RE.lastIndex = 0;
			const match = INCIDENT_NOTE_LABEL_RE.exec(seg);
			if (!match) {
				if (matchedTagInLine) continue;
				extraLines.push(seg);
				continue;
			}
			matchedTagInLine = true;
			const key = match[1].toLowerCase();
			const value = seg.slice(match[0].length).replace(/,\s*$/, "").trim();
			if (!value) continue;
			if (key === "tên" || key === "người") {
				subject = subject || value;
			} else if (key === "lý do") {
				reason = reason || value;
			} else if (key === "vị trí") {
				location = location || value;
			}
		}
	}

	return { subject, reason, location, extraLines, raw };
}

/** 5 kết quả chuẩn dùng cho bộ lọc */
export const CANONICAL_ACCESS_RESULTS = [
	"AUTHORIZED_PERSON",
	"UNAUTHORIZED_PERSON",
	"UNKNOWN_PERSON",
	"PERSON_INTRUSION",
	"SUSPICIOUS_MOVING_OBJECT",
	"ANIMAL_INTRUSION",
	"FACE_SPOOF",
	"TAILGATING",
];

/** Lựa chọn cho ô lọc kết quả ("" = tất cả). */
export const ACCESS_RESULT_OPTIONS = [
	{ value: "", label: "Tất cả kết quả" },
	...CANONICAL_ACCESS_RESULTS.map((key) => ({
		value: key,
		label: ACCESS_RESULT_META[key]?.label || key,
	})),
];

const pad = (n) => String(n).padStart(2, "0");

/** Date → "yyyy-MM-dd" theo giờ máy (giá trị cho input type="date"). */
export function toDateInputValue(date) {
	return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}`;
}

/** Khoảng mặc định: 7 ngày gần nhất (6 ngày trước → hôm nay), khớp mặc định của backend. */
export function defaultDateRange() {
	const to = new Date();
	const from = new Date();
	from.setDate(from.getDate() - 6);
	return { from: toDateInputValue(from), to: toDateInputValue(to) };
}

/**
 * Ngày lọc là ngày theo giờ Việt Nam (UTC+7), giống AuditLogPage: from = đầu ngày, to = cuối ngày.
 * Trả về {} cho ô bỏ trống để backend dùng mặc định.
 */
export function toRangeParams(fromDate, toDate) {
	const params = {};
	if (fromDate) params.from = `${fromDate}T00:00:00+07:00`;
	if (toDate) params.to = `${toDate}T23:59:59+07:00`;
	return params;
}

/** Chuỗi lỗi khi "Từ ngày" sau "Đến ngày" (so sánh chuỗi yyyy-MM-dd), null nếu hợp lệ. */
export function dateRangeError(fromDate, toDate) {
	if (fromDate && toDate && fromDate > toDate) {
		return "Từ ngày phải trước hoặc bằng Đến ngày";
	}
	return null;
}
