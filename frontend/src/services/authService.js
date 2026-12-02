import { apiGet, apiPut } from '../api/apiClient';
import { getStoredUser, setStoredUser, clearStoredAuth } from '../utils/authStorage';

const API_BASE_URL = import.meta.env.VITE_API_BASE_URL || 'http://localhost:8080';

/**
 * Gửi Google ID token lên backend để xác thực
 * POST /api/auth/google
 * Giữ nguyên fetch trực tiếp do gọi khi chưa có token
 */
export async function loginWithGoogle(idToken) {
  const response = await fetch(`${API_BASE_URL}/api/auth/google`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
    },
    body: JSON.stringify({ idToken }),
  });

  if (!response.ok) {
    const error = await response
      .json()
      .catch(() => ({ message: 'Authentication failed' }));
    throw new Error(error.message || `HTTP ${response.status}`);
  }

  const json = await response.json();
  return json && json.data ? json.data : json;
}

/**
 * Lấy thông tin user hiện tại qua apiClient
 * GET /api/auth/me (Cần token, 401 tự động redirect về /login)
 */
export async function getCurrentUser() {
  return apiGet('/api/auth/me');
}

/**
 * Người đang đăng nhập đổi mật khẩu của chính mình
 * PUT /api/auth/change-password (cần token; tài khoản lấy từ phiên, không gửi id)
 * Thành công: mọi token cũ của tài khoản hết hiệu lực, trả { accessToken, tokenType, expiresIn } là token mới cho phiên này
 * Lỗi: 400 sai mật khẩu hiện tại / mật khẩu mới chưa đạt chính sách / trùng mật khẩu cũ,
 * 400 VALIDATION_ERROR (err.data.data theo từng ô), 429 đang bị khoá tạm do nhập sai nhiều lần
 * @param {string} currentPassword
 * @param {string} newPassword
 */
export async function changePassword(currentPassword, newPassword) {
  return apiPut('/api/auth/change-password', { currentPassword, newPassword });
}

/**
 * Thay token đang lưu (sau khi đổi mật khẩu nhận token mới), giữ nguyên thông tin user
 * @param {string} accessToken
 */
export function saveAccessToken(accessToken) {
  if (accessToken) {
    localStorage.setItem('accessToken', accessToken);
  }
}

/**
 * Lưu auth data vào localStorage
 */
export function saveAuth(authResponse) {
  if (authResponse?.accessToken) {
    localStorage.setItem('accessToken', authResponse.accessToken);
  }
  setStoredUser(authResponse?.user);
}

export function createDemoAuth(role) {
  return {
    accessToken: `frontend-demo-${role}`,
    user: {
      id: `demo-${role.toLowerCase()}`,
      fullName: `Demo ${role.replaceAll('_', ' ')}`,
      email: `demo.${role.toLowerCase()}@frontend.local`,
      role,
      isActive: true,
    },
  };
}

/**
 * Lấy token từ localStorage
 */
export function getAccessToken() {
  return localStorage.getItem('accessToken');
}

/**
 * Lấy user info từ localStorage (an toàn qua helper)
 */
export { getStoredUser, clearStoredAuth };

/**
 * Xoá auth data (logout)
 */
export function clearAuth() {
  clearStoredAuth();
}

/**
 * Kiểm tra đã đăng nhập chưa
 */
export function isAuthenticated() {
  return !!getAccessToken();
}

/**
 * Đăng nhập bằng email và password
 * Giữ nguyên fetch trực tiếp do gọi khi chưa có token
 */
export async function loginWithCredentials(email, password) {
  const response = await fetch(`${API_BASE_URL}/api/auth/login`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
    },
    body: JSON.stringify({ email, password }),
  });

  if (!response.ok) {
    const error = await response
      .json()
      .catch(() => ({ message: 'Đăng nhập thất bại' }));
    throw new Error(error.message || `HTTP ${response.status}`);
  }

  const json = await response.json();
  return json && json.data ? json.data : json;
}

/**
 * Gửi yêu cầu nhận link reset password qua email
 * Giữ nguyên fetch trực tiếp do gọi khi chưa đăng nhập
 * Backend luôn trả 200 với cùng một câu dù email có tồn tại hay không; trả về câu đó để hiển thị
 */
export async function sendResetLink(email) {
  const response = await fetch(`${API_BASE_URL}/api/auth/send-reset-link`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
    },
    body: JSON.stringify({ email }),
  });

  if (!response.ok) {
    const error = await response
      .json()
      .catch(() => ({ message: 'Gửi yêu cầu thất bại' }));
    throw new Error(error.message || `HTTP ${response.status}`);
  }

  const json = await response.json().catch(() => null);
  return json?.message;
}

/**
 * KT-01: chính sách mật khẩu mới (PASSWORD_MIN_LENGTH + bắt buộc có chữ và số) cho form đặt lại mật khẩu.
 * Gọi khi chưa đăng nhập nên dùng fetch trực tiếp. Lỗi thì ném Error để form bỏ qua bước kiểm trước (backend vẫn kiểm).
 * @returns {Promise<{minLength: number, requireLetterAndDigit: boolean}>}
 */
export async function getPasswordPolicy() {
  const response = await fetch(`${API_BASE_URL}/api/auth/password-policy`);
  if (!response.ok) {
    throw new Error(`HTTP ${response.status}`);
  }
  const json = await response.json();
  return json && json.data ? json.data : json;
}

/**
 * Khôi phục mật khẩu mới bằng token xác nhận
 * Giữ nguyên fetch trực tiếp do gọi khi chưa đăng nhập
 */
export async function resetPasswordWithToken(token, newPassword) {
  const response = await fetch(`${API_BASE_URL}/api/auth/reset-password`, {
    method: 'PUT',
    headers: {
      'Content-Type': 'application/json',
    },
    body: JSON.stringify({ token, newPassword }),
  });

  if (!response.ok) {
    const error = await response
      .json()
      .catch(() => ({ message: 'Đổi mật khẩu thất bại' }));
    throw new Error(error.message || `HTTP ${response.status}`);
  }
}
