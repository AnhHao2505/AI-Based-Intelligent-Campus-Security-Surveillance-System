import { DEMO_LOGIN_ENABLED } from '../config/demoConfig';
import { getStoredUser, clearStoredAuth } from '../utils/authStorage';

const API_BASE_URL = import.meta.env.VITE_API_BASE_URL || 'http://localhost:8080';

// Không hiện mã lỗi (ERR_XXX, reason phrase HTTP) trong câu cho người dùng.
// Mã nghiệp vụ giữ ở err.code và gán vào err.name để console.error vẫn in "ERR_XXX: <message>".
function tagBusinessCode(err, code) {
  if (code && /^[A-Z][A-Z0-9_]*$/.test(code)) err.name = code;
  return err;
}

// Lỗi hệ thống (5xx): câu thân thiện, giữ mã tra cứu nếu backend có trả
function toSystemErrorMessage(rawMessage) {
  const match = typeof rawMessage === 'string' ? rawMessage.match(/Mã tra cứu:\s*([\w-]+)/) : null;
  return match ? `Đã có lỗi xảy ra. Mã tra cứu: ${match[1]}` : 'Đã có lỗi xảy ra. Vui lòng thử lại.';
}

function getDemoResponse(path) {
  if (path.includes('/auth/me')) return getStoredUser();
  if (path.includes('/notifications/unread-count')) return { count: 2 };
  if (path.includes('/notifications')) {
    return {
      content: [
        {
          id: 'demo-notif-1',
          title: 'Yêu cầu truy cập đã được phê duyệt',
          message: 'Yêu cầu truy cập Phòng Máy Chủ A1 của bạn đã được Quản lý cơ sở phê duyệt.',
          createdAt: new Date().toISOString(),
          isRead: false,
          referenceType: 'ACCESS_REQUEST',
          referenceId: 'demo-req-1'
        },
        {
          id: 'demo-notif-2',
          title: 'Cảnh báo hệ thống',
          message: 'Hệ thống vừa cập nhật danh sách khu vực giám sát mới.',
          createdAt: new Date(Date.now() - 86400000).toISOString(),
          isRead: true,
          referenceType: 'SYSTEM',
          referenceId: null
        }
      ],
      totalElements: 2,
      totalPages: 1,
      number: 0
    };
  }
  if (path.includes('/access-requests/available-areas')) {
    return [
      { id: 'demo-area-1', name: 'Phòng Server A1 (Khu A)', accessLevel: 'RESTRICTED', description: 'Khu vực máy chủ trung tâm' },
      { id: 'demo-area-2', name: 'Phòng Thí nghiệm AI (Khu B)', accessLevel: 'PRIVATE', description: 'Khu vực nghiên cứu AI & Robotics' },
      { id: 'demo-area-3', name: 'Kho Thiết bị An ninh (Khu C)', accessLevel: 'RESTRICTED', description: 'Lưu trữ camera và cảm biến' }
    ];
  }
  if (path.includes('/access-requests/my')) {
    return {
      content: [
        {
          id: 'demo-req-1',
          areaId: 'demo-area-1',
          areaName: 'Phòng Server A1 (Khu A)',
          requestType: 'INDIVIDUAL',
          startTime: new Date(Date.now() + 3600000).toISOString(),
          endTime: new Date(Date.now() + 14400000).toISOString(),
          purpose: 'Bảo trì máy chủ định kỳ',
          status: 'APPROVED',
          createdAt: new Date().toISOString()
        }
      ],
      totalElements: 1,
      totalPages: 1,
      number: 0
    };
  }
  if (path.includes('/areas')) return { content: [], totalElements: 0, totalPages: 0 };
  if (path.includes('/notifications')) return [];
  if (path.includes('/access-requests/available-areas')) return [];
  if (path.includes('/guard-shifts') || path.includes('/guard-schedules')) return [];
  if (path.includes('/api/users/staff-accounts/next-code')) {
    const isFm = path.includes('FACILITY_MANAGER');
    const prefix = isFm ? 'FM' : 'SO';
    return {
      prefix,
      suggestedNumber: '001',
      suggestedCode: `${prefix}001`,
    };
  }
  if (path.includes('/api/users')) {
    return {
      users: {
        content: [
          {
            id: 'fa744a70-3db2-434d-a6c3-6c00a452578c',
            fullName: 'Nguyễn Văn An (Bảo Vệ)',
            userCode: 'SO001',
            email: 'guard.an@fpt.edu.vn',
            role: 'GUARD',
            isActive: true,
          },
          {
            id: '84cc1997-bae7-4a88-a20e-519b857cb722',
            fullName: 'Bảo Vệ Demo',
            userCode: 'SO002',
            email: 'guard.demo@fpt.edu.vn',
            role: 'GUARD',
            isActive: true,
          },
        ],
        totalElements: 2,
        totalPages: 1,
      },
      normalCount: 0,
      systemCount: 2,
    };
  }
  
  if (path.includes('/reports/security-summary')) {
    const todayStr = new Date().toISOString().split('T')[0];
    return {
      startDate: todayStr,
      endDate: todayStr,
      generatedAt: new Date().toISOString(),
      generatedByName: 'Quản trị viên Hệ thống',
      generatedByEmail: 'admin.security@fpt.edu.vn',
      campusName: 'Đại học FPT - Cơ sở Tân Uyên',
      totalIncidents: 14,
      verifiedIncidents: 11,
      dismissedIncidents: 3,
      pendingIncidents: 0,
      falseAlarmRate: 0.214,
      avgResponseTimeSeconds: 42,
      avgResolutionTimeSeconds: 195,
      totalAccessScans: 1284,
      authorizedAccessCount: 1240,
      violationAccessCount: 44,
      activeCamerasCount: 38,
      onlineCamerasCount: 37,
      scheduledShiftsCount: 24,
      completedShiftsCount: 24,
      shiftFulfillmentRate: 1.0,
      totalGuestVisits: 18,
      approvedGuestVisits: 16,
      severityCounts: [
        { code: 'CRITICAL', label: 'Nguy cấp', count: 2, percentage: 0.143 },
        { code: 'HIGH', label: 'Cao', count: 4, percentage: 0.286 },
        { code: 'MEDIUM', label: 'Trung bình', count: 6, percentage: 0.428 },
        { code: 'LOW', label: 'Thấp', count: 2, percentage: 0.143 }
      ],
      eventTypeCounts: [
        { code: 'UNAUTHORIZED_ENTRY', label: 'Không có quyền', count: 6, percentage: 0.428 },
        { code: 'UNKNOWN_PERSON', label: 'Đối tượng không xác định', count: 4, percentage: 0.286 },
        { code: 'PERSON_INTRUSION', label: 'Đột nhập sau giờ hoạt động', count: 3, percentage: 0.214 },
        { code: 'LOITERING', label: 'Lảng vảng bất thường', count: 1, percentage: 0.072 }
      ],
      resolutionCategoryCounts: [
        { code: 'REPORT_FILED', label: 'Lập biên bản vi phạm', count: 5, percentage: 0.357 },
        { code: 'ESCORTED_OUT', label: 'Áp giải ra ngoài', count: 3, percentage: 0.214 },
        { code: 'FALSE_ALARM', label: 'Báo động giả / Nhầm lẫn', count: 3, percentage: 0.214 },
        { code: 'REMINDED_DISPERSED', label: 'Nhắc nhở / Giải tán', count: 3, percentage: 0.214 }
      ],
      topIncidentAreas: [
        { areaId: 'a1', areaName: 'Phòng Server Trung Tâm', building: 'Tòa Alpha', count: 5 },
        { areaId: 'a2', areaName: 'Khu Thí Nghiệm Vi Mạch', building: 'Tòa Epsilon', count: 4 },
        { areaId: 'a3', areaName: 'Cổng Sau Phân Khu 2', building: 'Khuôn viên', count: 3 },
        { areaId: 'a4', areaName: 'Hành Lang Tầng 3', building: 'Tòa Alpha', count: 2 }
      ],
      accessResultCounts: [
        { code: 'AUTHORIZED_PERSON', label: 'Hợp lệ', count: 1240, percentage: 0.965 },
        { code: 'UNAUTHORIZED_PERSON', label: 'Không có quyền', count: 34, percentage: 0.026 },
        { code: 'UNKNOWN_PERSON', label: 'Đối tượng không xác định', count: 7, percentage: 0.006 },
        { code: 'PERSON_INTRUSION', label: 'Đột nhập sau giờ hoạt động', count: 3, percentage: 0.003 }
      ],
      dailyAccessTrends: [
        { date: todayStr, authorized: 1240, unauthorized: 22, outOfTime: 12, unknownPerson: 7, intrusion: 3, total: 1284 }
      ],
      topGuards: [
        { guardId: 'g1', fullName: 'Nguyễn Văn An', userCode: 'NV-BV01', resolvedCount: 7 },
        { guardId: 'g2', fullName: 'Trần Đình Trọng', userCode: 'NV-BV03', resolvedCount: 4 }
      ],
      significantIncidents: [
        {
          id: 'inc-1',
          detectedAt: new Date(Date.now() - 7200000).toISOString(),
          cameraCode: 'CAM-003',
          location: 'Tòa Alpha · Phòng Server Trung Tâm',
          eventType: 'Không có quyền',
          severity: 'CRITICAL',
          status: 'Đã xác minh',
          subjectUserCode: 'SE170123',
          claimedByName: 'Nguyễn Văn An',
          resolvedByName: 'Nguyễn Văn An',
          resolutionNotes: 'Sinh viên đi theo giảng viên vào phòng thiết bị, đã nhắc nhở và lập biên bản bàn giao cho phòng CTSV.',
          resolutionCategory: 'Lập biên bản vi phạm'
        },
        {
          id: 'inc-2',
          detectedAt: new Date(Date.now() - 14400000).toISOString(),
          cameraCode: 'CAM-012',
          location: 'Tòa Epsilon · Khu Thí Nghiệm Vi Mạch',
          eventType: 'Đột nhập sau giờ hoạt động',
          severity: 'HIGH',
          status: 'Đã xác minh',
          subjectUserCode: 'SE160899',
          claimedByName: 'Trần Đình Trọng',
          resolvedByName: 'Trần Đình Trọng',
          resolutionNotes: 'Nhóm nghiên cứu làm thêm ngoài giờ, đã kiểm tra thẻ cán bộ và hỗ trợ khóa cửa.',
          resolutionCategory: 'Trường hợp ngoại lệ hợp lệ'
        }
      ]
    };
  }

  if (path.includes('/cameras') || path.includes('/access-requests')) {
    return { content: [], totalElements: 0, totalPages: 0 };
  }
  return {};
}

