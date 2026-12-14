// AI Profile có version (G4 P1): logic thuần cho tab "AI & Camera" của màn Cấu hình hệ thống.
// Tên field, mã lỗi, trạng thái khớp backend (AiProfileController, AiProfileException, AiProfileApplyStatus).
// Khoảng min / max, nhãn, đơn vị, editable lấy từ GET /api/ai-profile/active, KHÔNG viết cứng ở đây.

export const AI_PROFILE_ERROR = {
  VERSION_CONFLICT: 'AI_PROFILE_VERSION_CONFLICT',
  PASSWORD_INVALID: 'AI_PROFILE_PASSWORD_INVALID',
  NO_CHANGE: 'AI_PROFILE_NO_CHANGE',
  NO_ACTIVE: 'AI_PROFILE_NO_ACTIVE',
  VALIDATION_ERROR: 'VALIDATION_ERROR',
  // G4 P2+P3: model chọn cho version (tạo version / rollback), data = { modelId: câu lỗi }
  MODEL_NOT_USABLE: 'AI_MODEL_NOT_USABLE',
  MODEL_RETIRED: 'AI_MODEL_RETIRED',
};

export const APPLY_STATUS = {
  APPLIED: 'APPLIED',
  PENDING: 'PENDING',
  WAITING_CAMERA: 'WAITING_CAMERA',
  FAILED: 'FAILED',
  // Backend đang thêm: edge chưa báo version (chưa có trong AiProfileApplyStatus của nhánh feat/g4-ai-profile)
  UNKNOWN_VERSION: 'UNKNOWN_VERSION',
};

/** Tiêu đề nhóm tham số theo group_code (A / B) của ai_profile_param_specs. */
export const PARAM_GROUP_TITLES = {
  A: 'Nhận diện danh tính',
  B: 'Phát hiện người và động vật',
};

export const NO_CHANGE_MESSAGE = 'Không có thay đổi';
export const VERSION_CONFLICT_MESSAGE = 'Có người vừa lưu phiên bản mới. Tải lại để xem';

// Các thông báo này từ máy chủ gồm lời báo lỗi và tên mô hình hoặc tên lớp.
const MODEL_DIAGNOSTICS = [
  /^(Model |Version \d+ dùng model )(.+)( đang ở trạng thái (?:[A-Z_]+|không còn)\b.*)$/u,
  /^(Model )(.+)( đã bị xoá(?:, vui lòng chọn model khác)?| không đạt yêu cầu: .*| không có lớp "[\s\S]*")$/u,
  /^(Bản \.onnx sau chuyển đổi trùng model )(.+)( \([0-9a-f-]{36}\)(?:$|.*))/u,
];
const CLASS_IN_DIAGNOSTIC = /^( không có lớp |Lớp |Hành động của lớp |Phải có chính sách cho lớp )("[\s\S]*")(.*)$/u;

// Chỉ dùng cho văn bản hệ thống. Giữ nguyên phần tên được ghép vào thông báo.
export function aiDisplayText(text) {
  if (typeof text !== 'string') return text;
  const model = MODEL_DIAGNOSTICS.map((pattern) => text.match(pattern)).find(Boolean);
  if (model) {
    const [, prefix, name, suffix] = model;
    return translateAiTerms(prefix) + name + aiDisplayText(suffix);
  }
  const policy = text.match(CLASS_IN_DIAGNOSTIC);
  if (policy) {
    const [, prefix, name, suffix] = policy;
    return translateAiTerms(prefix) + name + translateAiTerms(suffix);
  }
  return translateAiTerms(text);
}

function translateAiTerms(text) {
  return text
    .replace(/\bAI Profile\b/gi, 'cấu hình AI')
    .replace(/\bACTIVE\b/g, 'đã kích hoạt')
    .replace(/\bREJECTED\b/g, 'bị từ chối')
    .replace(/\bRollback\b/gi, 'Khôi phục')
    .replace(/\bBackend\b/gi, 'máy chủ')
    .replace(/\bEdge\b(?!-)/g, 'Thiết bị biên')
    .replace(/\bedge\b(?!-)/g, 'thiết bị biên')
    .replace(/\bModel\b/g, 'Mô hình')
    .replace(/\bmodel\b/g, 'mô hình')
    .replace(/\bVersion\b/g, 'Phiên bản')
    .replace(/\bversion\b/g, 'phiên bản')
    .replace(/\bFile\b/g, 'Tệp')
    .replace(/\bfile\b/g, 'tệp');
}

