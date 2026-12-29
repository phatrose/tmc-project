// Khoảng đang xem của một trang dữ liệu (1-based, hiển thị cho người dùng).
export function pageRange(page, size, total, loadedCount) {
  const safeTotal = Math.max(0, Number(total) || 0);
  const safeSize = Math.max(1, Number(size) || 1);
  const safePage = Math.max(0, Number(page) || 0);
  const loaded = loadedCount == null
    ? Math.max(0, Math.min(safeSize, safeTotal - safePage * safeSize))
    : Math.max(0, Number(loadedCount) || 0);
  if (safeTotal === 0 || loaded === 0) return { from: 0, to: 0, total: safeTotal, totalPages: Math.max(1, Math.ceil(safeTotal / safeSize)) };
  const from = safePage * safeSize + 1;
  return { from, to: from + loaded - 1, total: safeTotal, totalPages: Math.max(1, Math.ceil(safeTotal / safeSize)) };
}

export function normalizeSearchText(value) {
  return String(value || '')
    .normalize('NFD')
    .replace(/[̀-ͯ]/g, '')
    .replace(/đ/g, 'd')
    .replace(/Đ/g, 'D')
    .toLowerCase()
    .trim();
}

// Lọc nhân viên theo tên/mã phía client (API /employees chưa hỗ trợ tìm
// theo tên/mã — chỉ lọc trên trang dữ liệu đã tải).
export function filterEmployeesBySearch(employees, query) {
  const needle = normalizeSearchText(query);
  if (!needle) return employees || [];
  return (employees || []).filter((emp) =>
    normalizeSearchText(emp?.displayName).includes(needle)
    || normalizeSearchText(emp?.employeeCode).includes(needle));
}
