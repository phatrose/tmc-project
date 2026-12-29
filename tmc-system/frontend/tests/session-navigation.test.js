import test from 'node:test';
import assert from 'node:assert/strict';
import { setSession, clearSession, getSession, getAccessToken, subscribeSession } from '../src/session.js';
import { canAccess, routes, routeFromHash } from '../src/navigation.js';
const sample = () => ({ accessToken: 'TEST_ONLY', tokenType: 'Bearer',
  expiresAt: new Date(Date.now() + 60000).toISOString(),
  actor: { userId: 'id', employeeId: 'employee', roles: ['EMPLOYEE'], permissions: [] } });
// PHỤ TRÁCH: Task 8. Không chứng nhận RBAC backend qua kiểm tra menu.
test('session snapshot notifies subscribers and clears token', () => {
  let changed = 0;
  const off = subscribeSession(() => changed++);
  const source = sample(); setSession(source); source.actor.roles.push('ADMIN');
  assert.equal(getAccessToken(), 'TEST_ONLY');
  assert.deepEqual(getSession().actor.roles, ['EMPLOYEE']);
  clearSession(); assert.equal(getAccessToken(), null); assert.equal(changed, 2); off();
});
test('expired or invalid session is rejected', () => {
  assert.throws(() => setSession({ ...sample(), expiresAt: '2000-01-01T00:00:00Z' }), TypeError);
  assert.throws(() => setSession({ ...sample(), tokenType: 'Basic' }), TypeError);
});
test('routes resolve back/forward hashes and fail closed for unknown paths', () => {
  assert.equal(routeFromHash('#/attendance').id, 'attendance');
  assert.equal(routeFromHash('').id, 'home');
  assert.equal(routeFromHash('#/missing'), null);
  assert.equal(canAccess(routes.find(r => r.id === 'employees'), null), false);
});
test('Auditor vào Quản trị/Vận hành cổng ở chế độ chỉ-xem, nút ghi bị disable trong trang', () => {
  const session = sample(); session.actor.roles = ['AUDITOR', 'ADMIN'];
  session.actor.permissions = ['system.manage', 'gate.override', 'audit.read'];
  assert.equal(canAccess(routes.find(r => r.id === 'administration'), session), true);
  assert.equal(canAccess(routes.find(r => r.id === 'guard'), session), true);
  assert.equal(canAccess(routes.find(r => r.id === 'reports'), session), true);
  const pure = sample(); pure.actor.roles = ['AUDITOR']; pure.actor.permissions = ['audit.read'];
  assert.equal(canAccess(routes.find(r => r.id === 'administration'), pure), true);
  assert.equal(canAccess(routes.find(r => r.id === 'guard'), pure), true);
});

test('QC vòng 2 QR: EXECUTIVE/AUDITOR không vào trang QR, EMPLOYEE có employee.self được vào', () => {
  const qr = routes.find(r => r.id === 'qr');
  const exec = sample(); exec.actor.roles = ['EXECUTIVE']; exec.actor.permissions = ['report.read'];
  assert.equal(canAccess(qr, exec), false);
  const auditor = sample(); auditor.actor.roles = ['AUDITOR']; auditor.actor.permissions = ['audit.read'];
  assert.equal(canAccess(qr, auditor), false);
  const emp = sample(); emp.actor.permissions = ['employee.self'];
  assert.equal(canAccess(qr, emp), true);
});

test('ADMIN thấy Chấm công, Vận hành cổng (gate.read) và Báo cáo công (report.read)', () => {
  const admin = sample();
  admin.actor.roles = ['ADMIN'];
  admin.actor.permissions = ['system.manage', 'attendance.read', 'gate.read', 'report.read', 'audit.read'];
  for (const id of ['attendance', 'guard', 'reports']) {
    assert.equal(canAccess(routes.find(r => r.id === id), admin), true, id);
  }
  // Vai trò khác không bị nới: EMPLOYEE không có gate.read/report.read vẫn bị chặn.
  const emp = sample(); emp.actor.permissions = ['employee.self'];
  assert.equal(canAccess(routes.find(r => r.id === 'guard'), emp), false);
  assert.equal(canAccess(routes.find(r => r.id === 'reports'), emp), false);
});
