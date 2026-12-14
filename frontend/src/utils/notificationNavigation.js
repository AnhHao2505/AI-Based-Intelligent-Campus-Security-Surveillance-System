export const EVENT_SCHEDULE_NOTIFICATION_TYPES = new Set([
  'EVENT_MODE_SCHEDULED',
  'EVENT_MODE_SCHEDULE_STARTING',
  'EVENT_MODE_SCHEDULE_FAILED',
]);

/**
 * Điều hướng tới màn hình đích tương ứng với loại thông báo.
 * Trả về `{ infoMessage?: string }` nếu thông báo chỉ mang tính nhắc nhở và không chuyển trang.
 */
export function navigateForNotification(notif, userRole, navigate) {
  if (!notif || typeof navigate !== 'function') return {};
  const role = userRole || '';
  const refType = notif.referenceType || notif.reference_type;
  const refId = notif.referenceId || notif.reference_id;

  // BR-IE-04 & S5: chỉ đánh dấu đã đọc, không chuyển trang
  if (notif.type === 'INCIDENT_ESCALATED' || notif.type === 'INCIDENT_ESCALATION_NO_FM') {
    return {};
  }

  // PR-AU (V111): tài khoản bị khoá tạm thời
  if (notif.type === 'ACCOUNT_LOCKED') {
    navigate('/admin/accounts');
    return {};
  }

  // V151: CAMERA_OFFLINE -> ADMIN mở chi tiết camera, FM về bản đồ khuôn viên, GUARD về livestream
  if (notif.type === 'CAMERA_OFFLINE' || refType === 'CAMERA') {
    if (role === 'ADMIN') {
      navigate(refId ? `/admin/cameras/${encodeURIComponent(refId)}` : '/admin/areas');
    } else if (role === 'FACILITY_MANAGER') {
      navigate('/admin/areas');
    } else if (role === 'GUARD') {
      navigate('/guard');
    }
    return {};
  }

  // BR-NT-26: đơn truy cập / lượt khách cũ gửi nhầm ADMIN -> không chuyển trang
  if (
    role === 'ADMIN' &&
    notif.type !== 'GUEST_PHOTO_REQUIRED' &&
    (refType === 'ACCESS_REQUEST' || refType === 'GUEST_VISIT' || notif.type?.startsWith('GUEST_'))
  ) {
    return { infoMessage: 'Thông báo này dành cho Quản lý cơ sở vật chất' };
  }

  if (refType === 'ACCESS_REQUEST') {
    const query = refId ? `?requestId=${encodeURIComponent(refId)}` : '';
    if (role === 'FACILITY_MANAGER') {
      navigate(`/admin/access-requests${query}`);
    } else {
      navigate(`/access-requests${query}`);
    }
    return {};
  }

  // A-05 & LT-05: thông báo khu vực / lịch sự kiện (Quản lý sự kiện chỉ dành cho FACILITY_MANAGER)
  if (refType === 'AREA') {
    if (role === 'FACILITY_MANAGER') {
      const eventsPath = `/admin/events${refId ? `?areaId=${encodeURIComponent(refId)}` : ''}`;
      navigate(EVENT_SCHEDULE_NOTIFICATION_TYPES.has(notif.type) ? eventsPath : '/admin/areas');
    } else if (role === 'ADMIN') {
      navigate('/admin/areas');
    }
    return {};
  }

  // H1: thu hồi quyền chỉ định
  if (notif.type === 'ACCESS_PERMISSION_REVOKED') {
    if (role === 'FACILITY_MANAGER' || role === 'ADMIN') {
      navigate('/admin/areas');
    } else if (role === 'NORMAL_USER') {
      navigate('/access-requests');
    }
    return {};
  }

  if (refType === 'GUEST_VISIT' || notif.type?.startsWith('GUEST_')) {
    const visitQuery = refId ? `?visitId=${encodeURIComponent(refId)}` : '';
    if (notif.type === 'GUEST_VISIT_PENDING') {
      navigate(`/admin/access-requests?tab=guests${refId ? `&visitId=${encodeURIComponent(refId)}` : ''}`);
    } else if (notif.type === 'GUEST_PHOTO_REQUIRED' && role === 'FACILITY_MANAGER') {
      navigate(`/admin/access-requests?tab=guests${refId ? `&visitId=${encodeURIComponent(refId)}` : ''}`);
    } else {
      navigate(`/guest-visits${visitQuery}`);
    }
    return {};
  }

  return {};
}
