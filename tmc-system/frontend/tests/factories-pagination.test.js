import test from 'node:test';
import assert from 'node:assert/strict';
import { factoryLabel, mergeFactoryOptions, normalizeFactories } from '../src/lib/factories.js';
import { filterEmployeesBySearch, pageRange } from '../src/lib/pagination.js';

test('nhà máy thứ 3 hiện đúng tên từ API, không bị gán nhãn nhà máy khác', () => {
  const factories = normalizeFactories([
    { id: 'f1', name: 'Bình Dương' },
    { id: 'f2', name: 'Long An' },
    { id: 'f3', name: 'Cần Thơ' },
  ]);
  assert.equal(factoryLabel('f3', factories), 'Cần Thơ');
  assert.equal(factoryLabel('f1', factories), 'Bình Dương');
});

test('không có tên từ API thì nhãn dự phòng theo chính factoryId', () => {
  assert.equal(factoryLabel('00000000-0000-4000-8000-000000000099', []), 'Nhà máy 00000000…');
  assert.equal(factoryLabel('', []), '—');
  const options = mergeFactoryOptions([{ id: 'f1', name: 'A' }], ['f1', 'f9']);
  assert.deepEqual(options.map((f) => f.id), ['f1', 'f9']);
});

test('pageRange hiện khoảng đang xem và tổng trang thật', () => {
  assert.deepEqual(pageRange(0, 50, 132, 50), { from: 1, to: 50, total: 132, totalPages: 3 });
  assert.deepEqual(pageRange(2, 50, 132, 32), { from: 101, to: 132, total: 132, totalPages: 3 });
  assert.deepEqual(pageRange(0, 20, 0, 0), { from: 0, to: 0, total: 0, totalPages: 1 });
});

test('tìm nhân viên theo tên/mã không dấu, phía client', () => {
  const employees = [
    { displayName: 'Nguyễn Văn A', employeeCode: 'EMP-001' },
    { displayName: 'Trần Thị B', employeeCode: 'EMP-002' },
  ];
  assert.equal(filterEmployeesBySearch(employees, 'nguyen').length, 1);
  assert.equal(filterEmployeesBySearch(employees, 'emp-002')[0].displayName, 'Trần Thị B');
  assert.equal(filterEmployeesBySearch(employees, '').length, 2);
});