function toApiUrl(path) {
  return path.startsWith('http') ? path : `${API_BASE_URL}${path.startsWith('/') ? '' : '/'}${path}`;
}

// 401: xoá phiên, về trang đăng nhập, ném lỗi có status.
// Chỉ xoá khi token của request bị 401 vẫn là token đang lưu: đổi mật khẩu thu hồi token cũ và trả token mới (V160);
// request gửi bằng token cũ ngay trước đó trả 401 về sau không được xoá mất phiên mới.
function handleUnauthorized(tokenUsed) {
  if ((localStorage.getItem('accessToken') || null) !== (tokenUsed || null)) {
    const stale = new Error('Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.');
    stale.status = 401;
    throw stale;
  }
  clearStoredAuth();
  if (window.location.pathname !== '/login') {
    window.location.href = '/login';
  }
  const err = new Error('Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.');
  err.status = 401;
  throw err;
}

/**
 * Native fetch wrapper with automatic Authorization header,
 * 401 auto-logout & redirect, and error handling.
 */
export async function apiFetch(path, { transport = fetch, ...options } = {}) {
  const token = localStorage.getItem('accessToken');
  const headers = {
    ...options.headers,
  };

  if (token) {
    headers['Authorization'] = `Bearer ${token}`;
  }

  if (options.body && !(options.body instanceof FormData) && !headers['Content-Type']) {
    headers['Content-Type'] = 'application/json';
  }

  if (token?.startsWith('frontend-demo-')) {
    if (!DEMO_LOGIN_ENABLED) {
      clearStoredAuth();
      if (typeof window !== 'undefined' && window.location.pathname !== '/login') {
        window.location.href = '/login';
      }
      const err = new Error('Chế độ demo đã bị tắt. Vui lòng đăng nhập lại.');
      err.status = 401;
      throw err;
    }
    return (options.method || 'GET').toUpperCase() === 'GET'
      ? getDemoResponse(path)
      : null;
  }

  let response;
  try {
    response = await transport(toApiUrl(path), {
      ...options,
      headers,
    });
  } catch {
    throw new Error('Không thể kết nối đến máy chủ. Vui lòng kiểm tra lại kết nối mạng hoặc máy chủ Backend.');
  }

  if (response.status === 401) {
    handleUnauthorized(token);
  }

  if (response.status === 403) {
    const errorData = await response.json().catch(() => null);
    const msg = errorData?.message || 'Bạn không có quyền thực hiện thao tác này.';
    const err = tagBusinessCode(new Error(msg), errorData?.code);
    err.status = 403;
    err.code = errorData?.code;
    err.data = errorData;
    throw err;
  }

  if (response.status === 204) {
    return null;
  }

  if (!response.ok) {
    const errorData = await response.json().catch(() => null);
    let msg = errorData?.message;
    if (!msg && errorData?.details) {
      if (typeof errorData.details === 'object') {
        msg = Object.entries(errorData.details)
          .map(([field, fieldErr]) => `${field}: ${fieldErr}`)
          .join(', ');
      } else {
        msg = String(errorData.details);
      }
    }
    if (!msg && errorData?.error) {
      msg = errorData.error;
    }
    if (!msg) {
      msg = `Yêu cầu thất bại (HTTP ${response.status})`;
    }
    // 503: backend chỉ trả câu thân thiện (AI / kho ảnh tạm không dùng được) -> giữ nguyên để người dùng biết thử lại sau
    if (response.status >= 500 && !(response.status === 503 && errorData?.message)) {
      msg = toSystemErrorMessage(errorData?.message);
    }
    const err = tagBusinessCode(new Error(msg), errorData?.code);
    err.status = response.status;
    err.code = errorData?.code;
    err.data = errorData;
    throw err;
  }

  const json = await response.json();
  if (json && typeof json === 'object' && 'httpCode' in json && 'message' in json) {
    if (json.data !== undefined && json.data !== null) {
      if (typeof json.data === 'object' && !Array.isArray(json.data)) {
        json.data._message = json.message;
        json.data._httpCode = json.httpCode;
      }
      return json.data;
    }
    return { message: json.message, httpCode: json.httpCode, success: true };
  }
  return json;
}