const EM_DASH = '—';

/** Chỉ ADMIN lưu version / rollback / gửi lại; FACILITY_MANAGER chỉ xem. */
export function canManageAiProfile(role) {
  return role === 'ADMIN';
}

/** sha256 rút gọn 8 ký tự đầu (hoặc "—" khi chưa có). */
export function shortSha(sha, length = 8) {
  return typeof sha === 'string' && sha ? sha.slice(0, length) : EM_DASH;
}

/** "Đang chạy v7 · model yolo26n (pt, 9b09cc8b) · kích hoạt bởi ..." dạng các mảnh để component dựng. */
export function describeActiveProfile(active) {
  if (!active) return null;
  const model = active.model;
  const modelText = model && model.name
    ? `${model.name} (${model.format || EM_DASH}, ${shortSha(model.sha256)})`
    : 'chưa rõ';
  const byText = active.createdByName
    ? `${active.createdByName}${active.createdByCode ? ` (${active.createdByCode})` : ''}`
    : EM_DASH;
  return {
    versionNo: active.versionNo,
    modelText,
    byText,
    activatedAt: active.activatedAt || active.createdAt || null,
  };
}

/** Giá trị hiển thị: null / rỗng → "—"; kèm đơn vị nếu có. */
export function formatParamValue(value, unit) {
  if (value === null || value === undefined || value === '') return EM_DASH;
  return unit ? `${value} ${unit}` : String(value);
}

/** Gom tham số theo group_code (A, B...), mỗi nhóm sắp theo displayOrder. */
export function groupParams(params) {
  const buckets = new Map();
  (params || []).forEach((p) => {
    const code = p.groupCode || '';
    if (!buckets.has(code)) buckets.set(code, []);
    buckets.get(code).push(p);
  });
  return Array.from(buckets.entries())
    .sort(([a], [b]) => a.localeCompare(b))
    .map(([code, items]) => ({
      code,
      title: PARAM_GROUP_TITLES[code] || code || 'Khác',
      items: items.slice().sort((x, y) => (x.displayOrder ?? 0) - (y.displayOrder ?? 0)),
    }));
}

/** Giá trị ban đầu của form: { key: chuỗi }. */
export function initialEditValues(params) {
  const map = {};
  (params || []).forEach((p) => {
    map[p.key] = p.value === null || p.value === undefined ? '' : String(p.value);
  });
  return map;
}

function toNumber(raw) {
  if (raw === null || raw === undefined) return NaN;
  const text = String(raw).trim().replace(',', '.');
  if (text === '') return NaN;
  return Number(text);
}

/** Tham số có thay đổi so với version đang chạy không (chỉ tham số sửa được). */
export function isParamModified(spec, rawEdited) {
  if (!spec || spec.editable === false) return false;
  const next = toNumber(rawEdited);
  const current = toNumber(spec.value);
  if (Number.isNaN(next)) return String(rawEdited ?? '').trim() !== String(spec.value ?? '').trim();
  return next !== current;
}

// Mặc định của AiProfileService cho phiên bản cũ thiếu giá trị.
const waitDefaults = {
  identity_grace_seconds: 1.5,
  identity_hold_seconds: 1,
  access_check_timeout_seconds: 1.5,
};
const waits = Object.keys(waitDefaults);
const targetKey = 'alert_target_seconds';
const seconds = new Intl.NumberFormat('vi-VN', { maximumFractionDigits: 12 });

// So sánh các số thập phân mà JSON gửi đi theo cùng thang đo như BigDecimal.
function exceedsTimingLimit(values, limit) {
  const decimals = [...values, limit].map((value) => {
    const [mantissa, exponent = '0'] = value.toString().split('e');
    const [whole, fraction = ''] = mantissa.split('.');
    return { coefficient: BigInt(whole + fraction), scale: fraction.length - Number(exponent) };
  });
  const scale = Math.max(...decimals.map((part) => part.scale));
  const integers = decimals.map((part) => part.coefficient * 10n ** BigInt(scale - part.scale));
  const target = integers.pop();
  return integers.reduce((sum, value) => sum + value, 0n) > target;
}

