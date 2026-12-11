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
  B: 'Phát hiện người',
};

export const NO_CHANGE_MESSAGE = 'Không có thay đổi';
export const VERSION_CONFLICT_MESSAGE = 'Có người vừa lưu version mới. Tải lại để xem';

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
      label: p.label || p.key,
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
 * kind: 'conflict' (409) | 'password' | 'noChange' | 'validation' | 'noActive' | 'model' | 'generic'.
 * - validation: lỗi theo ô nằm ở err.data.data (apiClient gắn cả body vào err.data): khoá tham số → paramErrors,
 *   'reason' / 'password' → reasonError / passwordError, khoá khác → message chung.
 * - model (AI_MODEL_NOT_USABLE / AI_MODEL_RETIRED, G4 P2+P3): modelError = data.modelId hoặc thông điệp backend.
 * - validation có khoá 'modelId' → modelError; 'classPolicies.<lớp>' → classPolicyErrors[lớp];
 *   'classPolicies[i]' → message chung.
 * - generic (gồm mã khoá do sai mật khẩu nhiều lần nếu backend thêm): hiện thông điệp backend nguyên văn.
 */
export function mapAiProfileError(err, paramKeys = []) {
  const code = err?.code || err?.data?.code || err?.data?.errorCode || null;
  const status = err?.status ?? null;
  const backendMessage = typeof err?.message === 'string' && err.message ? err.message : 'Đã có lỗi xảy ra. Vui lòng thử lại.';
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
    const fields = err?.data?.data && typeof err.data.data === 'object' ? err.data.data : {};
    return { ...base, kind: 'model', modelError: fields.modelId ? String(fields.modelId) : backendMessage };
  }
  if (code === AI_PROFILE_ERROR.VALIDATION_ERROR) {
    const fields = err?.data?.data && typeof err.data.data === 'object' ? err.data.data : {};
    const known = new Set(paramKeys);
    const otherMessages = [];
    const result = { ...base, kind: 'validation' };
    Object.entries(fields).forEach(([key, text]) => {
      if (key === 'reason') result.reasonError = String(text);
      else if (key === 'password') result.passwordError = String(text);
      else if (known.has(key)) result.paramErrors[key] = String(text);
      else if (key === 'modelId') result.modelError = String(text);
      else if (key.startsWith('classPolicies.')) result.classPolicyErrors = { ...result.classPolicyErrors, [key.slice('classPolicies.'.length)]: String(text) };
      else otherMessages.push(String(text));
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
 * @param {{activeVersionNo: number|null, activatedAt: string|null, now?: number}} ctx
 * @returns {{tone: 'success'|'warning'|'neutral'|'danger', label: string, detail: string|null}}
 */
export function runtimeStatusView(cam, ctx = {}) {
  const active = ctx.activeVersionNo;
  switch (cam?.status) {
    case APPLY_STATUS.APPLIED:
      return { tone: 'success', label: `v${cam.runningProfileVersion ?? active}`, detail: null };
    case APPLY_STATUS.PENDING: {
      const since = ctx.activatedAt ? new Date(ctx.activatedAt).getTime() : NaN;
      const now = ctx.now ?? Date.now();
      const seconds = Number.isNaN(since) ? null : Math.max(0, Math.floor((now - since) / 1000));
      return {
        tone: 'warning',
        label: seconds === null ? `Đang chờ v${active}` : `Đang chờ v${active} (${seconds} s)`,
        detail: null,
      };
    }
    case APPLY_STATUS.WAITING_CAMERA:
      return { tone: 'neutral', label: 'Chờ camera trực tuyến', detail: null };
    case APPLY_STATUS.UNKNOWN_VERSION:
      return { tone: 'neutral', label: 'Edge chưa báo version', detail: null };
    case APPLY_STATUS.FAILED:
      return { tone: 'danger', label: 'Lỗi áp dụng', detail: cam.reason || null };
    default:
      return { tone: 'neutral', label: cam?.status || EM_DASH, detail: cam?.reason || null };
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
  if (row?.status === 'ACTIVE') badges.push({ variant: 'success', text: 'ACTIVE' });
  if (row?.rollbackOfVersionNo !== null && row?.rollbackOfVersionNo !== undefined) {
    badges.push({ variant: 'warning', text: `Rollback từ v${row.rollbackOfVersionNo}` });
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
    label: d.label || d.key,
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