/**
 * Tải dữ liệu nhị phân (vd. ảnh /api/media/...) có gắn Bearer token.
 * Cùng API_BASE_URL và cùng xử lý 401 như apiFetch; lỗi khác ném Error có .status.
 *
 * @param {string} path - đường dẫn API, vd. "/api/media/camera-snapshots/CAM-01/roi.jpg"
 * @returns {Promise<Blob>}
 */
export async function apiFetchBlob(path) {
  const token = localStorage.getItem('accessToken');
  if (token?.startsWith('frontend-demo-')) {
    // Token demo không hợp lệ với backend: gửi đi sẽ nhận 401 và bị đăng xuất
    const err = new Error('Chế độ demo không tải được ảnh từ máy chủ.');
    err.status = 0;
    throw err;
  }

  let response;
  try {
    response = await fetch(toApiUrl(path), {
      method: 'GET',
      headers: token ? { Authorization: `Bearer ${token}` } : {},
    });
  } catch {
    throw new Error('Không thể kết nối đến máy chủ. Vui lòng kiểm tra lại kết nối mạng hoặc máy chủ Backend.');
  }

  if (response.status === 401) {
    handleUnauthorized(token);
  }

  if (!response.ok) {
    const errorData = await response.json().catch(() => null);
    const msg = response.status >= 500
      ? toSystemErrorMessage(errorData?.message)
      : errorData?.message || `Yêu cầu thất bại (HTTP ${response.status})`;
    const err = tagBusinessCode(new Error(msg), errorData?.code);
    err.status = response.status;
    err.code = errorData?.code;
    throw err;
  }

  return response.blob();
}

export function apiGet(path, options = {}) {
  return apiFetch(path, { ...options, method: 'GET' });
}

export function apiPost(path, body, options = {}) {
  return apiFetch(path, {
    ...options,
    method: 'POST',
    body: body ? JSON.stringify(body) : undefined,
  });
}

export function apiPut(path, body, options = {}) {
  return apiFetch(path, {
    ...options,
    method: 'PUT',
    body: body ? JSON.stringify(body) : undefined,
  });
}

export function apiPatch(path, body, options = {}) {
  return apiFetch(path, {
    ...options,
    method: 'PATCH',
    body: body ? JSON.stringify(body) : undefined,
  });
}

export function apiDelete(path, options = {}) {
  return apiFetch(path, { ...options, method: 'DELETE' });
}