export function timingBudget(params, edited = {}) {
  if (!params?.length) return null;
  const specs = new Map(params.map((spec) => [spec.key, spec]));
  const touched = (key) => Object.hasOwn(edited, key) && isParamModified(specs.get(key), edited[key]);
  const effectiveValue = (key, fallback) => {
    if (touched(key)) return toNumber(edited[key]);
    const saved = toNumber(specs.get(key)?.value);
    return Number.isFinite(saved) ? saved : fallback;
  };
  const limit = effectiveValue(targetKey, 4);
  const values = waits.map((key) => effectiveValue(key, waitDefaults[key]));
  if (![...values, limit].every(Number.isFinite)) return null;
  const total = values.reduce((sum, value) => sum + value, 0);
  const blocksSave = [...waits, targetKey].some(touched) && exceedsTimingLimit(values, limit);
  return { sum: seconds.format(total), limit: seconds.format(limit), blocksSave };
}

/** Kiểm nhanh phía client theo min / max của API. Backend vẫn kiểm lại và là nguồn quyết định. */
export function validateParamInputs(params, edited) {
  const errors = {};
  (params || []).forEach((p) => {
    if (p.editable === false || !isParamModified(p, edited[p.key])) return;
    const n = toNumber(edited[p.key]);
    if (Number.isNaN(n) || !Number.isFinite(n)) {
      errors[p.key] = 'Vui lòng nhập số hợp lệ';
      return;
    }
    if (p.dataType === 'INTEGER' && !Number.isInteger(n)) {
      errors[p.key] = 'Giá trị phải là số nguyên';
      return;
    }
    const hasMin = p.minValue !== null && p.minValue !== undefined;
    const hasMax = p.maxValue !== null && p.maxValue !== undefined;
    if ((hasMin && n < Number(p.minValue)) || (hasMax && n > Number(p.maxValue))) {
      const range = hasMin && hasMax ? `từ ${p.minValue} đến ${p.maxValue}` : hasMin ? `tối thiểu ${p.minValue}` : `tối đa ${p.maxValue}`;
      errors[p.key] = `Giá trị phải ${range}${p.unit ? ` ${p.unit}` : ''}`;
    }
  });
  return errors;
}

/** Các dòng của bảng xác nhận: Tham số | Hiện tại | Mới. */
export function buildChangeRows(params, edited) {
  return (params || [])
    .filter((p) => isParamModified(p, edited[p.key]))
    .map((p) => ({
      key: p.key,
      label: aiDisplayText(p.label || p.key),
      unit: p.unit || null,
      current: formatParamValue(p.value, p.unit),
      next: formatParamValue(toNumber(edited[p.key]), p.unit),
    }));
}

/**
 * Body POST /versions: chỉ các tham số đổi (khoá không gửi giữ giá trị của version ACTIVE).
 * G4 P2+P3: đổi model thì gửi thêm modelId và classPolicies [{class_name, action}] (tên field của
 * AiProfileCreateVersionRequest); không đổi model thì không gửi hai khoá này (backend chép của version ACTIVE).
 */
export function buildCreatePayload({ baseVersionNo, params, edited, reason, password, modelId = null, classPolicies = null }) {
  const changed = {};
  (params || []).forEach((p) => {
    if (isParamModified(p, edited[p.key])) changed[p.key] = toNumber(edited[p.key]);
  });
  const body = { baseVersionNo, params: changed, password, reason };
  if (modelId) body.modelId = modelId;
  if (Array.isArray(classPolicies)) body.classPolicies = classPolicies;
  return body;
}

