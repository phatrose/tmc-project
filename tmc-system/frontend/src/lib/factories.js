// Nhãn nhà máy lấy từ dữ liệu API (/admin/factories), không hardcode tên/UUID.
// Khi API không trả tên (vai trò không đọc được danh sách nhà máy), nhãn dự
// phòng rút gọn từ chính factoryId của bản ghi — nhà máy mới vẫn hiện đúng
// mã của nó thay vì bị gán nhầm tên nhà máy khác.
export function normalizeFactories(data) {
  if (!Array.isArray(data)) return [];
  const seen = new Set();
  const result = [];
  for (const item of data) {
    const id = item?.id || item?.factoryId;
    if (!id || seen.has(id)) continue;
    seen.add(id);
    result.push({ id, name: item.name || item.factoryName || '' });
  }
  return result;
}

export function mergeFactoryOptions(factories, fallbackIds = []) {
  const options = normalizeFactories(factories);
  const known = new Set(options.map((f) => f.id));
  for (const id of fallbackIds || []) {
    if (id && !known.has(id)) {
      known.add(id);
      options.push({ id, name: '' });
    }
  }
  return options;
}

export function factoryLabel(factoryId, factories = []) {
  if (!factoryId) return '—';
  const found = (factories || []).find((f) => (f.id || f.factoryId) === factoryId);
  const name = found?.name || found?.factoryName;
  if (name) return name;
  const id = String(factoryId);
  return id.length > 12 ? `Nhà máy ${id.slice(0, 8)}…` : `Nhà máy ${id}`;
}
