// PHỤ TRÁCH: Task 1.
// VAI TRÒ: View — Danh sách nhân viên, tạo mới, cập nhật phiên bản theo CONTRACT-V1.md §4.

import React, { useState, useEffect, useRef } from 'react';
import { getSession } from '../session.js';
import { request } from '../api.js';
import { Button } from '../components/ui/button.jsx';
import { Badge } from '../components/ui/badge.jsx';
import { Input } from '../components/ui/input.jsx';
import { Label } from '../components/ui/label.jsx';
import { factoryLabel, mergeFactoryOptions, normalizeFactories } from '../lib/factories.js';
import { filterEmployeesBySearch, pageRange } from '../lib/pagination.js';

function listEmployeesApi(factoryId, page = 0, size = 20, signal) {
  const params = new URLSearchParams({ page, size });
  if (factoryId) params.set('factoryId', factoryId);
  return request(`/employees?${params}`, { signal });
}
const getEmployeeApi = (id) => request(`/employees/${encodeURIComponent(id)}`);
const createEmployeeApi = (data, idempotencyKey) =>
  request('/employees', { method: 'POST', body: data, idempotencyKey });
const updateEmployeeApi = (id, data) =>
  request(`/employees/${encodeURIComponent(id)}`, { method: 'PUT', body: data });

// UUID là chi tiết kỹ thuật phụ: hiển thị rút gọn, đầy đủ ở tooltip (title).
const shortId = (value) => {
  const text = value == null ? '' : String(value);
  return text.length > 13 ? `${text.slice(0, 8)}…` : text;
};

function initials(name) {
  if (!name) return 'NV';
  const parts = name.trim().split(/\s+/);
  return (parts[0][0] + (parts[parts.length - 1]?.[0] || '')).toUpperCase();
}

