// PHỤ TRÁCH: Task 8. Task 1–7 dùng client này, truyền cùng idempotencyKey khi retry mutation.
import { createHttpClient, HttpError } from './httpClient.js';
import { getAccessToken, clearSession, setSession, setCookieSession } from './session.js';
export { HttpError } from './httpClient.js';
const apiBase = import.meta.env.VITE_API_BASE_URL || '/api/v1';
export const request = createHttpClient({
  baseUrl: apiBase,
  getToken: getAccessToken,
  onUnauthorized: clearSession,
  credentials: 'same-origin',
});
// Adapter cho LoginPage của Task 1; không sinh session hoặc user demo.
export async function login(username, password, options = {}) {
  const session = await request('/auth/login', { ...options, method: 'POST', body: { username, password }, auth: false });
  setSession(session);
  return session.actor;
}
export async function restoreSession() {
  try {
    const actor = await request('/auth/me', { method: 'GET', auth: false });
    if (actor && Array.isArray(actor.roles) && Array.isArray(actor.permissions)) {
      setCookieSession(actor, new Date(Date.now() + 14 * 60 * 1000).toISOString());
      return true;
    }
    return false;
  } catch {
    return false;
  }
}
export async function logout(options = {}) {
  try { await request('/auth/logout', { idempotencyKey: crypto.randomUUID(), ...options, method: 'POST', body: {} }); }
  finally { clearSession(); }
}
// Đăng ký Gmail / xác minh / quên mật khẩu (endpoint public, không gắn bearer).
export function registerAccount(email, displayName, password) {
  return request('/auth/register', { method: 'POST', body: { email, displayName, password }, auth: false });
}
export function resendVerification(email) {
  return request('/auth/resend-verification', { method: 'POST', body: { email }, auth: false });
}
export function verifyEmail(token) {
  return request('/auth/verify-email', { method: 'POST', body: { token }, auth: false });
}
export function forgotPassword(email) {
  return request('/auth/forgot-password', { method: 'POST', body: { email }, auth: false });
}
export function resetPassword(token, newPassword) {
  return request('/auth/reset-password', { method: 'POST', body: { token, newPassword }, auth: false });
}
// Ảnh trang đăng nhập: GET public; đổi/xóa cần ADMIN (bearer hoặc cookie + CSRF header).
export function getLoginAppearance() {
  return request('/auth/login-appearance', { method: 'GET', auth: false });
}
export function setLoginAppearanceUrl(imageUrl) {
  return request('/auth/login-appearance', { method: 'PUT', body: { imageUrl } });
}
export function clearLoginAppearance() {
  return request('/auth/login-appearance', { method: 'DELETE' });
}
export async function uploadLoginAppearance(file) {
  const form = new FormData();
  form.append('file', file);
  const headers = new Headers({ Accept: 'application/json', 'X-TMC-CSRF': '1', 'X-Request-Id': crypto.randomUUID() });
  const token = getAccessToken();
  if (token) headers.set('Authorization', `Bearer ${token}`);
  const response = await fetch(`${apiBase.replace(/\/+$/, '')}/auth/login-appearance/image`, {
    method: 'POST', headers, body: form, credentials: 'same-origin', cache: 'no-store',
  });
  const data = await response.json().catch(() => null);
  if (!response.ok) {
    throw new HttpError({
      code: data?.code || 'INVALID_RESPONSE',
      message: data?.message || 'Không tải được ảnh đăng nhập.',
      requestId: data?.requestId || headers.get('X-Request-Id'),
      retryable: Boolean(data?.retryable), status: response.status,
    });
  }
  return data;
}
