import React, { useEffect, useMemo, useState } from 'react';
import { UserCheck, X } from 'lucide-react';
import { guardScheduleApi } from '../../api/guardScheduleApi';
import { Select } from '../ui';
import {
  ADJUST_REASONS,
  MIN_NOTE_LENGTH,
  formatDuration,
  hhmm,
  pad2,
  parseLocal,
  shiftLabel,
  timeRange,
  toArrivalAt
} from './absenceHelpers';

/**
 * Hộp thoại xác nhận bảo vệ có mặt (chuyển ca từ ABSENT -> CHECKED_IN kèm lý do, ghi chú và audit).
 * Dùng chung cho Drawer Xử Lý Vắng Mặt và thẻ ca Vắng mặt trực tiếp trên Lịch Trực Tuần.
 */
export default function ConfirmPresenceModal({ item, onClose, onSuccess }) {
  const [arrival, setArrival] = useState('');
  const [reason, setReason] = useState('');
  const [note, setNote] = useState('');
  const [verified, setVerified] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState(null);
  const [now, setNow] = useState(() => new Date());

  useEffect(() => {
    if (!item) return undefined;
    const current = new Date();
    setNow(current);
    setArrival(`${pad2(current.getHours())}:${pad2(current.getMinutes())}`);
    setReason('');
    setNote('');
    setVerified(false);
    setSubmitting(false);
    setError(null);

    const timer = setInterval(() => setNow(new Date()), 30000);
    return () => clearInterval(timer);
  }, [item]);

  const formState = useMemo(() => {
    if (!item) return null;
    const arrivalAt = toArrivalAt(item, arrival);
    const arrivalDate = parseLocal(arrivalAt);
    const startDate = parseLocal(`${item.shiftDate}T${item.startTime}`);
    const timeOk = Boolean(arrivalDate && startDate && arrivalDate >= startDate && arrivalDate <= now);
    const lateMinutes = timeOk ? (arrivalDate - startDate) / 60000 : 0;
    const noteLength = note.trim().length;
    const canSubmit = timeOk && reason !== '' && noteLength >= MIN_NOTE_LENGTH && verified && !submitting;
    return { arrivalAt, timeOk, lateMinutes, noteLength, canSubmit };
  }, [item, arrival, now, note, reason, verified, submitting]);

  if (!item || !formState) return null;

  const nowLabel = `${pad2(now.getHours())}:${pad2(now.getMinutes())}`;

  const handleClose = () => {
    if (submitting) return;
    onClose?.();
  };

  const handleSubmit = async (e) => {
    e.preventDefault();
    if (!formState.canSubmit) return;
    setSubmitting(true);
    setError(null);
    try {
      await guardScheduleApi.confirmPresence(item.shiftId, {
        arrivalAt: formState.arrivalAt,
        reason,
        note: note.trim(),
        verified: true
      });
      const message = `Đã chuyển ca của ${item.guardName} sang Đang trực (nhận ca ${arrival}). Bảo vệ bắt đầu nhận cảnh báo sự cố.`;
      if (onSuccess) {
        await onSuccess(message, item);
      }
      onClose?.();
    } catch (err) {
      setSubmitting(false);
      setError(err.message || 'Không xác nhận được.');
    }
  };

  return (
    <div
      className="schedule-modal-backdrop"
      onClick={(e) => {
        if (e.target === e.currentTarget) handleClose();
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
            onClick={handleClose}
            disabled={submitting}
            aria-label="Đóng"
          >
            <X size={18} />
          </button>
        </div>

        <form onSubmit={handleSubmit}>
          <div className="schedule-modal__body space-y-4">
            <div className="grid grid-cols-2 gap-x-4 gap-y-2 rounded-xl border border-slate-200 bg-slate-50 px-3.5 py-3 text-xs dark:border-slate-700 dark:bg-slate-900/40">
              <div>
                <div className="text-slate-500">Bảo vệ</div>
                <div className="font-semibold">
                  {item.guardName} · <span className="font-mono font-medium">{item.guardCode || '—'}</span>
                </div>
              </div>
              <div>
                <div className="text-slate-500">Đội</div>
                <div className="font-semibold">{item.teamName || 'Chưa phân đội'}</div>
              </div>
              <div>
                <div className="text-slate-500">Ca trực</div>
                <div className="font-semibold">{shiftLabel(item)}</div>
              </div>
              <div>
                <div className="text-slate-500">Khung giờ</div>
                <div className="font-mono font-semibold">{timeRange(item)}</div>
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
                  value={arrival}
                  onChange={(e) => {
                    setNow(new Date());
                    setArrival(e.target.value);
                  }}
                  className="schedule-search-input !pl-3 !h-[40px] w-36 font-mono text-sm"
                  required
                />
                {formState.timeOk && (
                  <span className="rounded-full border border-amber-200 bg-amber-50 px-2.5 py-1 text-xs font-semibold text-amber-700 dark:border-amber-900 dark:bg-amber-950/40 dark:text-amber-300">
                    Đi muộn {formatDuration(formState.lateMinutes)}
                  </span>
                )}
              </div>
              {formState.timeOk ? (
                <p className="schedule-form-hint">
                  Từ giờ bắt đầu ca ({hhmm(item.startTime)}) đến hiện tại ({nowLabel}). Dùng làm giờ nhận ca.
                </p>
              ) : (
                <p role="alert" className="text-xs font-medium text-rose-600">
                  Giờ có mặt phải từ {hhmm(item.startTime)} đến {nowLabel}.
                </p>
              )}
            </div>

            <div className="schedule-form-group">
              <Select
                id="presence-reason"
                label="Lý do điều chỉnh"
                required
                value={reason}
                onChange={(e) => setReason(e.target.value)}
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
                value={note}
                onChange={(e) => setNote(e.target.value)}
                placeholder="Ví dụ: Đã gặp trực tiếp tại cổng chính lúc 22:40, bảo vệ báo kẹt xe."
                className="schedule-form-textarea"
              />
              <span className="schedule-form-hint">
                Tối thiểu {MIN_NOTE_LENGTH} ký tự · {formState.noteLength} ký tự
              </span>
            </div>

            <label className="flex items-start gap-2.5 text-sm cursor-pointer">
              <input
                type="checkbox"
                checked={verified}
                onChange={(e) => setVerified(e.target.checked)}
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
                  <span className="font-mono">{arrival}</span>. Bảo vệ tự trả ca trên app như bình thường.
                </li>
                <li>Bảo vệ được tính là đang trực ngay: nhận cảnh báo và lời mời xử lý sự cố.</li>
                <li>Bảo vệ nhận thông báo trên app về điều chỉnh này.</li>
                <li>Ghi nhật ký kiểm toán: người điều chỉnh, lý do, ghi chú.</li>
              </ul>
            </div>

            {error && (
              <p role="alert" className="text-xs font-medium text-rose-600">
                {error}
              </p>
            )}
          </div>

          <div className="schedule-modal__footer flex items-center justify-end gap-2.5">
            <button type="button" onClick={handleClose} disabled={submitting} className="schedule-btn-secondary">
              Hủy
            </button>
            <button type="submit" disabled={!formState.canSubmit} className="schedule-btn-primary">
              {submitting ? 'Đang xác nhận...' : 'Xác nhận có mặt'}
            </button>
          </div>
        </form>
      </div>
    </div>
  );
}