export default function EmployeePage() {
  const listRequest = useRef(null);
  const createAttempt = useRef(null);
  const [employees, setEmployees] = useState([]);
  const [totalElements, setTotalElements] = useState(0);
  const [page, setPage] = useState(0);
  const [size] = useState(20);
  const [selectedEmployee, setSelectedEmployee] = useState(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [showForm, setShowForm] = useState(false);
  const [filterFactoryId, setFilterFactoryId] = useState('');
  const [searchQuery, setSearchQuery] = useState('');
  const [factories, setFactories] = useState([]);

  const [form, setForm] = useState({
    employeeCode: '',
    displayName: '',
    factoryId: '',
    departmentId: '',
    active: true,
  });
  const [formLoading, setFormLoading] = useState(false);
  const [formError, setFormError] = useState('');

  const session = getSession();
  const actor = session?.actor;
  const canManage = !actor?.roles?.includes('AUDITOR') && actor?.permissions?.includes('employee.manage');

  async function fetchEmployees(factoryId, p = 0) {
    listRequest.current?.abort();
    const controller = new AbortController();
    listRequest.current = controller;
    setLoading(true);
    setError('');
    setSelectedEmployee(null);
    try {
      const pageResult = await listEmployeesApi(factoryId || '', p, size, controller.signal);
      if (controller.signal.aborted) return;
      setEmployees(pageResult.items || []);
      setTotalElements(pageResult.totalElements || 0);
      setPage(pageResult.page || 0);
    } catch (err) {
      if (!controller.signal.aborted) setError(err.message || 'Không thể tải danh sách nhân viên.');
    } finally {
      if (listRequest.current === controller) setLoading(false);
    }
  }

  useEffect(() => {
    fetchEmployees('');
    return () => listRequest.current?.abort();
  }, []);

  // Tên nhà máy từ API (chỉ ADMIN/AUDITOR đọc được /admin/factories);
  // vai trò khác dùng factoryIds trong phiên, nhãn dự phòng theo mã.
  useEffect(() => {
    const roles = getSession()?.actor?.roles || [];
    if (!roles.includes('ADMIN') && !roles.includes('AUDITOR')) return undefined;
    const controller = new AbortController();
    request('/admin/factories', { signal: controller.signal })
      .then((data) => setFactories(normalizeFactories(data)))
      .catch(() => { /* giữ nhãn dự phòng theo factoryId */ });
    return () => controller.abort();
  }, []);

  async function handleViewDetail(id) {
    try {
      const data = await getEmployeeApi(id);
      setSelectedEmployee(data);
    } catch (err) {
      setError(err.message || 'Không thể tải thông tin nhân viên.');
    }
  }

  async function handleToggleActive(emp) {
    if (!window.confirm(`Xác nhận đổi trạng thái của nhân viên "${emp.displayName}"?`)) return;
    try {
      await updateEmployeeApi(emp.id, {
        employeeCode: emp.employeeCode,
        displayName: emp.displayName,
        factoryId: emp.factoryId,
        departmentId: emp.departmentId,
        active: !emp.active,
        version: emp.version,
      });
      await fetchEmployees(filterFactoryId, page);
      if (selectedEmployee?.id === emp.id) {
        setSelectedEmployee({ ...selectedEmployee, active: !emp.active, version: emp.version + 1 });
      }
    } catch (err) {
      setError(err.message || 'Không thể cập nhật trạng thái nhân viên.');
    }
  }

  async function handleCreateSubmit(e) {
    e.preventDefault();
    setFormLoading(true);
    setFormError('');
    try {
      const payload = { ...form, departmentId: form.departmentId.trim() || null };
      const fingerprint = JSON.stringify(payload);
      if (createAttempt.current?.fingerprint !== fingerprint) {
        createAttempt.current = { fingerprint, key: crypto.randomUUID() };
      }
      await createEmployeeApi(payload, createAttempt.current.key);
      createAttempt.current = null;
      setShowForm(false);
      setForm({ employeeCode: '', displayName: '', factoryId: '', departmentId: '', active: true });
      await fetchEmployees(filterFactoryId, 0);
    } catch (err) {
      setFormError(err.message || 'Không thể tạo nhân viên.');
    } finally {
      setFormLoading(false);
    }
  }

  const factoryOptions = mergeFactoryOptions(factories, actor?.factoryIds || []);
  const visibleEmployees = filterEmployeesBySearch(employees, searchQuery);
  const range = pageRange(page, size, totalElements, employees.length);

  return (
    <section>
      <div className="module-heading">
        <div>
          <span className="module-label">Quản lý nhân sự</span>
          <h1>Hồ sơ nhân viên</h1>
          <p>Tổng số trong phạm vi: <strong>{totalElements}</strong> nhân viên · Đang xem {range.from}–{range.to} · Trang {page + 1}/{range.totalPages}</p>
        </div>
        {canManage && (
          <Button variant="default" className="tmc-btn-primary" onClick={() => setShowForm(true)}>
            + Thêm nhân viên
          </Button>
        )}
      </div>

      <div className="tmc-toolbar">
        <Input
          type="search"
          placeholder="Tìm theo tên hoặc mã nhân viên…"
          aria-label="Tìm theo tên hoặc mã nhân viên"
          value={searchQuery}
          onChange={(e) => setSearchQuery(e.target.value)}
        />
        <select
          aria-label="Lọc theo nhà máy"
          value={filterFactoryId}
          onChange={(e) => { setFilterFactoryId(e.target.value); fetchEmployees(e.target.value, 0); }}
        >
          <option value="">Tất cả nhà máy</option>
          {factoryOptions.map((f) => (
            <option key={f.id} value={f.id}>{factoryLabel(f.id, factoryOptions)}</option>
          ))}
        </select>
        {(filterFactoryId || searchQuery) && (
          <Button variant="ghost"
            className="tmc-btn-ghost"
            onClick={() => { setFilterFactoryId(''); setSearchQuery(''); fetchEmployees('', 0); }}
          >
            Xóa lọc
          </Button>
        )}
      </div>
      {searchQuery.trim() && (
        <p className="gs-hint" role="status">
          API chưa hỗ trợ tìm theo tên/mã nên kết quả đang lọc trong trang hiện tại
          ({visibleEmployees.length}/{employees.length} dòng của trang {page + 1});
          dùng nút Trước/Sau để xem các trang còn lại.
        </p>
      )}

      {error && <div className="notice error" role="alert">{error}</div>}

      {showForm && (
        <div className="tmc-modal-backdrop" role="dialog" aria-modal="true" aria-labelledby="create-emp-title">
          <div className="tmc-modal">
            <span className="module-label">Tạo mới</span>
            <h3 id="create-emp-title">Thêm nhân viên mới</h3>
            {formError && <div className="notice error" role="alert">{formError}</div>}
            <form onSubmit={handleCreateSubmit} className="tmc-form-grid">
              <div className="tmc-field">
                <Label htmlFor="emp-code">Mã nhân viên (*)</Label>
                <Input
                  id="emp-code"
                  type="text"
                  required
                  placeholder="VD: EMP-2026-001"
                  value={form.employeeCode}
                  onChange={(e) => setForm({ ...form, employeeCode: e.target.value })}
                />
              </div>
              <div className="tmc-field">
                <Label htmlFor="emp-name">Họ và tên (*)</Label>
                <Input
                  id="emp-name"
                  type="text"
                  required
                  placeholder="Nguyễn Văn A"
                  value={form.displayName}
                  onChange={(e) => setForm({ ...form, displayName: e.target.value })}
                />
              </div>
              <div className="tmc-field">
                <Label htmlFor="emp-factory">Nhà máy (*)</Label>
                <select
                  id="emp-factory"
                  required
                  value={form.factoryId}
                  onChange={(e) => setForm({ ...form, factoryId: e.target.value })}
                >
                  <option value="">Chọn nhà máy</option>
                  {factoryOptions.map((f) => (
                    <option key={f.id} value={f.id}>{factoryLabel(f.id, factoryOptions)}</option>
                  ))}
                </select>
              </div>
              <div className="tmc-field">
                <Label htmlFor="emp-dept">Mã phòng ban (UUID, tùy chọn)</Label>
                <Input
                  id="emp-dept"
                  type="text"
                  value={form.departmentId}
                  onChange={(e) => setForm({ ...form, departmentId: e.target.value })}
                />
              </div>
              <div className="tmc-modal-actions">
                <Button variant="outline" type="button" className="tmc-btn-secondary" onClick={() => setShowForm(false)}>
                  Hủy
                </Button>
                <Button variant="default" type="submit" className="tmc-btn-primary" disabled={formLoading}>
                  {formLoading ? 'Đang lưu…' : 'Lưu nhân viên'}
                </Button>
              </div>
            </form>
          </div>
        </div>
      )}

      {loading ? (
        <div className="tmc-card" role="status">Đang tải danh sách nhân viên…</div>
      ) : (
        <div className="data-table-scroll">
          <table>
            <thead>
              <tr>
                <th>Nhân viên</th>
                <th>Mã NV</th>
                <th>Nhà máy</th>
                <th>Phòng ban</th>
                <th>Trạng thái</th>
                <th>Version</th>
                <th>Thao tác</th>
              </tr>
            </thead>
            <tbody>
              {visibleEmployees.length === 0 ? (
                <tr>
                  <td colSpan={7} className="td-empty">{searchQuery.trim() ? 'Không có nhân viên khớp tìm kiếm trong trang này.' : 'Không tìm thấy nhân viên nào trong phạm vi.'}</td>
                </tr>
              ) : (
                visibleEmployees.map((emp) => (
                  <tr key={emp.id}>
                    <td>
                      <div className="emp-cell">
                        <span className="emp-avatar">{initials(emp.displayName)}</span>
                        <strong>{emp.displayName}</strong>
                      </div>
                    </td>
                    <td className="mono" title={emp.id}>{emp.employeeCode}</td>
                    <td title={emp.factoryId}>{factoryLabel(emp.factoryId, factoryOptions)}</td>
                    <td title={emp.departmentId || undefined}>{emp.departmentName || (emp.departmentId ? shortId(emp.departmentId) : '—')}</td>
                    <td>
                      <Badge variant={emp.active ? 'signal' : 'destructive'} className={`tmc-badge ${emp.active ? 'tmc-badge--success' : 'tmc-badge--danger'}`}>
                        {emp.active ? 'Đang hoạt động' : 'Đã nghỉ'}
                      </Badge>
                    </td>
                    <td><Badge variant="secondary" className="tmc-badge tmc-badge--neutral">v{emp.version}</Badge></td>
                    <td>
                      <Button variant="ghost" className="tmc-btn-ghost" onClick={() => handleViewDetail(emp.id)}>
                        Chi tiết
                      </Button>
                      {canManage && (
                        <Button variant={emp.active ? 'destructive' : 'signal'} className="tmc-btn-danger-ghost" onClick={() => handleToggleActive(emp)}>
                          {emp.active ? 'Hủy kích hoạt' : 'Kích hoạt'}
                        </Button>
                      )}
                    </td>
                  </tr>
                ))
              )}
            </tbody>
          </table>
        </div>
      )}

      <div className="t4-pager" aria-label="Phân trang nhân sự">
        <span>Hiển thị {range.from}–{range.to} / {totalElements} nhân viên · Trang {page + 1}/{range.totalPages}</span>
        <Button type="button" variant="outline" size="sm" disabled={loading || page === 0}
          onClick={() => fetchEmployees(filterFactoryId, page - 1)}>Trước</Button>
        <Button type="button" variant="outline" size="sm" disabled={loading || page + 1 >= range.totalPages}
          onClick={() => fetchEmployees(filterFactoryId, page + 1)}>Sau</Button>
      </div>

      {selectedEmployee && (
        <div className="tmc-card" style={{ marginTop: 18 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 12 }}>
            <div>
              <span className="module-label">Chi tiết hồ sơ</span>
              <h3>{selectedEmployee.displayName} ({selectedEmployee.employeeCode})</h3>
            </div>
            <Button variant="outline" className="tmc-btn-secondary" onClick={() => setSelectedEmployee(null)}>Đóng</Button>
          </div>
          <div className="tmc-detail-grid">
            <div className="tmc-detail-item"><span>Mã nhân viên</span><strong>{selectedEmployee.employeeCode}</strong><small className="mono" title={selectedEmployee.id}>ID kỹ thuật: {shortId(selectedEmployee.id)}</small></div>
            <div className="tmc-detail-item"><span>Nhà máy</span><strong title={selectedEmployee.factoryId}>{factoryLabel(selectedEmployee.factoryId, factoryOptions)}</strong></div>
            <div className="tmc-detail-item"><span>Phòng ban</span><strong title={selectedEmployee.departmentId || undefined}>{selectedEmployee.departmentName || (selectedEmployee.departmentId ? shortId(selectedEmployee.departmentId) : 'Chưa gán')}</strong></div>
            <div className="tmc-detail-item"><span>Trạng thái</span><strong>{selectedEmployee.active ? 'Đang hoạt động' : 'Ngừng hoạt động'}</strong></div>
            <div className="tmc-detail-item"><span>Phiên bản</span><strong>v{selectedEmployee.version}</strong></div>
            <div className="tmc-detail-item"><span>Cập nhật lúc</span><strong className="mono">{selectedEmployee.updatedAt}</strong></div>
          </div>
        </div>
      )}
    </section>
  );
}
