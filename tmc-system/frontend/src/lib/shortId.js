// Hiển thị ID kỹ thuật (UUID) rút gọn ~8 ký tự trên UI; giá trị đầy đủ vẫn
// giữ ở thuộc tính title của phần tử và trong payload/option/filter.
// Mã nghiệp vụ ngắn (<= 14 ký tự) hiển thị nguyên vẹn.
export function shortId(value) {
  if (!value) return '—';
  const str = String(value);
  return str.length > 14 ? `${str.slice(0, 8)}…` : str;
}
