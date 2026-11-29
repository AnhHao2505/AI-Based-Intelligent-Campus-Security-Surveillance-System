import React, { useCallback, useEffect, useMemo, useState } from 'react';
import {
  ArrowRight,
  CheckCircle2,
  Clock,
  History,
  Info,
  Lock,
  RefreshCw,
  Search,
  UserCheck,
  UserX,
  X
} from 'lucide-react';
import { guardScheduleApi } from '../../api/guardScheduleApi';
import { ErrorState, Select } from '../ui';

// V154 (A-2): 4 lý do cố định trong code, trùng enum AttendanceAdjustReason ở backend
const ADJUST_REASONS = [
  { value: 'LATE_EXCUSED', label: 'Đến muộn có lý do chính đáng' },
  { value: 'FORGOT_CHECKIN', label: 'Đã có mặt nhưng quên nhận ca' },
  { value: 'APP_ERROR', label: 'Lỗi ứng dụng / mạng, không nhận ca được' },
  { value: 'OTHER', label: 'Khác' }
];
const MIN_NOTE_LENGTH = 10;
const SHIFT_TYPE_LABELS = {
  SHIFT_MORNING: 'Ca Sáng',
  SHIFT_AFTERNOON: 'Ca Chiều',
  SHIFT_NIGHT: 'Ca Đêm'
};

const pad2 = (n) => String(n).padStart(2, '0');
const toDateStr = (d) => `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
const hhmm = (t) => (t || '').substring(0, 5);
const formatDateVN = (iso) => {
  if (!iso) return '';
  const [y, m, d] = iso.substring(0, 10).split('-');
  return `${d}/${m}/${y}`;
};
const formatDayMonth = (iso) => formatDateVN(iso).substring(0, 5);
// LocalDateTime của backend ("2026-11-28T22:05:00") là giờ Việt Nam, không kèm múi giờ -> đọc như giờ máy
const parseLocal = (iso) => (iso ? new Date(iso.length > 19 ? iso.substring(0, 19) : iso) : null);
const formatDateTimeShort = (iso) => {
  const d = iso ? new Date(iso) : null;
  if (!d || Number.isNaN(d.getTime())) return '';
  return `${pad2(d.getDate())}/${pad2(d.getMonth() + 1)} ${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
};
const formatDuration = (minutes) => {
  const m = Math.max(0, Math.round(minutes));
  if (m < 60) return `${m} phút`;
  const h = Math.floor(m / 60);
  const r = m % 60;
  return r === 0 ? `${h} giờ` : `${h} giờ ${r} phút`;
};
const initialsOf = (name) =>
  (name || 'BV')
    .split(' ')
    .filter(Boolean)
    .slice(-2)
    .map((w) => w[0])
    .join('')
    .toUpperCase();
const shiftLabel = (item) =>
  `${SHIFT_TYPE_LABELS[item.shiftType] || 'Ca trực'} · ${formatDayMonth(item.shiftDate)}`;
const timeRange = (item) => `${hhmm(item.startTime)} – ${hhmm(item.endTime)}`;

/** Giờ có mặt nhập dạng HH:mm -> LocalDateTime; ca qua đêm: giờ nhỏ hơn giờ bắt đầu thuộc ngày hôm sau. */
const toArrivalAt = (item, time) => {
  if (!item || !time) return null;
  let date = item.shiftDate;
  if (time < hhmm(item.startTime)) {
    const next = parseLocal(`${item.shiftDate}T00:00:00`);
    next.setDate(next.getDate() + 1);
    date = toDateStr(next);
  }
  return `${date}T${time}:00`;
};

const blockReasonText = (item) => {
  if (item.blockReason === 'SHIFT_ENDED') {
    return `Ca đã kết thúc lúc ${hhmm(item.endTime)}. Không chuyển sang Đang trực được vì bảo vệ không còn trả ca.`;
  }
  if (item.blockReason === 'ACCOUNT_INACTIVE') {
    return 'Tài khoản bảo vệ đã bị vô hiệu hóa. Mở lại tài khoản trước khi điều chỉnh.';
  }
  return 'Không điều chỉnh được ca này.';
};

