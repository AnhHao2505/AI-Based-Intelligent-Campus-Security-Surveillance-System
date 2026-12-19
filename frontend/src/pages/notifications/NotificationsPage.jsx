import { useState, useEffect, useCallback, useRef } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  Bell,
  BellOff,
  Clock,
  ShieldX,
  CircleCheck,
  CircleX,
  Users,
  Inbox,
  XCircle,
  AlarmClock,
  CalendarCheck,
  CalendarClock,
  CalendarX,
  Hourglass,
  SlidersHorizontal,
  ArrowLeftRight,
  Camera,
  VideoOff,
  UserCheck,
  UserMinus,
  CalendarOff,
  CheckCheck,
  ShieldCheck,
  ShieldAlert,
  Cpu
} from 'lucide-react';
import { notificationService } from '../../services/notificationService';
import { markNotificationReadOnce } from '../../utils/notificationReadHelper';
import { useAuth } from '../../context/AuthContext';
import Pagination from '../../components/ui/Pagination';
import '../../styles/NotificationsPage.css';
import PageHeader from '../../components/ui/PageHeader';
import { LoadingState, EmptyState, ErrorState } from '../../components/ui';
import '../../components/ui/Button.css';
import { formatDateTime } from '../../utils/formatDateTime';
import { navigateForNotification } from '../../utils/notificationNavigation';
import { toast } from 'sonner';