/**
 * Quy lỗi API AI Profile về một dạng để giao diện hiển thị đúng chỗ.
 * kind: 'conflict' (409) | 'password' | 'noChange' | 'validation' | 'timingBudget' | 'noActive' | 'model' | 'generic'.
 * - validation: lỗi theo ô nằm ở err.data.data (apiClient gắn cả body vào err.data): khoá tham số → paramErrors,
 *   'reason' / 'password' → reasonError / passwordError, khoá khác → message chung.
 * - model (AI_MODEL_NOT_USABLE / AI_MODEL_RETIRED, G4 P2+P3): modelError = data.modelId hoặc thông điệp backend.
 * - validation có khoá 'modelId' → modelError; 'classPolicies.<lớp>' → classPolicyErrors[lớp];
 *   'classPolicies[i]' → message chung.
 * - generic (gồm mã khoá do sai mật khẩu nhiều lần nếu backend thêm): hiện thông điệp backend nguyên văn.
 */
export function mapAiProfileError(err, paramKeys = [], { params = [], edited = {} } = {}) {
  const code = err?.code || err?.data?.code || err?.data?.errorCode || null;
  const status = err?.status ?? null;
  const fields = err?.data?.data && typeof err.data.data === 'object' ? err.data.data : {};
  const hasClassPolicyErrors = Object.keys(fields).some((key) => key.startsWith('classPolicies.') || key.startsWith('classPolicies['));
  const backendMessage = hasClassPolicyErrors
    ? 'Chính sách theo lớp không hợp lệ.'
    : aiDisplayText(err?.message) || 'Đã có lỗi xảy ra. Vui lòng thử lại.';
  const base = {
    code, status, message: backendMessage, paramErrors: {}, reasonError: null, passwordError: null,
    modelError: null, classPolicyErrors: {},
  };

  if (code === AI_PROFILE_ERROR.VERSION_CONFLICT || (status === 409 && !code)) {
    return { ...base, kind: 'conflict', message: VERSION_CONFLICT_MESSAGE };
  }
  if (code === AI_PROFILE_ERROR.PASSWORD_INVALID) {
    return { ...base, kind: 'password', passwordError: backendMessage };
  }
  if (code === AI_PROFILE_ERROR.NO_CHANGE) {
    return { ...base, kind: 'noChange', message: NO_CHANGE_MESSAGE };
  }
  if (code === AI_PROFILE_ERROR.NO_ACTIVE) {
    return { ...base, kind: 'noActive' };
  }
  if (code === AI_PROFILE_ERROR.MODEL_NOT_USABLE || code === AI_PROFILE_ERROR.MODEL_RETIRED) {
    return { ...base, kind: 'model', modelError: fields.modelId ? aiDisplayText(String(fields.modelId)) : backendMessage };
  }
  if (code === AI_PROFILE_ERROR.VALIDATION_ERROR) {
    // AiProfileService.validateTimingBudget gắn cùng một lỗi vào cả ba thời gian chờ.
    const shared = fields[waits[0]];
    if (shared && waits.every((key) => fields[key] === shared)) {
      const budget = timingBudget(params, edited);
      const message = budget
        ? `Tổng của Thời gian chờ xác định danh tính, Thời gian giữ thêm và Thời gian chờ kiểm tra quyền không được vượt quá ${budget.limit} giây (hiện là ${budget.sum} giây).`
        : 'Tổng thời gian chờ vượt giới hạn của phiên bản đang chạy. Vui lòng giảm thời gian chờ rồi lưu lại.';
      return { ...base, kind: 'timingBudget', message };
    }
    const known = new Set(paramKeys);
    const otherMessages = [];
    const result = { ...base, kind: 'validation' };
    Object.entries(fields).forEach(([key, text]) => {
      if (key === 'reason') result.reasonError = aiDisplayText(String(text));
      else if (key === 'password') result.passwordError = aiDisplayText(String(text));
      else if (known.has(key)) result.paramErrors[key] = aiDisplayText(String(text));
      else if (key === 'modelId') result.modelError = aiDisplayText(String(text));
      else if (key.startsWith('classPolicies.')) result.classPolicyErrors = { ...result.classPolicyErrors, [key.slice('classPolicies.'.length)]: aiDisplayText(String(text)) };
      else otherMessages.push(aiDisplayText(String(text)));
    });
    const located = result.reasonError || result.passwordError || result.modelError
      || Object.keys(result.paramErrors).length > 0 || Object.keys(result.classPolicyErrors).length > 0;
    if (otherMessages.length > 0) result.message = otherMessages.join('. ');
    else if (located) result.message = '';
    return result;
  }
  return { ...base, kind: 'generic' };
}

