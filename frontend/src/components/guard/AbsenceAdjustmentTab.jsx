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
import ConfirmPresenceModal from './ConfirmPresenceModal';
import {
  blockReasonText,
  formatDateTimeShort,
  formatDateVN,
  formatDuration,
  initialsOf,
  pad2,
  parseLocal,
  shiftLabel,
  timeRange,
  toDateStr
} from './absenceHelpers';

/**
 * Giao diện "Xử Lý Vắng Mặt" (V154, L4): FM xem ca bị ghi VẮNG MẶT của một ngày và chuyển sang ĐANG TRỰC khi đã xác minh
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
  const [selectedItem, setSelectedItem] = useState(null);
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

  const handlePresenceConfirmed = async (message) => {
    setToast(message);
    await load();
    if (onChanged) onChanged();
  };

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
          <div className="grid gap-4 sm:grid-cols-2">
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
                        onClick={() => setSelectedItem(item)}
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
      <ConfirmPresenceModal
        item={selectedItem}
        onClose={() => setSelectedItem(null)}
        onSuccess={handlePresenceConfirmed}
      />
    </div>
  );
}
