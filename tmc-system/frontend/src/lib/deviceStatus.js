// Trạng thái kết nối thật từ heartbeat: tươi trong 90 giây mới ONLINE,
// quá hạn hoặc chưa từng heartbeat là OFFLINE. Không suy diễn từ trạng thái
// cấu hình (gate ACTIVE) hay từ việc đang có phiên đăng nhập.
export const HEARTBEAT_ONLINE_MS = 90_000;

export function heartbeatMs(value) {
  const raw = value && typeof value === 'object'
    ? (value.lastHeartbeatAt ?? value.lastHeartbeat ?? value.lastSeenAt)
    : value;
  if (raw == null || raw === '') return null;
  const ms = typeof raw === 'number' ? raw : Date.parse(raw);
  return Number.isFinite(ms) ? ms : null;
}

export function isHeartbeatFresh(value, now = Date.now()) {
  const ms = heartbeatMs(value);
  return ms != null && ms >= now - HEARTBEAT_ONLINE_MS;
}

export function deviceEffectiveStatus(device, now = Date.now()) {
  if (!device) return 'UNKNOWN';
  if (!isHeartbeatFresh(device, now)) return 'OFFLINE';
  const stored = String(device.status || '').toUpperCase();
  if (stored === 'WARNING' || stored === 'ERROR') return stored;
  return 'ONLINE';
}

function linkedDevices(gate, devices) {
  if (!Array.isArray(devices)) return null;
  return devices.filter((d) => d && (d.deviceId === gate?.id
    || (gate?.edgeId && d.deviceId === gate.edgeId)));
}

export function gateLastHeartbeat(gate, devices = null) {
  const linked = linkedDevices(gate, devices);
  if (linked && linked.length > 0) {
    const times = linked.map((d) => heartbeatMs(d)).filter((ms) => ms != null);
    return times.length ? new Date(Math.max(...times)).toISOString() : null;
  }
  const ms = heartbeatMs(gate);
  return ms == null ? null : new Date(ms).toISOString();
}

export function gateConnectionStatus(gate, devices = null, now = Date.now()) {
  if (!gate) return 'UNKNOWN';
  const config = String(gate.status || '').toUpperCase();
  if (config && config !== 'ACTIVE') return config;
  const linked = linkedDevices(gate, devices);
  if (linked && linked.length === 0) return 'OFFLINE';
  if (linked && linked.length > 0) {
    const freshest = [...linked].sort(
      (a, b) => (heartbeatMs(b) ?? -Infinity) - (heartbeatMs(a) ?? -Infinity))[0];
    return deviceEffectiveStatus(freshest, now);
  }
  const reported = String(gate.connectionStatus || '').toUpperCase();
  if (!reported || reported === 'UNKNOWN') return 'UNKNOWN';
  if (reported === 'ONLINE' || reported === 'WARNING' || reported === 'ERROR') {
    return isHeartbeatFresh(gate, now) ? reported : 'OFFLINE';
  }
  return reported;
}

export function summarizeGates(gates, devices = null, now = Date.now()) {
  const list = Array.isArray(gates) ? gates : [];
  let online = 0; let offline = 0; let other = 0;
  for (const gate of list) {
    const status = gateConnectionStatus(gate, devices, now);
    if (status === 'ONLINE') online += 1;
    else if (status === 'OFFLINE') offline += 1;
    else other += 1;
  }
  return { total: list.length, online, offline, other };
}

export function gateSystemStatus(summary, hasError = false) {
  if (hasError || !summary || summary.total === 0) return 'UNKNOWN';
  if (summary.online === summary.total) return 'ONLINE';
  if (summary.online > 0) return 'DEGRADED';
  return 'OFFLINE';
}

export function connectionLabel(status) {
  switch (String(status || '').toUpperCase()) {
    case 'ONLINE': return 'ONLINE';
    case 'OFFLINE': return 'OFFLINE';
    case 'MAINTENANCE': return 'BẢO TRÌ';
    case 'INACTIVE': return 'TẠM DỪNG';
    case 'WARNING': return 'CẢNH BÁO';
    case 'ERROR': return 'LỖI';
    case 'DEGRADED': return 'SUY GIẢM';
    default: return 'KHÔNG RÕ';
  }
}

export function formatHeartbeat(value, now = Date.now()) {
  const ms = heartbeatMs(value);
  if (ms == null) return 'Chưa có heartbeat';
  const ageSec = Math.max(0, Math.floor((now - ms) / 1000));
  if (ageSec < 60) return `Heartbeat ${ageSec} giây trước`;
  if (ageSec < 3600) return `Heartbeat ${Math.floor(ageSec / 60)} phút trước`;
  if (ageSec < 86400) return `Heartbeat ${Math.floor(ageSec / 3600)} giờ trước`;
  return `Heartbeat ${Math.floor(ageSec / 86400)} ngày trước`;
}

// Header chỉ hiện CENTRAL ONLINE khi health endpoint thật trả UP.
export function centralStatusFromHealth(ok, body) {
  const status = String(body?.status || '').toUpperCase();
  if (ok && status === 'UP') return 'ONLINE';
  if (status === 'DOWN' || status === 'OUT_OF_SERVICE') return 'OFFLINE';
  return 'UNKNOWN';
}