/**
 * Tab "Xử Lý Vắng Mặt" (V154, L4): FM xem ca bị ghi VẮNG MẶT của một ngày và chuyển sang ĐANG TRỰC khi đã xác minh
 * bảo vệ có mặt. Luật kiểm ở backend (POST /api/guard-shifts/{id}/confirm-presence); màn này chỉ kiểm sơ bộ để khoá nút.
 */
export default function AbsenceAdjustmentTab({ teams = [], buildings = [], onChanged }) {
  const [date, setDate] = useState(() => toDateStr(new Date()));
  const [teamId, setTeamId] = useState('');
  const [buildingId, setBuildingId] = useState('');
  const [keyword, setKeyword] = useState('');
  const [view, setView] = useState('PENDING');
  const [absences, setAbsences] = useState([]);
  const [history, setHistory] = useState([]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState(null);
  const [toast, setToast] = useState('');
  const [dialog, setDialog] = useState(null);
  const [now, setNow] = useState(() => new Date());

  useEffect(() => {
    const timer = setInterval(() => setNow(new Date()), 30000);
    return () => clearInterval(timer);
  }, []);

  const load = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      const [absRes, histRes] = await Promise.all([
        guardScheduleApi.getAbsences({ date, teamId, buildingId }),
        guardScheduleApi.getAttendanceAdjustments({ from: date, to: date, teamId })
      ]);
      setAbsences(Array.isArray(absRes) ? absRes : []);
      setHistory(Array.isArray(histRes) ? histRes : []);
    } catch (e) {
      setError(e.message || 'Không tải được danh sách ca vắng mặt.');
    } finally {
      setLoading(false);
    }
  }, [date, teamId, buildingId]);

  useEffect(() => {
    load();
  }, [load]);

  const matchesKeyword = useCallback(
    (item) => {
      const k = keyword.trim().toLowerCase();
      if (!k) return true;
      return (item.guardName || '').toLowerCase().includes(k) || (item.guardCode || '').toLowerCase().includes(k);
    },
    [keyword]
  );

  const visibleAbsences = useMemo(() => absences.filter(matchesKeyword), [absences, matchesKeyword]);
  const visibleHistory = useMemo(
    () => history.filter((h) => (!buildingId || h.buildingId === buildingId) && matchesKeyword(h)),
    [history, buildingId, matchesKeyword]
  );

  // N của khung nhận ca suy ra từ "Ghi vắng lúc" = giờ bắt đầu + N; chưa có ca vắng thì không ghi số phút
  const checkInWindowMinutes = useMemo(() => {
    const first = absences.find((a) => a.markedAbsentAt && a.shiftDate && a.startTime);
    if (!first) return null;
    const start = parseLocal(`${first.shiftDate}T${first.startTime}`);
    const marked = parseLocal(first.markedAbsentAt);
    return start && marked ? Math.round((marked - start) / 60000) : null;
  }, [absences]);

  const teamOptions = useMemo(
    () => [{ value: '', label: 'Tất cả đội' }, ...teams.map((t) => ({ value: t.id, label: t.teamName || t.name }))],
    [teams]
  );
  const buildingOptions = useMemo(
    () => [{ value: '', label: 'Tất cả tòa' }, ...buildings.map((b) => ({ value: b.id, label: b.name }))],
    [buildings]
  );

  const openDialog = (item) => {
    const current = new Date();
    setNow(current);
    setDialog({
      item,
      arrival: `${pad2(current.getHours())}:${pad2(current.getMinutes())}`,
      reason: '',
      note: '',
      verified: false,
      submitting: false,
      error: null
    });
  };

  const closeDialog = () => {
    if (dialog?.submitting) return;
    setDialog(null);
  };

  const dialogState = useMemo(() => {
    if (!dialog) return null;
    const { item } = dialog;
    const arrivalAt = toArrivalAt(item, dialog.arrival);
    const arrivalDate = parseLocal(arrivalAt);
    const startDate = parseLocal(`${item.shiftDate}T${item.startTime}`);
    const timeOk = Boolean(arrivalDate && startDate && arrivalDate >= startDate && arrivalDate <= now);
    const lateMinutes = timeOk ? (arrivalDate - startDate) / 60000 : 0;
    const noteLength = dialog.note.trim().length;
    const canSubmit = timeOk && dialog.reason !== '' && noteLength >= MIN_NOTE_LENGTH && dialog.verified && !dialog.submitting;
    return { arrivalAt, timeOk, lateMinutes, noteLength, canSubmit };
  }, [dialog, now]);

  const handleConfirm = async (e) => {
    e.preventDefault();
    if (!dialog || !dialogState?.canSubmit) return;
    const { item } = dialog;
    setDialog((prev) => ({ ...prev, submitting: true, error: null }));
    try {
      await guardScheduleApi.confirmPresence(item.shiftId, {
        arrivalAt: dialogState.arrivalAt,
        reason: dialog.reason,
        note: dialog.note.trim(),
        verified: true
      });
      setDialog(null);
      setToast(
        `Đã chuyển ca của ${item.guardName} sang Đang trực (nhận ca ${dialog.arrival}). Bảo vệ bắt đầu nhận cảnh báo sự cố.`
      );
      await load();
      if (onChanged) onChanged();
    } catch (err) {
      setDialog((prev) => (prev ? { ...prev, submitting: false, error: err.message || 'Không xác nhận được.' } : prev));
    }
  };

  const nowLabel = `${pad2(now.getHours())}:${pad2(now.getMinutes())}`;

  return (
    <div className="space-y-4">
      {/* Luật */}
      <div className="flex gap-3 items-start rounded-xl border border-blue-200 bg-blue-50 px-4 py-3 text-sm text-blue-900 dark:border-blue-900 dark:bg-blue-950/40 dark:text-blue-200">
        <Info size={18} className="shrink-0 mt-0.5 text-blue-700 dark:text-blue-300" />
        <div>
          <strong className="font-semibold">Ca bị ghi Vắng mặt</strong> khi quá{' '}
          <strong className="font-semibold">
            {checkInWindowMinutes != null ? `${checkInWindowMinutes} phút` : 'khung nhận ca'}
          </strong>{' '}
          sau giờ bắt đầu mà bảo vệ chưa nhận ca (tham số{' '}
          <span className="font-mono text-xs">GUARD_SHIFT_CHECK_IN_WINDOW_MINUTES</span>). Quản lý chỉ chuyển được sang{' '}
          <strong className="font-semibold">Đang trực</strong> khi ca chưa kết thúc và tài khoản bảo vệ còn hoạt động.
          Mọi lần điều chỉnh đều ghi nhật ký kiểm toán.
        </div>
      </div>

      {toast && (
        <div
          role="status"
          className="flex gap-3 items-center rounded-xl border border-emerald-200 bg-emerald-50 px-4 py-3 text-sm text-emerald-800 dark:border-emerald-900 dark:bg-emerald-950/40 dark:text-emerald-200"
        >
          <CheckCircle2 size={18} className="shrink-0" />
          <span className="flex-1">{toast}</span>
          <button type="button" onClick={() => setToast('')} aria-label="Đóng thông báo" className="schedule-modal__close-btn">
            <X size={16} />
          </button>
        </div>
      )}

      {/* Mục + bộ lọc */}
      <div className="flex flex-wrap gap-3 items-end justify-between">
        <div className="schedule-filter-group" role="tablist" aria-label="Trạng thái xử lý">
          <button
            type="button"
            role="tab"
            aria-selected={view === 'PENDING'}
            onClick={() => setView('PENDING')}
            className={`schedule-filter-btn ${view === 'PENDING' ? 'schedule-filter-btn--active' : ''}`}
          >
            <UserX size={14} />
            <span>Đang vắng mặt</span>
            <span className="schedule-filter-badge">{visibleAbsences.length}</span>
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={view === 'HISTORY'}
            onClick={() => setView('HISTORY')}
            className={`schedule-filter-btn ${view === 'HISTORY' ? 'schedule-filter-btn--active' : ''}`}
          >
            <History size={14} />
            <span>Đã điều chỉnh</span>
            <span className="schedule-filter-badge">{visibleHistory.length}</span>
          </button>
        </div>

        <div className="flex flex-wrap gap-2.5 items-end">
          <div>
            <label htmlFor="absence-date" className="schedule-form-label">
              <span>Ngày ca trực</span>
            </label>
            <input
              id="absence-date"
              type="date"
              value={date}
              onChange={(e) => setDate(e.target.value || toDateStr(new Date()))}
              className="schedule-search-input !pl-3 !h-[38px] text-xs"
            />
          </div>
          <div className="min-w-[150px]">
            <Select label="Đội" value={teamId} onChange={(e) => setTeamId(e.target.value)} options={teamOptions} />
          </div>
          <div className="min-w-[140px]">
            <Select
              label="Tòa nhà"
              value={buildingId}
              onChange={(e) => setBuildingId(e.target.value)}
              options={buildingOptions}
            />
          </div>
          <div className="schedule-search-box w-56 h-[38px]">
            <Search size={14} className="schedule-search-icon" />
            <input
              type="search"
              value={keyword}
              onChange={(e) => setKeyword(e.target.value)}
              placeholder="Tên hoặc mã nhân viên"
              aria-label="Tìm bảo vệ"
              className="schedule-search-input text-xs !h-[38px]"
            />
          </div>
          <button
            type="button"
            onClick={load}
            disabled={loading}
            className="schedule-btn-secondary p-2.5 h-[38px] min-w-[38px] flex items-center justify-center rounded-xl cursor-pointer shrink-0"
            title="Làm mới"
            aria-label="Làm mới"
          >
            <RefreshCw size={14} className={loading ? 'animate-spin text-blue-600' : ''} />
          </button>
        </div>
      </div>

      {error && <ErrorState size="sm" message={error} onRetry={load} retrying={loading} />}

      {view === 'PENDING' &&
        (loading && absences.length === 0 ? (
          <div className="text-center py-16 text-slate-500 text-xs">Đang tải danh sách ca vắng mặt...</div>
        ) : visibleAbsences.length === 0 ? (
          <div className="schedule-empty-state">
            <div className="schedule-empty-state__icon schedule-empty-state__icon--emerald">
              <UserCheck size={28} />
            </div>
            <h3 className="schedule-empty-state__title">Không có ca vắng mặt</h3>
            <p className="schedule-empty-state__desc">
              {keyword ? `Không có bảo vệ khớp với "${keyword}".` : `Ngày ${formatDateVN(date)} không có ca nào bị ghi vắng mặt.`}
            </p>
          </div>
        ) : (
          <div className="grid gap-4 md:grid-cols-2 xl:grid-cols-3">
            {visibleAbsences.map((item) => {
              const endAt = parseLocal(item.shiftEndAt);
              const remaining = endAt ? (endAt - now) / 60000 : 0;
              const markedAt = parseLocal(item.markedAbsentAt);
              return (
                <article key={item.shiftId} className="schedule-request-card !mb-0 flex flex-col gap-3">
                  <div className="schedule-request-header">
                    <div className="schedule-request-user">
                      <div className="schedule-request-avatar schedule-request-avatar--emergency" aria-hidden="true">
                        {initialsOf(item.guardName)}
                      </div>
                      <div className="schedule-request-user-info">
                        <div className="schedule-request-user-top">
                          <span className="schedule-request-user-name">{item.guardName}</span>
                          <span className="schedule-request-badge-code">{item.guardCode}</span>
                          {item.teamName && <span className="schedule-request-badge-team">{item.teamName}</span>}
                        </div>
                      </div>
                    </div>
                    <div className="schedule-request-header-tags">
                      <span className="schedule-status-pill schedule-status-pill--rejected">
                        <UserX size={13} />
                        <span>Vắng mặt</span>
                      </span>
                    </div>
                  </div>

                  <dl className="grid grid-cols-2 gap-x-4 gap-y-2 text-xs">
                    <div>
                      <dt className="text-slate-500 dark:text-slate-400">Ca trực</dt>
                      <dd className="mt-0.5 font-semibold text-slate-800 dark:text-slate-100">{shiftLabel(item)}</dd>
                    </div>
                    <div>
                      <dt className="text-slate-500 dark:text-slate-400">Khung giờ</dt>
                      <dd className="mt-0.5 font-mono font-medium text-slate-800 dark:text-slate-100">{timeRange(item)}</dd>
                    </div>
                    <div>
                      <dt className="text-slate-500 dark:text-slate-400">Tòa nhà</dt>
                      <dd className="mt-0.5 text-slate-800 dark:text-slate-100">{item.buildingName || 'Chưa xác định'}</dd>
                    </div>
                    <div>
                      <dt className="text-slate-500 dark:text-slate-400">Ghi vắng lúc</dt>
                      <dd className="mt-0.5 font-mono text-slate-800 dark:text-slate-100">
                        {markedAt ? `${pad2(markedAt.getHours())}:${pad2(markedAt.getMinutes())} · hệ thống` : '—'}
                      </dd>
                    </div>
                  </dl>

                  {item.canConfirm ? (
                    <>
                      <div className="flex items-center gap-2 rounded-lg bg-amber-50 px-2.5 py-2 text-xs text-amber-800 dark:bg-amber-950/40 dark:text-amber-200">
                        <Clock size={14} className="shrink-0" />
                        <span>Ca còn lại {formatDuration(remaining)}</span>
                      </div>
                      <button
                        type="button"
                        onClick={() => openDialog(item)}
                        className="schedule-btn-primary w-full justify-center"
                      >
                        <UserCheck size={16} />
                        <span>Xác nhận có mặt</span>
                      </button>
                    </>
                  ) : (
                    <>
                      <div className="flex items-start gap-2 rounded-lg border border-dashed border-slate-300 bg-slate-50 px-2.5 py-2 text-xs text-slate-600 dark:border-slate-700 dark:bg-slate-900/40 dark:text-slate-300">
                        <Lock size={14} className="shrink-0 mt-0.5" />
                        <span>{blockReasonText(item)}</span>
                      </div>
                      <button type="button" disabled className="schedule-btn-secondary w-full justify-center">
                        Không điều chỉnh được
                      </button>
                    </>
                  )}
                </article>
              );
            })}
          </div>
        ))}

      {view === 'HISTORY' &&
        (visibleHistory.length === 0 ? (
          <div className="schedule-empty-state">
            <div className="schedule-empty-state__icon schedule-empty-state__icon--primary">
              <History size={28} />
            </div>
            <h3 className="schedule-empty-state__title">Chưa có lần điều chỉnh nào</h3>
            <p className="schedule-empty-state__desc">
              Các ca được Quản lý chuyển từ Vắng mặt sang Đang trực trong ngày {formatDateVN(date)} sẽ hiển thị tại đây.
            </p>
          </div>
        ) : (
          <div className="schedule-matrix-wrap overflow-x-auto">
            <table className="w-full min-w-[980px] border-collapse text-xs">
              <thead>
                <tr className="text-left text-slate-600 dark:text-slate-300">
                  <th scope="col" className="px-4 py-3 font-semibold">Bảo vệ</th>
                  <th scope="col" className="px-4 py-3 font-semibold">Ca trực</th>
                  <th scope="col" className="px-4 py-3 font-semibold">Trạng thái</th>
                  <th scope="col" className="px-4 py-3 font-semibold">Giờ có mặt</th>
                  <th scope="col" className="px-4 py-3 font-semibold">Lý do · Ghi chú</th>
                  <th scope="col" className="px-4 py-3 font-semibold">Người điều chỉnh</th>
                </tr>
              </thead>
              <tbody>
                {visibleHistory.map((h) => {
                  const arrival = parseLocal(h.arrivalAt);
                  return (
                    <tr key={h.shiftId} className="align-top border-t border-slate-100 dark:border-slate-800">
                      <td className="px-4 py-3">
                        <div className="font-semibold text-slate-800 dark:text-slate-100">{h.guardName}</div>
                        <div className="font-mono text-slate-500">
                          {h.guardCode}
                          {h.teamName ? ` · ${h.teamName}` : ''}
                        </div>
                      </td>
                      <td className="px-4 py-3">
                        <div>{shiftLabel(h)}</div>
                        <div className="font-mono text-slate-500">{timeRange(h)}</div>
                      </td>
                      <td className="px-4 py-3 whitespace-nowrap">
                        <span className="text-rose-700 line-through dark:text-rose-400">Vắng mặt</span>{' '}
                        <ArrowRight size={12} className="inline text-slate-400" aria-hidden="true" />{' '}
                        <span className="font-semibold text-emerald-700 dark:text-emerald-400">Đang trực</span>
                      </td>
                      <td className="px-4 py-3">
                        <div className="font-mono font-semibold">
                          {arrival ? `${pad2(arrival.getHours())}:${pad2(arrival.getMinutes())}` : '—'}
                        </div>
                        {h.lateMinutes != null && (
                          <div className="text-amber-700 dark:text-amber-400">Muộn {formatDuration(h.lateMinutes)}</div>
                        )}
                      </td>
                      <td className="px-4 py-3 max-w-[320px]">
                        <div className="font-medium">{h.reasonLabel}</div>
                        <div className="text-slate-600 dark:text-slate-300">{h.note}</div>
                      </td>
                      <td className="px-4 py-3">
                        <div>{h.adjustedByName || '—'}</div>
                        <div className="font-mono text-slate-500">{formatDateTimeShort(h.adjustedAt)}</div>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        ))}

      {/* Hộp thoại xác nhận có mặt */}
      {dialog && dialogState && (
        <div
          className="schedule-modal-backdrop"
          onClick={(e) => {
            if (e.target === e.currentTarget) closeDialog();
          }}
        >
          <div className="schedule-modal max-w-lg" role="dialog" aria-modal="true" aria-labelledby="confirm-presence-title">
            <div className="schedule-modal__header">
              <div className="schedule-modal__header-left">
                <div className="schedule-modal__icon-badge bg-emerald-50 text-emerald-700 dark:bg-emerald-950/60 dark:text-emerald-400">
                  <UserCheck size={18} />
                </div>
                <div className="schedule-modal__header-text">
                  <h3 id="confirm-presence-title" className="schedule-modal__title">Xác Nhận Bảo Vệ Có Mặt</h3>
                  <p className="schedule-modal__subtitle">Chuyển ca từ Vắng mặt sang Đang trực</p>
                </div>
              </div>
              <button
                type="button"
                className="schedule-modal__close-btn"
                onClick={closeDialog}
                disabled={dialog.submitting}
                aria-label="Đóng"
              >
                <X size={18} />
              </button>
            </div>

            <form onSubmit={handleConfirm}>
              <div className="schedule-modal__body space-y-4">
                <div className="grid grid-cols-2 gap-x-4 gap-y-2 rounded-xl border border-slate-200 bg-slate-50 px-3.5 py-3 text-xs dark:border-slate-700 dark:bg-slate-900/40">
                  <div>
                    <div className="text-slate-500">Bảo vệ</div>
                    <div className="font-semibold">
                      {dialog.item.guardName} · <span className="font-mono font-medium">{dialog.item.guardCode}</span>
                    </div>
                  </div>
                  <div>
                    <div className="text-slate-500">Đội</div>
                    <div className="font-semibold">{dialog.item.teamName || 'Chưa phân đội'}</div>
                  </div>
                  <div>
                    <div className="text-slate-500">Ca trực</div>
                    <div className="font-semibold">{shiftLabel(dialog.item)}</div>
                  </div>
                  <div>
                    <div className="text-slate-500">Khung giờ</div>
                    <div className="font-mono font-semibold">{timeRange(dialog.item)}</div>
                  </div>
                </div>

                <div className="schedule-form-group">
                  <label htmlFor="presence-arrival" className="schedule-form-label">
                    <span>
                      Giờ có mặt thực tế <span className="text-rose-600">*</span>
                    </span>
                  </label>
                  <div className="flex flex-wrap items-center gap-3">
                    <input
                      id="presence-arrival"
                      type="time"
                      value={dialog.arrival}
                      onChange={(e) => {
                        setNow(new Date());
                        setDialog((prev) => ({ ...prev, arrival: e.target.value }));
                      }}
                      className="schedule-search-input !pl-3 !h-[40px] w-36 font-mono text-sm"
                      required
                    />
                    {dialogState.timeOk && (
                      <span className="rounded-full border border-amber-200 bg-amber-50 px-2.5 py-1 text-xs font-semibold text-amber-700 dark:border-amber-900 dark:bg-amber-950/40 dark:text-amber-300">
                        Đi muộn {formatDuration(dialogState.lateMinutes)}
                      </span>
                    )}
                  </div>
                  {dialogState.timeOk ? (
                    <p className="schedule-form-hint">
                      Từ giờ bắt đầu ca ({hhmm(dialog.item.startTime)}) đến hiện tại ({nowLabel}). Dùng làm giờ nhận ca.
                    </p>
                  ) : (
                    <p role="alert" className="text-xs font-medium text-rose-600">
                      Giờ có mặt phải từ {hhmm(dialog.item.startTime)} đến {nowLabel}.
                    </p>
                  )}
                </div>

                <div className="schedule-form-group">
                  <Select
                    id="presence-reason"
                    label="Lý do điều chỉnh"
                    required
                    value={dialog.reason}
                    onChange={(e) => setDialog((prev) => ({ ...prev, reason: e.target.value }))}
                    options={[{ value: '', label: '— Chọn lý do —' }, ...ADJUST_REASONS]}
                  />
                </div>

                <div className="schedule-form-group">
                  <label htmlFor="presence-note" className="schedule-form-label">
                    <span>
                      Ghi chú xác minh <span className="text-rose-600">*</span>
                    </span>
                  </label>
                  <textarea
                    id="presence-note"
                    rows={3}
                    value={dialog.note}
                    onChange={(e) => setDialog((prev) => ({ ...prev, note: e.target.value }))}
                    placeholder="Ví dụ: Đã gặp trực tiếp tại cổng chính lúc 22:40, bảo vệ báo kẹt xe."
                    className="schedule-form-textarea"
                  />
                  <span className="schedule-form-hint">
                    Tối thiểu {MIN_NOTE_LENGTH} ký tự · {dialogState.noteLength} ký tự
                  </span>
                </div>

                <label className="flex items-start gap-2.5 text-sm cursor-pointer">
                  <input
                    type="checkbox"
                    checked={dialog.verified}
                    onChange={(e) => setDialog((prev) => ({ ...prev, verified: e.target.checked }))}
                    className="mt-0.5 h-4 w-4 accent-orange-600"
                  />
                  <span>
                    Tôi đã xác minh bảo vệ <strong className="font-semibold">đang có mặt tại tòa được phân công</strong> và
                    chịu trách nhiệm về điều chỉnh này.
                  </span>
                </label>

                <div className="rounded-xl border border-slate-200 px-3.5 py-3 text-xs text-slate-700 dark:border-slate-700 dark:text-slate-300">
                  <div className="mb-1.5 font-semibold text-slate-900 dark:text-white">Sau khi xác nhận</div>
                  <ul className="list-disc space-y-1 pl-4">
                    <li>
                      Ca chuyển sang <strong className="font-semibold">Đang trực</strong>, giờ nhận ca ={' '}
                      <span className="font-mono">{dialog.arrival}</span>. Bảo vệ tự trả ca trên app như bình thường.
                    </li>
                    <li>Bảo vệ được tính là đang trực ngay: nhận cảnh báo và lời mời xử lý sự cố.</li>
                    <li>Bảo vệ nhận thông báo trên app về điều chỉnh này.</li>
                    <li>Ghi nhật ký kiểm toán: người điều chỉnh, lý do, ghi chú.</li>
                  </ul>
                </div>

                {dialog.error && (
                  <p role="alert" className="text-xs font-medium text-rose-600">
                    {dialog.error}
                  </p>
                )}
              </div>

              <div className="schedule-modal__footer flex items-center justify-end gap-2.5">
                <button type="button" onClick={closeDialog} disabled={dialog.submitting} className="schedule-btn-secondary">
                  Hủy
                </button>
                <button type="submit" disabled={!dialogState.canSubmit} className="schedule-btn-primary">
                  {dialog.submitting ? 'Đang xác nhận...' : 'Xác nhận có mặt'}
                </button>
              </div>
            </form>
          </div>
        </div>
      )}
    </div>
  );
}
