import { apiGet } from '../api/apiClient';
import { addDaysToIsoDate } from '../utils/dashboardHelpers';

/** Khoảng thống kê backend chấp nhận (enum SecurityStatsRange); ngày tính theo giờ Việt Nam, luôn gồm hôm nay. */
export const SECURITY_STATS_RANGES = ['TODAY', 'LAST_7_DAYS', 'LAST_30_DAYS'];
export const DEFAULT_SECURITY_STATS_RANGE = 'LAST_7_DAYS';

/**
 * Thống kê an ninh cho Dashboard (FACILITY_MANAGER, ADMIN), chỉ đọc: số sự cố theo trạng thái, tỉ lệ bác bỏ,
 * 5 khu nhiều sự cố nhất, lượt ra vào theo ngày và kết quả.
 * @param {'TODAY'|'LAST_7_DAYS'|'LAST_30_DAYS'} [range='LAST_7_DAYS']
 */
export async function getSecurityStats(range = DEFAULT_SECURITY_STATS_RANGE) {
  return apiGet(`/api/dashboard/security-stats?range=${encodeURIComponent(range)}`);
}

/** Ngày lọc tính theo giờ Việt Nam. API loại trừ mốc kết thúc. */
export function getIncidentOnSiteStats(fromDate, toDate, options) {
  const query = new URLSearchParams({
    from: `${fromDate}T00:00:00+07:00`,
    to: `${addDaysToIsoDate(toDate, 1)}T00:00:00+07:00`,
  });
  return apiGet(`/api/dashboard/incident-onsite-stats?${query}`, options);
}

const CAMERA_PAGE_SIZE = 100;

/**
 * Toàn bộ camera theo trạng thái cấu hình (status) cho Dashboard, dùng API danh sách camera có sẵn
 * (GET /api/cameras, ADMIN / FACILITY_MANAGER / GUARD). Tải trang đầu để biết totalPages, rồi tải nốt các trang còn lại;
 * `content` và `totalElements` luôn cùng một tập dữ liệu nên số trực tuyến và số tổng không lệch nhau.
 * @param {'ACTIVE'|'DECOMMISSIONED'} status
 * @returns {Promise<{content: Array<object>, totalElements: number}>}
 */
async function getAllCamerasByStatus(status) {
  const url = (page) => `/api/cameras?status=${status}&page=${page}&size=${CAMERA_PAGE_SIZE}`;
  const first = await apiGet(url(0));
  const content = first?.content ?? [];
  const totalPages = Math.max(1, first?.totalPages ?? 1);
  if (totalPages > 1) {
    const rest = await Promise.all(Array.from({ length: totalPages - 1 }, (_, i) => apiGet(url(i + 1))));
    for (const page of rest) content.push(...(page?.content ?? []));
  }
  return { content, totalElements: content.length };
}

/** Toàn bộ camera đang hoạt động (status=ACTIVE): nguồn của KPI "Camera trực tuyến" và số "trực tuyến/tổng" từng khu. */
export function getAllActiveCameras() {
  return getAllCamerasByStatus('ACTIVE');
}

/** Toàn bộ camera ngừng sử dụng (status=DECOMMISSIONED): chỉ dùng để vẽ ô xám, KHÔNG vào mẫu số của bất kỳ số đếm nào. */
export function getAllDecommissionedCameras() {
  return getAllCamerasByStatus('DECOMMISSIONED');
}
