import test from 'node:test';
import assert from 'node:assert/strict';
import {
  centralStatusFromHealth, deviceEffectiveStatus, gateConnectionStatus,
  gateSystemStatus, summarizeGates,
} from '../src/lib/deviceStatus.js';

const NOW = Date.parse('2026-12-28T08:00:00Z');
const ago = (sec) => new Date(NOW - sec * 1000).toISOString();

test('thiết bị chỉ ONLINE khi heartbeat tươi trong 90 giây', () => {
  assert.equal(deviceEffectiveStatus({ status: 'ONLINE', lastHeartbeatAt: ago(89) }, NOW), 'ONLINE');
  assert.equal(deviceEffectiveStatus({ status: 'ONLINE', lastHeartbeatAt: ago(91) }, NOW), 'OFFLINE');
  assert.equal(deviceEffectiveStatus({ status: 'ONLINE', lastHeartbeatAt: null }, NOW), 'OFFLINE');
  assert.equal(deviceEffectiveStatus({ status: 'WARNING', lastHeartbeatAt: ago(10) }, NOW), 'WARNING');
  assert.equal(deviceEffectiveStatus(null, NOW), 'UNKNOWN');
});

test('cổng ACTIVE cấu hình nhưng heartbeat cũ vẫn OFFLINE, cổng bảo trì không online', () => {
  const gate = { id: 'g1', edgeId: 'e1', status: 'ACTIVE', connectionStatus: 'ONLINE', lastHeartbeatAt: ago(3600) };
  assert.equal(gateConnectionStatus(gate, null, NOW), 'OFFLINE');
  const devices = [{ deviceId: 'e1', status: 'ONLINE', lastHeartbeatAt: ago(5) }];
  assert.equal(gateConnectionStatus(gate, devices, NOW), 'ONLINE');
  assert.equal(gateConnectionStatus({ ...gate, status: 'MAINTENANCE' }, devices, NOW), 'MAINTENANCE');
  assert.equal(gateConnectionStatus({ id: 'g2', status: 'ACTIVE' }, [], NOW), 'OFFLINE');
  assert.equal(gateConnectionStatus({ id: 'g3', status: 'ACTIVE' }, null, NOW), 'UNKNOWN');
});

test('tóm tắt cổng và trạng thái hệ thống không suy diễn ONLINE', () => {
  const gates = [
    { id: 'g1', status: 'ACTIVE', connectionStatus: 'ONLINE', lastHeartbeatAt: ago(5) },
    { id: 'g2', status: 'ACTIVE', connectionStatus: 'ONLINE', lastHeartbeatAt: ago(7200) },
  ];
  const summary = summarizeGates(gates, null, NOW);
  assert.deepEqual(summary, { total: 2, online: 1, offline: 1, other: 0 });
  assert.equal(gateSystemStatus(summary), 'DEGRADED');
  assert.equal(gateSystemStatus(summary, true), 'UNKNOWN');
  assert.equal(gateSystemStatus({ total: 0, online: 0, offline: 0, other: 0 }), 'UNKNOWN');
  assert.equal(gateSystemStatus({ total: 2, online: 0, offline: 2, other: 0 }), 'OFFLINE');
});

test('header Central chỉ ONLINE khi health UP thật', () => {
  assert.equal(centralStatusFromHealth(true, { status: 'UP' }), 'ONLINE');
  assert.equal(centralStatusFromHealth(false, { status: 'DOWN' }), 'OFFLINE');
  assert.equal(centralStatusFromHealth(false, null), 'UNKNOWN');
  assert.equal(centralStatusFromHealth(true, {}), 'UNKNOWN');
});
