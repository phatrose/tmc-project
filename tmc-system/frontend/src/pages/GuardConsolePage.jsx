import React, { useCallback, useEffect, useRef, useState, useSyncExternalStore } from 'react';
import { request } from '../api.js';
import { createHttpClient } from '../httpClient.js';
import { getSession, subscribeSession } from '../session.js';
import { EDGE_BASE_URL, canEvacuate, describeError, describeEvacuation, describeScanResult,
  evacuationRequestBody, grantRequestBody, newScanId, overrideRequestBody,
  summarizePresence, validateOverrideForm } from '../lib/gateStation.js';
import '../styles/gate-station.css';
import { Button } from '../components/ui/button.jsx';
import { Input } from '../components/ui/input.jsx';
import { factoryLabel, mergeFactoryOptions } from '../lib/factories.js';

/**
 * Bảng điều khiển bảo vệ / Vận hành cổng.
 *
 * SƠ TÁN (Emily 2026-12-28): GUARD/ADMIN đã đăng nhập có gate.emergency
 * chỉ bấm nút SƠ TÁN + xác nhận một chạm chống bấm nhầm là kích hoạt mở
 * cổng ngay — không mật khẩu, không reauth, không action grant thủ công.
 * Hộp xác nhận tuyệt đối không có trường mật khẩu. Kết thúc sơ tán cũng
 * chỉ bấm nút. Backend kiểm phiên/vai trò/scope nhà máy và ghi audit.
 *
 * Mở thủ công thường (MANUAL, QR lỗi/hết pin) giữ quy trình cũ: nhập lại
 * mật khẩu → Central cấp action grant 60 giây → gửi grant tới Edge
 * /overrides. Grant/mật khẩu không đưa vào state hiển thị.
 * Hiện diện lấy từ Central (GET /attendance/presence?factoryId=).
 * Ẩn nút không thay thế kiểm tra quyền ở backend; Auditor chỉ xem.
 */
const edge = createHttpClient({ baseUrl: EDGE_BASE_URL, auth: false });
const PRESENCE_REFRESH_MS = 30_000;
const EVAC_REFRESH_MS = 15_000;
const GRANT_SAFETY_MS = 5_000;
const EMPTY_FORM = { mode: 'MANUAL', gateId: '', edgeId: '', employeeId: '', reason: '', password: '' };
// UUID là chi tiết kỹ thuật phụ: hiển thị rút gọn, đầy đủ ở tooltip (title).
const shortId = (value) => {
  const text = value == null ? '' : String(value);
  return text.length > 13 ? `${text.slice(0, 8)}…` : text;
};