export default function NotificationsPage() {
  const { user } = useAuth();
  const navigate = useNavigate();

  const [notifications, setNotifications] = useState([]);
  // Bắt đầu ở trạng thái đang tải để không nháy "Chưa có thông báo nào" khi mở trang
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState(null);
  const [page, setPage] = useState(0);
  const [totalPages, setTotalPages] = useState(1);
  const [totalElements, setTotalElements] = useState(0);
  const [readFilter, setReadFilter] = useState('ALL'); // 'ALL' | 'UNREAD' | 'READ'
  const [categoryFilter, setCategoryFilter] = useState('ALL'); // 'ALL' | 'CAMERA' | 'INCIDENT' | 'ACCESS' | 'SYSTEM'
  const pageSize = 20;
  const inFlightReadIdsRef = useRef(new Set());

  const fetchNotifications = useCallback(async (pageIndex = 0) => {
    try {
      setLoading(true);
      setLoadError(null);
      const res = await notificationService.getMyNotifications({
        page: pageIndex,
        size: pageSize,
        isRead: readFilter === 'UNREAD' ? false : readFilter === 'READ' ? true : undefined,
        category: categoryFilter,
      });
      setNotifications(res.content || []);
      setPage(res.number ?? pageIndex);
      setTotalPages(res.totalPages ?? 1);
      setTotalElements(res.totalElements ?? (res.content?.length || 0));
    } catch (err) {
      console.error('Lỗi khi tải thông báo:', err);
      setNotifications([]);
      setLoadError(err?.message || 'Không tải được danh sách thông báo.');
    } finally {
      setLoading(false);
    }
  }, [readFilter, categoryFilter]);

  const handleMarkAllAsRead = async () => {
    try {
      await notificationService.markAllAsRead();
      setNotifications((prev) => prev.map((notif) => ({ ...notif, isRead: true })));
      window.dispatchEvent(new CustomEvent('notification-updated'));
    } catch (err) {
      console.error('Lỗi khi đánh dấu đã đọc tất cả:', err);
      toast.error(err?.message || 'Không đánh dấu được tất cả là đã đọc.');
    }
  };

  const handleMarkOneAsRead = useCallback((notif) => {
    return markNotificationReadOnce(notif, {
      setNotifications,
      inFlightIdsRef: inFlightReadIdsRef,
      service: notificationService,
    });
  }, []);

  const handleItemClick = async (notif) => {
    handleMarkOneAsRead(notif);

    const result = navigateForNotification(notif, user?.role || user?.role_type || '', navigate);
    if (result?.infoMessage) {
      toast.info(result.infoMessage);
    }
  };

  useEffect(() => {
    fetchNotifications(0);
  }, [fetchNotifications]);


  const renderIcon = (type) => {
    switch (type) {
      case 'EXPIRING_SOON':
      case 'EXPIRING':
      case 'Sắp hết hạn':
        return (
          <div className="notif-icon-box notif-icon-box--expiring" title="Sắp tới giờ">
            <Clock size={16} />
          </div>
        );
      case 'ACCESS_DENIED':
      case 'Bị từ chối truy cập':
        return (
          <div className="notif-icon-box notif-icon-box--denied" title="Hết hạn / Từ chối">
            <ShieldX size={16} />
          </div>
        );
      case 'REQUEST_APPROVED':
      case 'Yêu cầu được duyệt':
        return (
          <div className="notif-icon-box notif-icon-box--approved" title="Đã phê duyệt">
            <CircleCheck size={16} />
          </div>
        );
      case 'REQUEST_REJECTED':
      case 'Yêu cầu bị từ chối':
        return (
          <div className="notif-icon-box notif-icon-box--rejected" title="Bị từ chối">
            <CircleX size={16} />
          </div>
        );
      case 'ADDED_TO_GROUP':
        return (
          <div className="notif-icon-box notif-icon-box--group" title="Thêm vào nhóm">
            <Users size={16} />
          </div>
        );
      case 'NEW_REQUEST_PENDING':
        return (
          <div className="notif-icon-box notif-icon-box--pending" title="Yêu cầu mới chờ duyệt">
            <Inbox size={16} />
          </div>
        );
      case 'REQUEST_CANCELLED':
        return (
          <div className="notif-icon-box notif-icon-box--cancelled" title="Yêu cầu đã huỷ">
            <XCircle size={16} />
          </div>
        );
      case 'PENDING_OVERDUE':
        return (
          <div className="notif-icon-box notif-icon-box--overdue" title="Tồn đọng quá 24 giờ">
            <AlarmClock size={16} />
          </div>
        );
      case 'EVENT_MODE_EXPIRING':
        return (
          <div className="notif-icon-box notif-icon-box--expiring" title="Chế độ sự kiện sắp hết hạn">
            <Hourglass size={16} />
          </div>
        );
      case 'EVENT_MODE_LIMIT_CHANGED':
        return (
          <div className="notif-icon-box notif-icon-box--schedule" title="Giới hạn chế độ sự kiện đã thay đổi">
            <SlidersHorizontal size={16} />
          </div>
        );
      // A-05: gửi Guard mỗi lần bật / tắt / đổi giờ kết thúc chế độ sự kiện
      case 'EVENT_MODE_CHANGED':
        return (
          <div className="notif-icon-box notif-icon-box--schedule" title="Chế độ sự kiện thay đổi">
            <ShieldCheck size={16} />
          </div>
        );
      case 'EVENT_MODE_SCHEDULED':
        return (
          <div className="notif-icon-box notif-icon-box--schedule" title="Đã đặt lịch sự kiện">
            <CalendarCheck size={16} />
          </div>
        );
      case 'EVENT_MODE_SCHEDULE_STARTING':
        return (
          <div className="notif-icon-box notif-icon-box--expiring" title="Lịch sự kiện sắp bắt đầu">
            <CalendarClock size={16} />
          </div>
        );
      case 'EVENT_MODE_SCHEDULE_FAILED':
        return (
          <div className="notif-icon-box notif-icon-box--denied" title="Lịch sự kiện thất bại">
            <CalendarX size={16} />
          </div>
        );
      // Step 5b: thông báo đổi loại khu vực (FM) và đơn bị hệ thống huỷ (người gửi + thành viên)
      case 'AREA_TYPE_CHANGED':
        return (
          <div className="notif-icon-box notif-icon-box--schedule" title="Khu vực đổi loại">
            <ArrowLeftRight size={16} />
          </div>
        );
      case 'REQUEST_SYSTEM_CANCELLED':
        return (
          <div className="notif-icon-box notif-icon-box--cancelled" title="Đơn bị hệ thống huỷ">
            <XCircle size={16} />
          </div>
        );
      // B-03 (BR-RQ-46): FM chuyển đơn đã duyệt sang Hoàn thành, kèm lý do
      case 'REQUEST_FINISHED':
        return (
          <div className="notif-icon-box notif-icon-box--cancelled" title="Đơn đã được kết thúc">
            <CheckCheck size={16} />
          </div>
        );
      // Guest visits & photos notifications (U5)
      case 'GUEST_VISIT_PENDING':
        return (
          <div className="notif-icon-box notif-icon-box--pending" title="Lượt khách mới chờ duyệt">
            <UserCheck size={16} />
          </div>
        );
      case 'GUEST_VISIT_APPROVED':
        return (
          <div className="notif-icon-box notif-icon-box--approved" title="Lượt khách đã được duyệt">
            <CircleCheck size={16} />
          </div>
        );
      case 'GUEST_VISIT_REJECTED':
        return (
          <div className="notif-icon-box notif-icon-box--rejected" title="Lượt khách bị từ chối">
            <CircleX size={16} />
          </div>
        );
      case 'GUEST_VISIT_REVOKED':
        return (
          <div className="notif-icon-box notif-icon-box--denied" title="Lượt khách bị thu hồi">
            <ShieldX size={16} />
          </div>
        );
      case 'GUEST_VISIT_EXPIRED':
        return (
          <div className="notif-icon-box notif-icon-box--expiring" title="Lượt khách hết hạn">
            <Clock size={16} />
          </div>
        );
      // Step 6 (H1, H2): vô hiệu hoá khu vực
      case 'ACCESS_PERMISSION_REVOKED':
        return (
          <div className="notif-icon-box notif-icon-box--denied" title="Quyền chỉ định vào khu vực bị thu hồi">
            <UserMinus size={16} />
          </div>
        );
      case 'GUEST_VISIT_CANCELLED_BY_SYSTEM':
        return (
          <div className="notif-icon-box notif-icon-box--cancelled" title="Lượt khách bị hệ thống huỷ">
            <CalendarOff size={16} />
          </div>
        );
      case 'GUEST_PHOTO_REQUIRED':
        return (
          <div className="notif-icon-box notif-icon-box--schedule" title="Cần gắn ảnh khách">
            <Camera size={16} />
          </div>
        );
      // BR-IE-04: sự cố quá hạn chưa bảo vệ nào tiếp nhận (FM)
      case 'INCIDENT_ESCALATED':
        return (
          <div className="notif-icon-box notif-icon-box--denied" title="Sự cố chưa được tiếp nhận">
            <ShieldAlert size={16} />
          </div>
        );
      // S5 (V84): cần leo thang sự cố nhưng không có Quản lý CSVC nào đang hoạt động (ADMIN)
      case 'INCIDENT_ESCALATION_NO_FM':
        return (
          <div className="notif-icon-box notif-icon-box--denied" title="Không có Quản lý CSVC nhận leo thang">
            <ShieldAlert size={16} />
          </div>
        );
      // PR-AU (V111): tài khoản bị khoá đăng nhập tạm thời do sai mật khẩu nhiều lần (ADMIN)
      case 'ACCOUNT_LOCKED':
        return (
          <div className="notif-icon-box notif-icon-box--denied" title="Tài khoản bị khoá đăng nhập tạm thời">
            <ShieldAlert size={16} />
          </div>
        );
      // V151: camera livestream mất kết nối đột ngột
      case 'CAMERA_OFFLINE':
        return (
          <div className="notif-icon-box notif-icon-box--denied" title="Camera mất kết nối đột ngột">
            <VideoOff size={16} />
          </div>
        );
      // V172 (G4 P1): FM nhận khi ADMIN kích hoạt / rollback AI Profile
      case 'AI_PROFILE_ACTIVATED':
        return (
          <div className="notif-icon-box notif-icon-box--schedule" title="AI Profile có version mới">
            <Cpu size={16} />
          </div>
        );
      // V172 (G4 P1): ADMIN nhận khi camera áp dụng AI Profile thất bại
      case 'AI_PROFILE_APPLY_FAILED':
        return (
          <div className="notif-icon-box notif-icon-box--denied" title="Camera áp dụng AI Profile thất bại">
            <Cpu size={16} />
          </div>
        );
      default:
        return (
          <div className="notif-icon-box notif-icon-box--default">
            <Bell size={16} />
          </div>
        );
    }
  };

  const hasUnread = notifications.some((n) => !n.isRead);

  return (
    <div className="notif-container">
      <PageHeader
        title="Thông báo"
        description="Thông báo về yêu cầu, khu vực, khách và các sự kiện liên quan đến bạn"
        actions={
          <button
            type="button"
            className="ui-btn ui-btn--secondary ui-btn--md"
            disabled={!hasUnread || loading}
            onClick={handleMarkAllAsRead}
          >
            Đánh dấu đã đọc tất cả
          </button>
        }
      />
      <div className="notif-card">
        <div className="notif-toolbar">
          <div className="notif-toolbar__group" role="tablist" aria-label="Lọc trạng thái đọc">
            {[
              { key: 'ALL', label: 'Tất cả' },
              { key: 'UNREAD', label: 'Chưa đọc' },
              { key: 'READ', label: 'Đã đọc' },
            ].map((tab) => (
              <button
                key={tab.key}
                type="button"
                role="tab"
                aria-selected={readFilter === tab.key}
                className={`notif-filter-pill ${readFilter === tab.key ? 'notif-filter-pill--active' : ''}`}
                onClick={() => {
                  setReadFilter(tab.key);
                  setPage(0);
                }}
              >
                {tab.label}
              </button>
            ))}
          </div>

          <div className="notif-toolbar__group" role="group" aria-label="Lọc phân loại thông báo">
            {[
              { key: 'ALL', label: 'Mọi loại' },
              { key: 'CAMERA', label: 'Camera' },
              { key: 'INCIDENT', label: 'Sự cố' },
              { key: 'ACCESS', label: 'Truy cập & Khách' },
              { key: 'SYSTEM', label: 'Hệ thống' },
            ].map((cat) => (
              <button
                key={cat.key}
                type="button"
                className={`notif-cat-pill ${categoryFilter === cat.key ? 'notif-cat-pill--active' : ''}`}
                onClick={() => {
                  setCategoryFilter(cat.key);
                  setPage(0);
                }}
              >
                {cat.label}
              </button>
            ))}
          </div>
        </div>

        {/* List / Empty State */}
        {loading && notifications.length === 0 ? (
          <LoadingState size="sm" text="Đang tải thông báo..." />
        ) : loadError ? (
          <ErrorState size="sm" message={loadError} onRetry={() => fetchNotifications(page)} />
        ) : notifications.length === 0 ? (
          <EmptyState
            size="sm"
            icon={BellOff}
            title={readFilter !== 'ALL' || categoryFilter !== 'ALL' ? 'Không có thông báo khớp bộ lọc' : 'Chưa có thông báo nào'}
            description={
              readFilter !== 'ALL' || categoryFilter !== 'ALL'
                ? 'Thử chuyển bộ lọc trạng thái hoặc phân loại để xem các thông báo khác.'
                : 'Thông báo về yêu cầu truy cập, lượt khách và các việc cần bạn xử lý sẽ hiện ở đây.'
            }
            action={
              (readFilter !== 'ALL' || categoryFilter !== 'ALL') ? (
                <button
                  type="button"
                  className="ui-btn ui-btn--secondary ui-btn--sm"
                  onClick={() => {
                    setReadFilter('ALL');
                    setCategoryFilter('ALL');
                    setPage(0);
                  }}
                >
                  Đặt lại bộ lọc
                </button>
              ) : undefined
            }
          />
        ) : (
          <>
            <div className="notif-list">
              {notifications.map((notif) => (
                <div
                  key={notif.id}
                  className={`notif-item ${
                    notif.isRead ? 'notif-item--read' : 'notif-item--unread'
                  }`}
                  onMouseEnter={() => handleMarkOneAsRead(notif)}
                  onClick={() => handleItemClick(notif)}
                  role="button"
                  tabIndex={0}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter' || e.key === ' ') {
                      e.preventDefault();
                      handleItemClick(notif);
                    }
                  }}
                >
                  {/* Cột 1 — Icon */}
                  {renderIcon(notif.type)}

                  {/* Cột 2 — Tiêu đề & Nội dung */}
                  <div className="notif-item__content">
                    <div className="notif-item__title-row">
                      <span className="notif-item__title">{notif.title}</span>
                      {!notif.isRead && (
                        <span className="notif-item__unread-dot" role="img" aria-label="Chưa đọc" title="Chưa đọc" />
                      )}
                    </div>
                    <div className="notif-item__message">{notif.message}</div>
                  </div>

                  {/* Cột 3 — Thời gian */}
                  <div className="notif-item__time">
                    {formatDateTime(notif.createdAt)}
                  </div>
                </div>
              ))}
            </div>

            {totalPages > 1 && (
              <div className="notif-pagination-wrapper">
                <Pagination
                  currentPage={page}
                  totalPages={totalPages}
                  totalElements={totalElements}
                  pageSize={pageSize}
                  onPageChange={(newPage) => {
                    setPage(newPage);
                    fetchNotifications(newPage);
                  }}
                  itemLabel="thông báo"
                />
              </div>
            )}
          </>
        )}
      </div>
    </div>
  );
}
