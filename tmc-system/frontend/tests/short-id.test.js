import test from 'node:test'; import assert from 'node:assert/strict';
import { shortId } from '../src/lib/shortId.js';
test('shortId rút gọn UUID, giữ mã ngắn, trống thành gạch', () => {
  assert.equal(shortId('123e4567-e89b-42d3-a456-426614174000'), '123e4567…');
  assert.equal(shortId('EMP-001'), 'EMP-001');
  assert.equal(shortId('12345678901234'), '12345678901234');
  assert.equal(shortId('123456789012345'), '12345678…');
  assert.equal(shortId(''), '—');
  assert.equal(shortId(null), '—');
  assert.equal(shortId(undefined), '—');
});
