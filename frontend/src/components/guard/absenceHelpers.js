// V154 (A-2): 4 lý do cố định trong code, trùng enum AttendanceAdjustReason ở backend
export const ADJUST_REASONS = [
  { value: 'LATE_EXCUSED', label: 'Đến muộn có lý do chính đáng' },
  { value: 'FORGOT_CHECKIN', label: 'Đã có mặt nhưng quên nhận ca' },
  { value: 'APP_ERROR', label: 'Lỗi ứng dụng / mạng, không nhận ca được' },
  { value: 'OTHER', label: 'Khác' }
];

export const MIN_NOTE_LENGTH = 10;

export const SHIFT_TYPE_LABELS = {
  SHIFT_MORNING: 'Ca Sáng',
  SHIFT_AFTERNOON: 'Ca Chiều',
  SHIFT_NIGHT: 'Ca Đêm'
};

export const pad2 = (n) => String(n).padStart(2, '0');
export const toDateStr = (d) => `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
export const hhmm = (t) => (t || '').substring(0, 5);

export const formatDateVN = (iso) => {
  if (!iso) return '';
  const [y, m, d] = iso.substring(0, 10).split('-');
  return `${d}/${m}/${y}`;
};

export const formatDayMonth = (iso) => formatDateVN(iso).substring(0, 5);

// LocalDateTime của backend ("2026-11-28T22:05:00") là giờ Việt Nam, không kèm múi giờ -> đọc như giờ máy
export const parseLocal = (iso) => (iso ? new Date(iso.length > 19 ? iso.substring(0, 19) : iso) : null);

export const formatDateTimeShort = (iso) => {
  const d = iso ? new Date(iso) : null;
  if (!d || Number.isNaN(d.getTime())) return '';
  return `${pad2(d.getDate())}/${pad2(d.getMonth() + 1)} ${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
};

export const formatDuration = (minutes) => {
  const m = Math.max(0, Math.round(minutes));
  if (m < 60) return `${m} phút`;
  const h = Math.floor(m / 60);
  const r = m % 60;
  return r === 0 ? `${h} giờ` : `${h} giờ ${r} phút`;
};

export const initialsOf = (name) =>
  (name || 'BV')
    .split(' ')
    .filter(Boolean)
    .slice(-2)
    .map((w) => w[0])
    .join('')
    .toUpperCase();

export const shiftLabel = (item) =>
  `${SHIFT_TYPE_LABELS[item.shiftType] || 'Ca trực'} · ${formatDayMonth(item.shiftDate)}`;

export const timeRange = (item) => `${hhmm(item.startTime)} – ${hhmm(item.endTime)}`;

/** Giờ có mặt nhập dạng HH:mm -> LocalDateTime; ca qua đêm: giờ nhỏ hơn giờ bắt đầu thuộc ngày hôm sau. */
export const toArrivalAt = (item, time) => {
  if (!item || !time) return null;
  let date = item.shiftDate;
  if (time < hhmm(item.startTime)) {
    const next = parseLocal(`${item.shiftDate}T00:00:00`);
    next.setDate(next.getDate() + 1);
    date = toDateStr(next);
  }
  return `${date}T${time}:00`;
};

export const blockReasonText = (item) => {
  if (item.blockReason === 'SHIFT_ENDED') {
    return `Ca đã kết thúc lúc ${hhmm(item.endTime)}. Không chuyển sang Đang trực được vì bảo vệ không còn trả ca.`;
  }
  if (item.blockReason === 'ACCOUNT_INACTIVE') {
    return 'Tài khoản bảo vệ đã bị vô hiệu hóa. Mở lại tài khoản trước khi điều chỉnh.';
  }
  return 'Không điều chỉnh được ca này.';
};