export default function GuardConsolePage() {
  const session = useSyncExternalStore(subscribeSession, getSession, () => null);
  const roles = session?.actor?.roles ?? [];
  const isAuditor = roles.includes('AUDITOR');
  const permissions = session?.actor?.permissions ?? [];
  const canManual = permissions.includes('gate.override') && !isAuditor;
  const canEvac = canEvacuate(roles, permissions);
  const viewOnly = !canManual && !canEvac;
  const [form, setForm] = useState(EMPTY_FORM);
  const [errors, setErrors] = useState({});
  const [busy, setBusy] = useState(false);
  const [outcome, setOutcome] = useState(null);
  const [canRetry, setCanRetry] = useState(false);
  const attempt = useRef(null);
  const [gates, setGates] = useState({ state: 'loading', items: [] });
  const [presence, setPresence] = useState({ state: 'loading' });
  const [presenceFactoryId, setPresenceFactoryId] = useState('');
  const [evac, setEvac] = useState({ state: 'loading', status: null });
  const [evacBusy, setEvacBusy] = useState(false);
  const [evacConfirm, setEvacConfirm] = useState(null); // 'activate' | 'end' | null
  const [evacError, setEvacError] = useState(null);

  const update = (field, value) => setForm(current => ({ ...current, [field]: value }));

  useEffect(() => {
    if (!session) return undefined;
    const controller = new AbortController();
    request('/gates?page=0&size=100', { signal: controller.signal })
      .then(page => setGates({ state: 'ready', items: page.items ?? [] }))
      .catch(error => { if (error.code !== 'CANCELLED') setGates({ state: 'error', items: [], error: describeError(error) }); });
    return () => controller.abort();
  }, [session]);

  const presenceFactoryOptions = mergeFactoryOptions(
    gates.items.filter((g) => g.factoryId).map((g) => ({ id: g.factoryId, name: g.factoryName || '' })),
    session?.actor?.factoryIds || [],
  );
  const effectivePresenceFactoryId = presenceFactoryId
    || session?.actor?.factoryIds?.[0]
    || presenceFactoryOptions[0]?.id
    || '';

  const refreshPresence = useCallback(async signal => {
    if (!effectivePresenceFactoryId) {
      setPresence({ state: 'error', error: { title: 'Chưa xác định được nhà máy', detail: 'Phiên chưa gắn nhà máy và danh sách cổng chưa tải xong.' } });
      return;
    }
    try {
      const data = await request(`/attendance/presence?factoryId=${encodeURIComponent(effectivePresenceFactoryId)}`, { signal });
      setPresence({ state: 'ready', data });
    } catch (error) {
      if (error.code !== 'CANCELLED') setPresence({ state: 'error', error: describeError(error) });
    }
  }, [effectivePresenceFactoryId]);
  useEffect(() => {
    if (!session) return undefined;
    const controller = new AbortController();
    refreshPresence(controller.signal);
    const timer = setInterval(() => refreshPresence(controller.signal), PRESENCE_REFRESH_MS);
    return () => { controller.abort(); clearInterval(timer); };
  }, [refreshPresence, session]);

  const refreshEvac = useCallback(async signal => {
    if (!effectivePresenceFactoryId) return;
    try {
      const status = await request(
        `/gates/evacuation?factoryId=${encodeURIComponent(effectivePresenceFactoryId)}`, { signal });
      setEvac({ state: 'ready', status });
    } catch (error) {
      if (error.code !== 'CANCELLED') setEvac({ state: 'error', status: null, error: describeError(error) });
    }
  }, [effectivePresenceFactoryId]);
  useEffect(() => {
    if (!session) return undefined;
    const controller = new AbortController();
    refreshEvac(controller.signal);
    const timer = setInterval(() => refreshEvac(controller.signal), EVAC_REFRESH_MS);
    return () => { controller.abort(); clearInterval(timer); };
  }, [refreshEvac, session]);

  async function confirmEvacuation() {
    if (!evacConfirm || evacBusy || !canEvac) return;
    const action = evacConfirm;
    setEvacBusy(true);
    setEvacError(null);
    try {
      const status = await request(`/gates/evacuation/${action}`, {
        method: 'POST',
        body: evacuationRequestBody({ factoryId: effectivePresenceFactoryId }),
      });
      setEvac({ state: 'ready', status });
      setEvacConfirm(null);
      refreshPresence();
    } catch (error) {
      setEvacError(describeError(error));
    } finally {
      setEvacBusy(false);
    }
  }

  function pickGate(id) {
    const gate = gates.items.find(item => item.id === id);
    setForm(current => ({ ...current, gateId: gate?.id ?? '', edgeId: gate?.edgeId ?? '' }));
  }

  async function sendToEdge(current) {
    try {
      const result = await edge('/overrides', { method: 'POST', body: current.body,
        idempotencyKey: current.scanId, timeoutMs: 5000 });
      attempt.current = null;
      setCanRetry(false);
      setOutcome({ kind: 'result', view: describeScanResult(result), result });
      refreshPresence();
    } catch (error) {
      const described = describeError(error);
      const retryable = described.retryable && Date.now() < current.expiresAt - GRANT_SAFETY_MS;
      if (!retryable) attempt.current = null;
      setCanRetry(retryable);
      setOutcome({ kind: 'error', view: { tone: 'danger', ...described,
        detail: retryable ? described.detail : `${described.detail} Nếu cần, nhập lại mật khẩu để tạo yêu cầu mới.` } });
    }
  }

  async function onSubmit(event) {
    event.preventDefault();
    const found = validateOverrideForm(form);
    setErrors(found);
    if (Object.keys(found).length > 0 || busy || isAuditor || !canManual) return;
    setBusy(true);
    setOutcome(null);
    setCanRetry(false);
    try {
      let grant;
      try {
        grant = await request('/auth/action-grants', { method: 'POST', body: grantRequestBody(form) });
      } catch (error) {
        const described = error.status === 401
          ? { title: 'Không xác nhận được mật khẩu', detail: 'Mật khẩu không đúng hoặc phiên đã hết hạn.', retryable: false }
          : describeError(error);
        setOutcome({ kind: 'error', view: { tone: 'danger', ...described } });
        return;
      } finally {
        update('password', '');
      }
      const scanId = newScanId();
      attempt.current = { scanId, expiresAt: Date.parse(grant.expiresAt),
        body: overrideRequestBody({ scanId, mode: 'MANUAL', gateId: form.gateId, employeeId: form.employeeId,
          reason: form.reason, grant: grant.grant }) };
      await sendToEdge(attempt.current);
    } finally {
      setBusy(false);
    }
  }

  async function onRetry() {
    if (!attempt.current || busy) return;
    setBusy(true);
    try { await sendToEdge(attempt.current); } finally { setBusy(false); }
  }

  const summary = presence.state === 'ready' ? summarizePresence(presence.data) : null;
  const disabled = busy || isAuditor || !session || !canManual;
  const evacView = describeEvacuation(evac.status);
  const evacActive = evacView.active;

  return <section aria-labelledby="guard-title">
    <div className="module-heading"><div><span className="module-label">ĐIỀU PHỐI &amp; AN NINH</span><h1 id="guard-title">Vận hành cổng</h1><p>Sơ tán mở cổng ngay bằng một nút bấm; mở thủ công thường giữ quy trình xác thực cũ.</p></div></div>
    {!session && <p className="notice" role="status">Cần đăng nhập để vận hành cổng.</p>}
    {isAuditor && <p className="notice" role="status">Tài khoản Auditor chỉ được xem, không được mở cổng hay sơ tán.</p>}
    {!isAuditor && session && viewOnly && <p className="notice" role="status">Chế độ chỉ xem: tài khoản chưa có quyền cổng (gate.override/gate.emergency).</p>}

    <div className={`gs-panel gs-evac${evacActive ? ' gs-evac--active' : ''}`} aria-live="assertive">
      <div className="gs-evac-head">
        <div>
          <h2>{evacActive ? evacView.title : 'SƠ TÁN'}</h2>
          <p className="gs-hint">
            {evac.state === 'loading' && 'Đang tải trạng thái sơ tán…'}
            {evac.state === 'error' && `Không tải được trạng thái sơ tán: ${evac.error?.title || ''}`}
            {evac.state === 'ready' && evacView.detail}
            {evacActive && evac.status?.activatedBy ? ` Kích hoạt bởi ${evac.status.activatedBy}.` : ''}
          </p>
          <p className="gs-hint">Nhà máy: {effectivePresenceFactoryId
            ? factoryLabel(effectivePresenceFactoryId, presenceFactoryOptions) : 'chưa xác định'}.
            {' '}Chỉ cần đã đăng nhập GUARD/ADMIN — không mật khẩu, không xác thực lại.</p>
        </div>
        {presenceFactoryOptions.length > 1 && (
          <div className="gs-field">
            <label htmlFor="evac-factory">Nhà máy sơ tán</label>
            <select id="evac-factory" value={effectivePresenceFactoryId}
              onChange={event => setPresenceFactoryId(event.target.value)} disabled={evacBusy}>
              {presenceFactoryOptions.map((f) => (
                <option key={f.id} value={f.id}>{factoryLabel(f.id, presenceFactoryOptions)}</option>
              ))}
            </select>
          </div>
        )}
      </div>
      {evacError && <p className="gs-error" role="alert">{evacError.title}. {evacError.detail}</p>}
      {!evacActive && (
        <button type="button" className="gs-evac-button" disabled={!canEvac || evacBusy || !effectivePresenceFactoryId}
          onClick={() => setEvacConfirm('activate')}>
          SƠ TÁN — MỞ CỔNG NGAY
        </button>
      )}
      {evacActive && (
        <button type="button" className="gs-evac-button gs-evac-button--end" disabled={!canEvac || evacBusy}
          onClick={() => setEvacConfirm('end')}>
          {evacBusy ? 'Đang xử lý…' : 'KẾT THÚC SƠ TÁN / ĐÓNG LẠI'}
        </button>
      )}
      {session && !canEvac && !isAuditor && (
        <p className="gs-hint">Tài khoản hiện tại không có quyền sơ tán (cần GUARD/ADMIN có gate.emergency).</p>
      )}
    </div>

    {evacConfirm && (
      <div className="gs-confirm-backdrop" role="presentation">
        <div className="gs-confirm" role="alertdialog" aria-modal="true"
          aria-labelledby="evac-confirm-title" aria-describedby="evac-confirm-detail">
          <h2 id="evac-confirm-title">
            {evacConfirm === 'activate' ? 'Xác nhận SƠ TÁN?' : 'Kết thúc sơ tán?'}
          </h2>
          <p id="evac-confirm-detail">
            {evacConfirm === 'activate'
              ? 'Toàn bộ cổng đang hoạt động của nhà máy sẽ nhận lệnh mở ngay. Thao tác được ghi nhật ký kiểm toán.'
              : 'Hệ thống sẽ phát lệnh đóng lại và kết thúc trạng thái sơ tán. Thao tác được ghi nhật ký kiểm toán.'}
          </p>
          {evacError && <p className="gs-error" role="alert">{evacError.title}. {evacError.detail}</p>}
          <div className="gs-row">
            <button type="button" className="gs-evac-button gs-evac-confirm-yes" disabled={evacBusy}
              onClick={confirmEvacuation} autoFocus>
              {evacBusy ? 'Đang xử lý…' : evacConfirm === 'activate' ? 'SƠ TÁN NGAY' : 'KẾT THÚC SƠ TÁN'}
            </button>
            <Button type="button" variant="outline" disabled={evacBusy}
              onClick={() => { setEvacConfirm(null); setEvacError(null); }}>Hủy</Button>
          </div>
        </div>
      </div>
    )}

    <form className="gs-panel" onSubmit={onSubmit} noValidate>
      <h2>Mở cổng thủ công (QR lỗi, hết pin)</h2>
      <p className="gs-hint">Quy trình cũ cho mở thủ công thường: nhập lại mật khẩu để xin action grant. Sơ tán dùng nút SƠ TÁN ở trên, không dùng form này.</p>
      <div className="gs-field">
        <label htmlFor="gate-select">Cổng</label>
        <select id="gate-select" value={form.gateId} onChange={event => pickGate(event.target.value)} disabled={busy || !session || gates.state !== 'ready'}>
          <option value="">{gates.state === 'loading' ? 'Đang tải danh sách cổng…' : 'Chọn cổng'}</option>
          {gates.items.map(gate => <option key={gate.id} value={gate.id}>{gate.name} ({gate.direction})</option>)}
        </select>
        {gates.state === 'error' && <p className="gs-hint" role="alert">{gates.error.title}. Nhập mã thủ công bên dưới.</p>}
        {gates.state === 'ready' && gates.items.length === 0 && <p className="gs-hint">Chưa có cổng nào được cấu hình.</p>}
      </div>
      <div className="gs-field">
        <label htmlFor="gate-id">Mã cổng (chi tiết kỹ thuật, tự điền khi chọn cổng ở trên)</label>
        <Input id="gate-id" value={form.gateId} onChange={event => update('gateId', event.target.value.trim())} disabled={disabled} autoComplete="off" />
        {errors.gateId && <span className="gs-error">{errors.gateId}</span>}
      </div>
      <div className="gs-field">
        <label htmlFor="edge-id">Mã Edge (chi tiết kỹ thuật, tự điền theo cổng)</label>
        <Input id="edge-id" value={form.edgeId} onChange={event => update('edgeId', event.target.value.trim())} disabled={disabled} autoComplete="off" />
        {errors.edgeId && <span className="gs-error">{errors.edgeId}</span>}
      </div>
      <div className="gs-field">
        <label htmlFor="employee-id">Mã nhân viên cần mở cổng (mã kỹ thuật UUID)</label>
        <Input id="employee-id" value={form.employeeId} onChange={event => update('employeeId', event.target.value.trim())} disabled={disabled} autoComplete="off" />
        {errors.employeeId && <span className="gs-error">{errors.employeeId}</span>}
        <p className="gs-hint">Nhân viên vẫn phải có quyền qua cổng này theo chính sách; mở thủ công không bỏ qua quyền khu vực.</p>
      </div>
      <div className="gs-field">
        <label htmlFor="reason">Lý do (10–500 ký tự, được ghi vào nhật ký kiểm toán)</label>
        <textarea id="reason" rows={3} value={form.reason} onChange={event => update('reason', event.target.value)} disabled={disabled} />
        {errors.reason && <span className="gs-error">{errors.reason}</span>}
      </div>
      <div className="gs-field">
        <label htmlFor="password">Nhập lại mật khẩu của bạn (chỉ cho mở thủ công)</label>
        <Input id="password" type="password" autoComplete="current-password" value={form.password}
          onChange={event => update('password', event.target.value)} disabled={disabled} />
        {errors.password && <span className="gs-error">{errors.password}</span>}
      </div>
      <div className="gs-row">
        <Button type="submit" disabled={disabled}>{busy ? 'Đang xử lý…' : 'Mở cổng thủ công'}</Button>
        {canRetry && <Button type="button" variant="outline" onClick={onRetry} disabled={busy}>Thử lại cùng yêu cầu</Button>}
      </div>
      {session && !canManual && !isAuditor && (
        <p className="gs-hint">Mở thủ công cần quyền gate.override (GUARD). ADMIN sơ tán bằng nút SƠ TÁN ở trên.</p>
      )}
    </form>

    <div className="gs-panel" aria-live="assertive" role="status">
      <h2>Kết quả mở thủ công</h2>
      {!outcome && <p className="gs-hint">Chưa có thao tác mở thủ công nào.</p>}
      {outcome && <div className={`gs-result gs-result--${outcome.view.tone}`}>
        <h2>{outcome.view.title}</h2>
        <p>{outcome.view.detail}</p>
        {outcome.result?.eventId && <p className="gs-meta" title={outcome.result.eventId}>Event: {shortId(outcome.result.eventId)}</p>}
        {outcome.result?.commandId && <p className="gs-meta" title={outcome.result.commandId}>Lệnh cổng: {shortId(outcome.result.commandId)}</p>}
      </div>}
    </div>

    <div className="gs-panel">
      <h2>Hiện diện tại nhà máy (Central)</h2>
      {presenceFactoryOptions.length > 1 && (
        <div className="gs-field">
          <label htmlFor="presence-factory">Nhà máy</label>
          <select id="presence-factory" value={effectivePresenceFactoryId}
            onChange={event => setPresenceFactoryId(event.target.value)}>
            {presenceFactoryOptions.map((f) => (
              <option key={f.id} value={f.id}>{factoryLabel(f.id, presenceFactoryOptions)}</option>
            ))}
          </select>
        </div>
      )}
      {presence.state === 'loading' && <p>Đang tải…</p>}
      {presence.state === 'error' && <p role="alert">{presence.error.title}. {presence.error.detail}</p>}
      {summary && <>
        <p><strong>{summary.inside}</strong> người đang ở trong theo lượt quét gần nhất.</p>
        <p className="gs-hint">Phạm vi: {factoryLabel(effectivePresenceFactoryId, presenceFactoryOptions)} · nguồn Central
          ({presence.data.coverage || 'CENTRAL_SYNCED'}), cập nhật lúc {presence.data.asOf}
          {Array.isArray(presence.data.offlineEdgeIds) && presence.data.offlineEdgeIds.length > 0
            ? ` · ${presence.data.offlineEdgeIds.length} Edge đang offline, số liệu có thể thiếu lượt quét chưa đồng bộ.`
            : '.'}</p>
        {summary.items.length === 0 ? <p className="gs-hint">Chưa có ai.</p> : <table className="gs-table">
          <thead><tr><th>Nhân viên</th><th>Lần quét gần nhất</th></tr></thead>
          <tbody>{summary.items.map(item => <tr key={item.employeeId}><td title={item.employeeId}>{item.employeeName || item.displayName || item.employeeCode || shortId(item.employeeId)}</td><td>{item.lastOccurredAt}</td></tr>)}</tbody>
        </table>}
      </>}
      <Button type="button" variant="outline" onClick={() => refreshPresence()}>Làm mới</Button>
    </div>
  </section>;
}
