import React, { useState, useEffect } from 'react';
import { request } from '../api.js';
import { createAdminApi } from './adminApi.js';
import { Button } from '../components/ui/button.jsx';
import { Badge } from '../components/ui/badge.jsx';
import { Input } from '../components/ui/input.jsx';
import { Label } from '../components/ui/label.jsx';
import { connectionLabel, deviceEffectiveStatus, formatHeartbeat, gateConnectionStatus, gateLastHeartbeat, summarizeGates } from '../lib/deviceStatus.js';
import { factoryLabel, mergeFactoryOptions, normalizeFactories } from '../lib/factories.js';

const adminApi = createAdminApi(request);

// UUID chỉ là chi tiết kỹ thuật: hiển thị rút gọn, bản đầy đủ ở tooltip (title).
// Tên/mã nghiệp vụ (tên cổng, turnstileApiId, tên thiết bị...) luôn ưu tiên.
const shortId = (value) => {
  const text = value == null ? '' : String(value);
  return text.length > 13 ? `${text.slice(0, 8)}…` : text;
};

/**
 * PHỤ TRÁCH: Task 5.
 * VAI TRÒ: View Quản trị hệ thống (Nhà máy, Cổng, Ca làm việc, Cấu hình, Giám sát, DSR và Lưu trữ).
 */