/**
 * Hiển thị một dòng của bảng trạng thái áp dụng.
 * @param {Object} cam CameraAiRuntimeStatusResponse
 * @param {{activeVersionNo: number|null, applyTimeoutSeconds?: number}} ctx
 * @returns {{tone: 'success'|'warning'|'neutral'|'danger', label: string, detail: string|null}}
 */
export function runtimeStatusView(cam, ctx = {}) {
  const active = ctx.activeVersionNo;
  switch (cam?.status) {
    case APPLY_STATUS.APPLIED:
      return { tone: 'success', label: `v${cam.runningProfileVersion ?? active}`, detail: null };
    case APPLY_STATUS.PENDING: {
      const seconds = ctx.applyTimeoutSeconds;
      return {
        tone: 'warning',
        label: !Number.isFinite(seconds) ? `Đang chờ v${active}` : `Đang chờ v${active} (tối đa ${seconds} s)`,
        detail: null,
      };
    }
    case APPLY_STATUS.WAITING_CAMERA:
      return { tone: 'neutral', label: 'Chờ camera trực tuyến', detail: null };
    case APPLY_STATUS.UNKNOWN_VERSION:
      return { tone: 'neutral', label: 'Thiết bị biên chưa báo phiên bản', detail: null };
    case APPLY_STATUS.FAILED:
      return { tone: 'danger', label: 'Lỗi áp dụng', detail: aiDisplayText(cam.reason) || null };
    default:
      return { tone: 'neutral', label: aiDisplayText(cam?.status) || EM_DASH, detail: aiDisplayText(cam?.reason) || null };
  }
}

/** Banner đầu tab: có ≥ 1 camera FAILED → "x/y camera chưa áp dụng v{N}", ngược lại null. */
export function runtimeBanner(runtime) {
  const cameras = runtime?.cameras || [];
  const failed = cameras.filter((c) => c.status === APPLY_STATUS.FAILED).length;
  if (failed === 0) return null;
  return {
    failed,
    total: cameras.length,
    text: `${failed}/${cameras.length} camera chưa áp dụng v${runtime.activeVersionNo}`,
  };
}

/** Badge của một dòng lịch sử: ACTIVE và "Rollback từ vX". */
export function versionBadges(row) {
  const badges = [];
  if (row?.status === 'ACTIVE') badges.push({ variant: 'success', text: 'Phiên bản đã kích hoạt' });
  if (row?.rollbackOfVersionNo !== null && row?.rollbackOfVersionNo !== undefined) {
    badges.push({ variant: 'warning', text: `Khôi phục từ phiên bản ${row.rollbackOfVersionNo}` });
  }
  return badges;
}

/** Rollback chỉ có ở version không ACTIVE và chỉ ADMIN. */
export function canRollback(row, role) {
  return canManageAiProfile(role) && row?.status !== 'ACTIVE';
}

/** Dòng diff của chi tiết version: giá trị null = "—". */
export function diffRowsView(diff) {
  return (diff || []).map((d) => ({
    key: d.key,
    label: aiDisplayText(d.label || d.key),
    oldText: formatParamValue(d.oldValue),
    newText: formatParamValue(d.newValue),
  }));
}

/** Dòng "AI profile" ở chi tiết sự cố: sự cố cũ / edge chưa gửi version (null) → "Không rõ", không có liên kết. */
export function describeIncidentAiProfile(version) {
  if (version === null || version === undefined || Number.isNaN(Number(version))) {
    return { text: 'Không rõ', versionNo: null };
  }
  return { text: `v${version}`, versionNo: Number(version) };
}

/** Đường dẫn mở lịch sử version trong màn Cấu hình hệ thống (tab AI & Camera). */
export function aiProfileVersionPath(versionNo) {
  return `/admin/system-configurations?tab=ai-models&aiProfileVersion=${encodeURIComponent(versionNo)}`;
}
