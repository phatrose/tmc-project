# DESIGN.md — TMC Visual System (Control Room)

> Cập nhật 2026-12-28 theo hiện trạng code. Hướng **TMC Control Room** (Emily chốt 2026-12-27) là chuẩn duy nhất. Các hướng cũ — aurora/floating-island, quiet-chrome, Squarespace-editorial, premium gradient — đã bị loại, **không quay lại**. Tài liệu backend: `tmc-system/central-backend/README.md`.

## 1. Định hướng

- **Tính cách:** phòng điều khiển vận hành (ops control room): mật độ thông tin cao nhưng gọn, dữ liệu thật là nhân vật chính, hiệu ứng rõ và sắc (không trang trí mờ nhạt).
- **Nền:** tối mặc định (dark default); sidebar navy, workspace Warm Mist ở light / navy sâu ở dark.
- **Logo:** hình học (geometric mark), không minh họa kiểu AI (không cổng/người vẽ tay).
- **Không:** gradient button, aurora mesh, floating island, bo góc quá lớn kiểu marketing, shadow mềm nhiều lớp.

## 2. Bảng màu (token chuẩn)

| Token | Hex | Vai trò |
|---|---|---|
| Midnight Navy | `#111B29` | Sidebar, nền dark, chữ chính trên nền sáng |
| Warm Mist | `#F3F4F0` | Canvas workspace light |
| Signal Lime | `#B7ED65` | **Chỉ** trạng thái live/active (nav active pill, ONLINE, pulse) — không dùng trang trí |
| Electric Violet | `#6559E8` | Brand, primary action, focus ring |
| Amber | `#E9A94B` | Cảnh báo, PENDING, OFFLINE cần chú ý |
| Critical Red | `#E15E68` | Sự cố, DENY, FAILED, hành động nguy hiểm |

- Border: hairline 1px, tương phản thấp; phân tách bằng đường kẻ thay vì card lồng card.
- Trạng thái nghiệp vụ luôn có màu + chữ (không chỉ màu): ALLOW/APPROVED xanh, PENDING hổ phách, DENY/FAILED đỏ.

## 3. Typography

- **UI:** Manrope; **tiếng Việt/dấu:** Be Vietnam Pro; **dữ liệu/mã/số liệu:** IBM Plex Mono (`tabular-nums`).
- Nhãn dữ liệu (data label) viết hoa, letter-spacing rộng, cỡ nhỏ, màu muted — kiểu nhãn thiết bị.
- Heading trang không đóng hộp (unboxed); KPI là dải phân cách (divider strip) với số đếm động, không phải lưới card rời.

## 4. Layout & component

- Sidebar navy thu gọn được (76px icon mode), mục active là pill Signal Lime; topbar ops có trạng thái hệ thống (SYSTEM ONLINE + pulse) và đồng hồ live.
- Nội dung tối đa ~1440px; mật độ compact: hàng bảng thấp, padding chặt, input/tab dark đồng bộ.
- Stack UI hiện tại: React 19 + Vite 8, Tailwind CSS 4 (utilities only, không Preflight), shadcn/ui (Radix + cva/clsx/tailwind-merge, token semantic ở `frontend/src/styles/shadcn.css`), HeroUI 3.2.9 + Motion, hiệu ứng kiểu Magic UI (`src/components/magicui/`: NumberTicker cho KPI, BorderBeam cho panel cổng ONLINE — cổng OFFLINE không có beam), lucide-react cho icon.
- Dashboard: dải Live Operations + panel Gate Monitoring theo từng cổng trên dữ liệu thật; trạng thái thiết bị suy ra từ heartbeat (quá 90 giây = OFFLINE), không tin cột status lưu sẵn.
- QR cá nhân: đen thuần trên trắng, nét đậm, finder eyes rõ, quiet zone lớn (quét được ở khoảng cách) — không nhuộm màu brand lên mã QR.

## 5. Quy tắc cố định (không tự ý bỏ)

1. **Camera quét QR tại cổng (KioskPage) luôn lật ngang** (`scaleX(-1)`) và giải mã cũng lật theo bằng canvas. Không có nút bật/tắt lật ngang. (Emily, 2026-12-27)
2. Signal Lime chỉ cho live/active; thấy lime ở chỗ trang trí là sai chuẩn.
3. Không gradient button; không aurora; logo hình học.
4. Reload trang = mất phiên (session 15 phút trong bộ nhớ, theo thiết kế bảo mật) — UI phải đưa về đăng nhập sạch, không lỗi khó hiểu.
5. Hiển thị người dùng bằng mã nghiệp vụ/tên (`employeeCode`, tên cổng/nhà máy), **không phơi UUID** ra giao diện chính (xem điểm yếu §7).

## 6. File CSS hiện trạng

| File | Vai trò hiện tại |
|---|---|
| `frontend/src/style.css` | Lớp nền gốc (25KB) |
| `frontend/src/styles/module-theme.css` | Theme theo module |
| `frontend/src/styles/shadcn.css` | Token semantic Control Room cho shadcn/ui |
| `frontend/src/styles/premium.css` | Lớp override lớn nhất (~55KB), chứa nhiều thế hệ redesign chồng nhau |
| `frontend/src/styles/login-auth.css` | Trang đăng nhập/đăng ký |
| `frontend/src/styles/gate-station.css`, `pages/ReportsPage.css` | Style cục bộ kiosk/báo cáo |

## 7. Điểm yếu đã biết & thứ tự xử lý đề xuất (UI)

1. **CSS lớp chồng (ưu tiên cao):** `premium.css` + `style.css` + `module-theme.css` chồng override qua nhiều vòng redesign; sửa một chỗ dễ vỡ chỗ khác, khó biết rule nào đang thắng. Đề xuất: đóng băng thêm override mới; trích token Control Room thành nguồn duy nhất (`shadcn.css`), rồi gỡ dần rule cũ theo từng trang kèm screenshot so sánh trước/sau.
2. **UUID hiển thị:** một số màn hình quản trị còn hiện UUID thay vì mã/tên dễ đọc. Đề xuất: API trả kèm `employeeCode`/tên hiển thị; UI chỉ hiện UUID trong chi tiết kỹ thuật/audit khi cần tra cứu.
3. **Phạm vi auditor/guard rộng:** tài khoản mẫu `auditor` scope GLOBAL và `guard` scope FACTORY — tiện cho demo nhưng rộng hơn nhu cầu thật; UI không được là lớp chặn duy nhất, backend đã chặn theo scope, nhưng cần rà lại ma trận quyền trước production (chi tiết ở README backend).
4. Hiệu ứng phải "to và sắc" theo yêu cầu Emily nhưng vẫn tôn trọng `prefers-reduced-motion` và không che dữ liệu vận hành.

## 8. Kiểm chứng giao diện

- `127.0.0.1:5173` là container nginx phục vụ bản build đóng gói, **không phải Vite dev**: sửa source xong phải rebuild container mới thấy. Luôn rebuild kèm cả hai file compose (xem README backend §Chạy hệ thống) nếu không sẽ mất profile preview và đăng nhập lỗi.
- Kiểm tra bằng screenshot thật ở cả dark/light, sidebar mở/thu gọn, và trạng thái cổng ONLINE/OFFLINE trước khi coi là xong.