export default function AdministrationPage({ session } = {}) {
  const [activeTab, setActiveTab] = useState('gates');
  const [selectedFactory, setSelectedFactory] = useState('ALL');
  const [notification, setNotification] = useState(null);
  const [loadError, setLoadError] = useState('');
  const [resourceErrors, setResourceErrors] = useState({});
  const [loading, setLoading] = useState(false);

  const roles = session?.actor?.roles || [];
  const canMutate = roles.includes('ADMIN') && !roles.includes('AUDITOR');

  const [gates, setGates] = useState([]);
  const [shifts, setShifts] = useState([]);
  const [holidays, setHolidays] = useState([]);
  const [configs, setConfigs] = useState([]);
  const [devices, setDevices] = useState([]);
  const [dsrList, setDsrList] = useState([]);
  const [factories, setFactories] = useState([]);

  useEffect(() => {
    if (!session) return undefined;
    const controller = new AbortController();
    setLoading(true);
    setLoadError('');
    // Từng tài nguyên lỗi riêng: hiện lỗi của phần đó, không kéo mọi số về 0.
    Promise.allSettled([
      adminApi.listGates({ signal: controller.signal }),
      adminApi.listShifts({ signal: controller.signal }),
      adminApi.listHolidays({ signal: controller.signal }),
      adminApi.listConfigurations({ signal: controller.signal }),
      adminApi.listDevices({ signal: controller.signal }),
      adminApi.listDsr({ signal: controller.signal }),
      adminApi.listFactories({ signal: controller.signal }),
    ])
      .then((results) => {
        const keys = ['gates', 'shifts', 'holidays', 'configs', 'devices', 'dsr', 'factories'];
        const errors = {};
        const values = results.map((res, i) => {
          if (res.status === 'fulfilled') return res.value;
          if (res.reason?.name !== 'AbortError') {
            errors[keys[i]] = res.reason?.message || 'Không tải được dữ liệu.';
          }
          return null;
        });
        const [liveGates, liveShifts, liveHolidays, liveConfigs, liveDevices, liveDsr, liveFactories] = values;
        setResourceErrors(errors);
        setLoadError(Object.keys(errors).length
          ? `Không tải được: ${Object.entries(errors).map(([k, v]) => `${k} (${v})`).join(' · ')}`
          : '');
        if (liveGates) setGates(Array.isArray(liveGates) ? liveGates : []);
        if (liveShifts) setShifts(Array.isArray(liveShifts) ? liveShifts : []);
        if (liveHolidays) setHolidays(Array.isArray(liveHolidays) ? liveHolidays : []);
        if (liveConfigs) setConfigs(
          Array.isArray(liveConfigs)
            ? liveConfigs.map((c) => ({
                key: c.key,
                value: c.value,
                category: c.category || 'SYSTEM',
                desc: c.description || c.desc || '',
              }))
            : []
        );
        if (liveDevices) setDevices(Array.isArray(liveDevices) ? liveDevices : []);
        if (liveDsr) setDsrList(Array.isArray(liveDsr) ? liveDsr : []);
        if (liveFactories) setFactories(normalizeFactories(liveFactories));
      })
      .finally(() => setLoading(false));
    return () => controller.abort();
  }, [session]);

  const [newGate, setNewGate] = useState({
    id: '',
    factoryId: '',
    edgeId: '',
    name: '',
    direction: 'IN',
    turnstileApiId: ''
  });
  const [showAddGateModal, setShowAddGateModal] = useState(false);
  const [newDsr, setNewDsr] = useState({ employeeId: '', requestType: 'ACCESS', reason: '' });

  const showToast = (msg) => {
    setNotification(msg);
    setTimeout(() => setNotification(null), 4000);
  };

  const handleToggleGateStatus = async (gateId) => {
    const current = gates.find((g) => g.id === gateId);
    if (!current) return;
    const nextStatus = current.status === 'ACTIVE' ? 'MAINTENANCE' : current.status === 'MAINTENANCE' ? 'INACTIVE' : 'ACTIVE';
    try {
      const updated = await adminApi.updateGateStatus(gateId, nextStatus);
      setGates((prev) => prev.map((g) => (g.id === gateId ? updated : g)));
      showToast(`Đã cập nhật trạng thái cổng ${current.name || current.turnstileApiId || shortId(gateId)} sang ${updated.status}`);
    } catch (err) {
      showToast(`Lỗi cập nhật cổng ${current.name || current.turnstileApiId || shortId(gateId)}: ${err?.message || 'không thể lưu'}`);
    }
  };

  const handleAddGate = async (e) => {
    e.preventDefault();
    if (!newGate.id || !newGate.turnstileApiId) return;
    try {
      const created = await adminApi.registerGate(newGate);
      setGates((prev) => [...prev, created]);
      setShowAddGateModal(false);
      setNewGate({ id: '', factoryId: '', edgeId: '', name: '', direction: 'IN', turnstileApiId: '' });
      showToast(`Đăng ký cổng mới ${created.name || created.turnstileApiId || shortId(created.id)} thành công!`);
    } catch (err) {
      showToast(`Không thể đăng ký cổng: ${err?.message || 'lỗi dữ liệu'}`);
    }
  };

  const handleSaveConfigs = async () => {
    try {
      const updated = await Promise.all(configs.map((c) => adminApi.updateConfiguration(c.key, c.value)));
      setConfigs(
        updated.map((c) => ({
          key: c.key,
          value: c.value,
          category: c.category || 'SYSTEM',
          desc: c.description || c.desc || '',
        }))
      );
      showToast('Đã lưu toàn bộ cấu hình lên Central Backend.');
    } catch (err) {
      showToast(`Không thể lưu cấu hình: ${err?.message || 'lỗi hệ thống'}`);
    }
  };

  const handleAddDsr = async (e) => {
    e.preventDefault();
    if (!newDsr.employeeId) return;
    try {
      const created = await adminApi.submitDsr(
        {
          employeeId: newDsr.employeeId.trim(),
          requestType: newDsr.requestType,
          reason: newDsr.reason.trim() || 'Yêu cầu của người lao động',
        },
        crypto.randomUUID()
      );
      setDsrList((prev) => [created, ...prev]);
      setNewDsr({ employeeId: '', requestType: 'ACCESS', reason: '' });
      showToast(`Đã tiếp nhận yêu cầu DSR ${shortId(created.id)}`);
    } catch (err) {
      showToast(`Không thể tạo yêu cầu DSR: ${err?.message || 'lỗi hệ thống'}`);
    }
  };

  const handleProcessDsr = async (id, newStatus) => {
    try {
      const updated = await adminApi.processDsr(id, newStatus);
      setDsrList((prev) => prev.map((item) => (item.id === id ? updated : item)));
      showToast(`Đã cập nhật yêu cầu DSR ${shortId(id)} sang ${updated.status}`);
    } catch (err) {
      showToast(`Không thể cập nhật DSR ${shortId(id)}: ${err?.message || 'lỗi hệ thống'}`);
    }
  };

  const factoryOptions = mergeFactoryOptions(factories, [
    ...gates.map((g) => g.factoryId),
    ...shifts.map((s) => s.factoryId),
  ]);
  const filteredGates = selectedFactory === 'ALL' ? gates : gates.filter((g) => g.factoryId === selectedFactory);
  const edgeNodes = devices.filter((d) => d.deviceType === 'EDGE_NODE');
  const onlineEdgeNodes = edgeNodes.filter((d) => deviceEffectiveStatus(d) === 'ONLINE').length;
  const gateSummary = summarizeGates(gates, resourceErrors.devices ? null : devices);

  return (
    <section>
      <div className="module-heading">
        <div>
          <span className="module-label">Quản trị hệ thống</span>
          <h1>Nhà máy, Cổng, Ca & Vận hành</h1>
          <p>Quản lý hạ tầng cổng kiểm soát, ca làm việc, cấu hình tích hợp, giám sát thiết bị và chính sách dữ liệu.</p>
        </div>
        <Badge variant={loadError ? 'destructive' : 'signal'} className={`tmc-badge ${loadError ? 'tmc-badge--danger' : 'tmc-badge--success'}`}>
          {loading ? 'Đang tải…' : loadError ? 'Lỗi một phần dữ liệu' : canMutate ? 'Đã kết nối API' : 'Chỉ xem (Auditor)'}
        </Badge>
      </div>

      {loadError && (
        <div role="alert" className="notice" style={{ borderColor: 'var(--danger-border)', color: 'var(--danger-ink)' }}>
          {loadError}
        </div>
      )}

      {notification && (
        <div className="notice" style={{ background: 'var(--accent-soft)', borderColor: '#b3e3db', color: 'var(--accent-ink)' }}>
          {notification}
        </div>
      )}

      <div className="tmc-tabs" role="tablist" aria-label="Phân mục quản trị">
        {[
          { id: 'gates', label: 'Nhà máy & cổng' },
          { id: 'shifts', label: 'Ca làm & ngày lễ' },
          { id: 'configs', label: 'Cấu hình' },
          { id: 'monitoring', label: 'Thiết bị' },
          { id: 'dsr_retention', label: 'Dữ liệu & lưu trữ' }
        ].map((tab) => (
          <button
            key={tab.id}
            role="tab"
            aria-selected={activeTab === tab.id}
            aria-pressed={activeTab === tab.id}
            onClick={() => setActiveTab(tab.id)}
          >
            {tab.label}
          </button>
        ))}
      </div>

      {activeTab === 'gates' && (
        <div className="tmc-card">
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 12, marginBottom: 16 }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
              <Label htmlFor="admin-factory" style={{ fontSize: 13.5, fontWeight: 600 }}>Nhà máy:</Label>
              <select id="admin-factory" value={selectedFactory} onChange={(e) => setSelectedFactory(e.target.value)}>
                <option value="ALL">Tất cả nhà máy</option>
                {factoryOptions.map((f) => (
                  <option key={f.id} value={f.id}>{factoryLabel(f.id, factoryOptions)}</option>
                ))}
              </select>
            </div>
            {canMutate && (
              <Button variant="default" className="tmc-btn-primary" onClick={() => setShowAddGateModal(true)}>
                + Đăng ký cổng mới
              </Button>
            )}
          </div>

          <div className="data-table-scroll">
            <table>
              <thead>
                <tr>
                  <th>Mã cổng</th>
                  <th>Tên cổng</th>
                  <th>Nhà máy</th>
                  <th>Trạm Edge</th>
                  <th>Hướng</th>
                  <th>Turnstile API ID</th>
                  <th>Cấu hình</th>
                  <th>Kết nối thật</th>
                  <th>Thao tác</th>
                </tr>
              </thead>
              <tbody>
                {filteredGates.map((gate) => (
                  <tr key={gate.id}>
                    <td className="mono" title={gate.id}><strong>{gate.turnstileApiId || shortId(gate.id)}</strong></td>
                    <td title={gate.id}>{gate.name}</td>
                    <td><Badge variant="secondary" className="tmc-badge tmc-badge--neutral" title={gate.factoryId}>{factoryLabel(gate.factoryId, factoryOptions)}</Badge></td>
                    <td className="mono" title={gate.edgeId}>{shortId(gate.edgeId)}</td>
                    <td>
                      <Badge variant={gate.direction === 'IN' ? 'default' : 'warning'} className={`tmc-badge ${gate.direction === 'IN' ? 'tmc-badge--accent' : 'tmc-badge--warning'}`}>
                        {gate.direction === 'IN' ? 'VÀO (IN)' : 'RA (OUT)'}
                      </Badge>
                    </td>
                    <td className="mono">{gate.turnstileApiId}</td>
                    <td>
                      <Badge variant={gate.status === 'ACTIVE' ? 'signal' : gate.status === 'MAINTENANCE' ? 'warning' : 'secondary'} className={`tmc-badge ${gate.status === 'ACTIVE' ? 'tmc-badge--success' : gate.status === 'MAINTENANCE' ? 'tmc-badge--warning' : 'tmc-badge--neutral'}`}>
                        {gate.status === 'ACTIVE' ? 'Hoạt động' : gate.status === 'MAINTENANCE' ? 'Bảo trì' : 'Tạm dừng'}
                      </Badge>
                    </td>
                    <td>
                      {(() => { const connection = gateConnectionStatus(gate, resourceErrors.devices ? null : devices); return (
                        <Badge variant={connection === 'ONLINE' ? 'signal' : connection === 'WARNING' || connection === 'MAINTENANCE' ? 'warning' : connection === 'ERROR' ? 'destructive' : 'secondary'} title={formatHeartbeat(gateLastHeartbeat(gate, resourceErrors.devices ? null : devices))}>
                          {connectionLabel(connection)}
                        </Badge> ); })()}
                    </td>
                    <td>
                      <Button variant="ghost" className="tmc-btn-ghost" disabled={!canMutate}
                        title={canMutate ? undefined : 'Chế độ chỉ xem (Auditor) — không đổi được trạng thái cổng'}
                        onClick={() => handleToggleGateStatus(gate.id)}>
                        Đổi trạng thái
                      </Button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>

          {showAddGateModal && (
            <div className="tmc-modal-backdrop" role="dialog" aria-modal="true">
              <div className="tmc-modal">
                <span className="module-label">Đăng ký thiết bị</span>
                <h3>Thêm cổng / Turnstile mới</h3>
                <form onSubmit={handleAddGate} className="tmc-form-grid">
                  <div className="tmc-field">
                    <Label>Mã cổng (Gate ID)</Label>
                    <Input placeholder="VD: 00000000-0000-4000-8000-000000000016" value={newGate.id} onChange={(e) => setNewGate({ ...newGate, id: e.target.value })} required />
                  </div>
                  <div className="tmc-field">
                    <Label>Tên cổng</Label>
                    <Input placeholder="VD: Cổng kho vật tư 1" value={newGate.name} onChange={(e) => setNewGate({ ...newGate, name: e.target.value })} required />
                  </div>
                  <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 10 }}>
                    <div className="tmc-field">
                      <Label>Nhà máy</Label>
                      <select
                        value={newGate.factoryId}
                        required
                        onChange={(e) => {
                          const factoryId = e.target.value;
                          const edge = devices.find((d) => d.deviceType === 'EDGE_NODE' && d.factoryId === factoryId);
                          setNewGate({ ...newGate, factoryId, edgeId: edge?.deviceId || '' });
                        }}
                      >
                        <option value="">Chọn nhà máy</option>
                        {factoryOptions.map((f) => (
                          <option key={f.id} value={f.id}>{factoryLabel(f.id, factoryOptions)}</option>
                        ))}
                      </select>
                    </div>
                    <div className="tmc-field">
                      <Label>Hướng</Label>
                      <select value={newGate.direction} onChange={(e) => setNewGate({ ...newGate, direction: e.target.value })}>
                        <option value="IN">VÀO (IN)</option>
                        <option value="OUT">RA (OUT)</option>
                      </select>
                    </div>
                  </div>
                  <div className="tmc-field">
                    <Label>Mã trạm Edge (UUID)</Label>
                    <Input placeholder="Tự điền theo nhà máy nếu đã có Edge, hoặc nhập tay" value={newGate.edgeId} onChange={(e) => setNewGate({ ...newGate, edgeId: e.target.value })} required />
                  </div>
                  <div className="tmc-field">
                    <Label>Turnstile API ID (duy nhất)</Label>
                    <Input placeholder="VD: TURNSTILE-BD-03-IN" value={newGate.turnstileApiId} onChange={(e) => setNewGate({ ...newGate, turnstileApiId: e.target.value })} required />
                  </div>
                  <div className="tmc-modal-actions">
                    <Button variant="outline" type="button" className="tmc-btn-secondary" onClick={() => setShowAddGateModal(false)}>Hủy</Button>
                    <Button variant="default" type="submit" className="tmc-btn-primary">Lưu cổng</Button>
                  </div>
                </form>
              </div>
            </div>
          )}
        </div>
      )}

      {activeTab === 'shifts' && (
        <>
          <div className="notice">
            <strong>Quy tắc chốt kỳ công:</strong> Ca đêm (22:00 – 06:00) kết thúc ngày 01 vẫn thuộc kỳ công tháng trước. Khóa kỳ chính thức từ 06:30 ngày 01 theo giờ nhà máy; xuất HR trước 12:00.
          </div>
          <div className="tmc-card">
            <h3>Danh sách ca làm việc</h3>
            <div className="data-table-scroll" style={{ marginTop: 12 }}>
              <table>
                <thead>
                  <tr>
                    <th>Mã ca</th>
                    <th>Tên ca</th>
                    <th>Nhà máy</th>
                    <th>Bắt đầu</th>
                    <th>Kết thúc</th>
                    <th>Dung sai</th>
                    <th>Phân loại</th>
                  </tr>
                </thead>
                <tbody>
                  {shifts.map((shift) => (
                    <tr key={shift.id}>
                      <td className="mono" title={shift.id}><strong>{shortId(shift.id)}</strong></td>
                      <td title={shift.id}>{shift.name}</td>
                      <td title={shift.factoryId}>{factoryLabel(shift.factoryId, factoryOptions)}</td>
                      <td className="mono">{shift.startsAt}</td>
                      <td className="mono">{shift.endsAt}</td>
                      <td>±{shift.graceLate} phút</td>
                      <td>
                        <Badge variant={shift.isOvernight ? 'default' : 'secondary'} className={`tmc-badge ${shift.isOvernight ? 'tmc-badge--accent' : 'tmc-badge--neutral'}`}>
                          {shift.isOvernight ? 'Ca đêm (qua ngày)' : 'Ca ngày'}
                        </Badge>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>

          <div className="tmc-card">
            <h3>Ngày nghỉ lễ hưởng lương (2026)</h3>
            <div className="data-table-scroll" style={{ marginTop: 12 }}>
              <table>
                <thead>
                  <tr>
                    <th>Mã lễ</th>
                    <th>Tên ngày lễ</th>
                    <th>Ngày dương lịch</th>
                    <th>Chế độ</th>
                  </tr>
                </thead>
                <tbody>
                  {holidays.map((h) => (
                    <tr key={h.id}>
                      <td className="mono" title={h.id}><strong>{shortId(h.id)}</strong></td>
                      <td title={h.id}>{h.name}</td>
                      <td className="mono">{h.date}</td>
                      <td><Badge variant="signal" className="tmc-badge tmc-badge--success">Hưởng 100% lương</Badge></td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>
        </>
      )}

      {activeTab === 'configs' && (
        <div className="tmc-card">
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 12, marginBottom: 16 }}>
            <div>
              <h3>Tham số vận hành & tích hợp</h3>
              <p style={{ margin: 0, fontSize: 13.5, color: 'var(--muted)' }}>
                Cấu hình múi giờ nhà máy, cửa sổ chống quét lặp và chính sách lưu trữ.
              </p>
            </div>
            {canMutate && (
              <Button variant="default" className="tmc-btn-primary" onClick={handleSaveConfigs}>
                Lưu cấu hình
              </Button>
            )}
          </div>
          <div style={{ display: 'grid', gap: 10 }}>
            {configs.map((item) => (
              <div
                key={item.key}
                style={{
                  display: 'grid',
                  gridTemplateColumns: 'minmax(220px, 1.1fr) minmax(180px, 1fr) auto',
                  gap: 12,
                  alignItems: 'center',
                  padding: '12px 14px',
                  background: 'var(--surface-soft)',
                  border: '1px solid var(--border)',
                  borderRadius: 10
                }}
              >
                <div>
                  <strong className="mono" style={{ fontSize: 13 }}>{item.key}</strong>
                  <div style={{ fontSize: 12, color: 'var(--muted)' }}>{item.desc}</div>
                </div>
                <Input
                  className="mono"
                  value={item.value}
                  disabled={!canMutate}
                  title={canMutate ? undefined : 'Chế độ chỉ xem (Auditor) — không sửa được cấu hình'}
                  onChange={(e) => setConfigs((prev) => prev.map((c) => (c.key === item.key ? { ...c, value: e.target.value } : c)))}
                />
                <Badge variant="secondary" className="tmc-badge tmc-badge--neutral">{item.category}</Badge>
              </div>
            ))}
          </div>
        </div>
      )}

      {activeTab === 'monitoring' && (
        <>
          <div className="tmc-kpi-grid">
            <div className="tmc-kpi">
              <div className="tmc-kpi-label">Toàn hệ thống</div>
              <div className={`tmc-kpi-value ${resourceErrors.devices || resourceErrors.gates ? 'tmc-kpi-value--danger' : gateSummary.online > 0 && onlineEdgeNodes > 0 ? 'tmc-kpi-value--success' : 'tmc-kpi-value--warning'}`}>
                {resourceErrors.devices || resourceErrors.gates ? 'KHÔNG RÕ' : gateSummary.online === gateSummary.total && gateSummary.total > 0 && onlineEdgeNodes === edgeNodes.length && edgeNodes.length > 0 ? 'TRỰC TUYẾN' : gateSummary.online > 0 || onlineEdgeNodes > 0 ? 'SUY GIẢM' : 'CHƯA CÓ HEARTBEAT'}
              </div>
            </div>
            <div className="tmc-kpi">
              <div className="tmc-kpi-label">Edge Gate Agents</div>
              <div className="tmc-kpi-value">{resourceErrors.devices ? '—' : `${onlineEdgeNodes} / ${edgeNodes.length} Trạm`}</div>
            </div>
            <div className="tmc-kpi">
              <div className="tmc-kpi-label">Cổng Turnstile</div>
              <div className="tmc-kpi-value">{resourceErrors.gates ? '—' : `${gateSummary.online} / ${gateSummary.total} Cổng online`}</div>
            </div>
            <div className="tmc-kpi">
              <div className="tmc-kpi-label">Hàng đợi đồng bộ</div>
              <div className="tmc-kpi-value tmc-kpi-value--accent">Chưa nối Edge</div>
            </div>
          </div>

          <div className="tmc-card">
            <h3>Trạng thái thiết bị & Heartbeat</h3>
            <div className="data-table-scroll" style={{ marginTop: 12 }}>
              <table>
                <thead>
                  <tr>
                    <th>Mã thiết bị</th>
                    <th>Loại</th>
                    <th>Tên thiết bị</th>
                    <th>IP</th>
                    <th>Heartbeat</th>
                    <th>Trạng thái</th>
                  </tr>
                </thead>
                <tbody>
                  {resourceErrors.devices ? (
                    <tr><td colSpan={6} role="alert">Không tải được thiết bị: {resourceErrors.devices}</td></tr>
                  ) : devices.length === 0 ? (
                    <tr><td colSpan={6}>Chưa có thiết bị nào trong phạm vi.</td></tr>
                  ) : devices.map((dev) => {
                    const effective = deviceEffectiveStatus(dev);
                    return (
                    <tr key={dev.deviceId}>
                      <td className="mono" title={dev.deviceId}><strong>{shortId(dev.deviceId)}</strong></td>
                      <td><Badge variant="secondary" className="tmc-badge tmc-badge--neutral">{dev.deviceType}</Badge></td>
                      <td title={dev.deviceId}>{dev.name}</td>
                      <td className="mono">{dev.ipAddress || '—'}</td>
                      <td title={dev.lastHeartbeatAt || ''}>{formatHeartbeat(dev)}</td>
                      <td><Badge variant={effective === 'ONLINE' ? 'signal' : effective === 'ERROR' ? 'destructive' : effective === 'WARNING' ? 'warning' : 'secondary'} className={`tmc-badge ${effective === 'ONLINE' ? 'tmc-badge--success' : effective === 'OFFLINE' ? 'tmc-badge--danger' : 'tmc-badge--warning'}`}>{connectionLabel(effective)}</Badge></td>
                    </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
          </div>
        </>
      )}

      {activeTab === 'dsr_retention' && (
        <>
          <div className="tmc-card" style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 16 }}>
            <div>
              <h3>Chính sách lưu trữ & bảo vệ dữ liệu</h3>
              <p style={{ margin: 0, fontSize: 13.5, color: 'var(--muted)' }}>
                Online tối thiểu 2 năm · Cold Archive 5 năm · Ẩn danh PII sau 36 tháng nghỉ việc · Không xóa sự kiện công gốc.
              </p>
            </div>
            <Button variant="outline"
              type="button"
              className="tmc-btn-secondary"
              disabled
              title="Endpoint /api/v1/operations/jobs cần cấu hình job bất đồng bộ & re-auth"
            >
              Lưu trữ tự động (chưa bật)
            </Button>
          </div>

          <div style={{ display: 'grid', gridTemplateColumns: 'minmax(0, 1.6fr) minmax(280px, 1fr)', gap: 18 }}>
            <div className="tmc-card" style={{ marginBottom: 0 }}>
              <h3>Danh sách yêu cầu chủ thể dữ liệu (DSR)</h3>
              <div className="data-table-scroll" style={{ marginTop: 12 }}>
                <table>
                  <thead>
                    <tr>
                      <th>Mã</th>
                      <th>Mã NV</th>
                      <th>Loại</th>
                      <th>Lý do</th>
                      <th>Trạng thái</th>
                      <th>Thao tác</th>
                    </tr>
                  </thead>
                  <tbody>
                    {dsrList.map((item) => (
                      <tr key={item.id}>
                        <td className="mono" title={item.id}><strong>{shortId(item.id)}</strong></td>
                        <td className="mono" title={item.employeeId}>{item.employeeCode || item.employeeName || shortId(item.employeeId)}</td>
                        <td><Badge variant="secondary" className="tmc-badge tmc-badge--neutral">{item.requestType}</Badge></td>
                        <td>{item.reason}</td>
                        <td>
                          <Badge variant={item.status === 'COMPLETED' ? 'signal' : 'warning'} className={`tmc-badge ${item.status === 'COMPLETED' ? 'tmc-badge--success' : 'tmc-badge--warning'}`}>
                            {item.status}
                          </Badge>
                        </td>
                        <td>
                          {item.status === 'PENDING' && (
                            <Button variant="ghost" className="tmc-btn-ghost" disabled={!canMutate}
                              title={canMutate ? undefined : 'Chế độ chỉ xem (Auditor) — không xử lý được DSR'}
                              onClick={() => handleProcessDsr(item.id, 'COMPLETED')}>
                              Hoàn thành
                            </Button>
                          )}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </div>

            <div className="tmc-card" style={{ marginBottom: 0, height: 'fit-content' }}>
              <h3>Tiếp nhận yêu cầu DSR mới</h3>
              {!canMutate && <p className="gs-hint" role="status">Chế độ chỉ xem (Auditor) — không tạo được yêu cầu DSR mới.</p>}
              <form onSubmit={handleAddDsr} className="tmc-form-grid">
                <fieldset disabled={!canMutate} style={{ display: 'contents' }}>
                <div className="tmc-field">
                  <Label>Mã nhân viên</Label>
                  <Input placeholder="VD: EMP-0205" value={newDsr.employeeId} onChange={(e) => setNewDsr({ ...newDsr, employeeId: e.target.value })} required />
                </div>
                <div className="tmc-field">
                  <Label>Loại yêu cầu</Label>
                  <select value={newDsr.requestType} onChange={(e) => setNewDsr({ ...newDsr, requestType: e.target.value })}>
                    <option value="ACCESS">ACCESS (Truy xuất)</option>
                    <option value="RECTIFY">RECTIFY (Đính chính)</option>
                    <option value="ANONYMIZE">ANONYMIZE (Ẩn danh PII)</option>
                  </select>
                </div>
                <div className="tmc-field">
                  <Label>Lý do</Label>
                  <textarea rows={3} placeholder="Mô tả nội dung yêu cầu…" value={newDsr.reason} onChange={(e) => setNewDsr({ ...newDsr, reason: e.target.value })} />
                </div>
                <Button variant="default" type="submit" className="tmc-btn-primary" disabled={!canMutate}>Tạo yêu cầu DSR</Button>
                </fieldset>
              </form>
            </div>
          </div>
        </>
      )}
    </section>
  );
}
