# TMC — Hệ thống Kiểm soát Ra/Vào Cổng & Chấm công bằng Mã QR Động

## Giới thiệu

**TMC (Time & Access Management Control)** là hệ thống kiểm soát ra/vào cổng nhà máy và chấm công tự động bằng **mã QR động ký số (ES256)** có thời hạn ngắn (60 giây, dùng một lần), giúp chống gian lận chấm công hộ (chụp ảnh, chia sẻ mã QR hoặc quét lặp) và vẫn hoạt động ổn định tại cổng ngay cả khi mất kết nối mạng.

Hệ thống hỗ trợ đầy đủ quy trình vận hành cho 7 vai trò trong nhà máy:

- **Nhân viên (`EMPLOYEE`):** Xem mã QR động tự làm mới 60 giây, theo dõi công cá nhân và gửi đề xuất điều chỉnh công.
- **Kiosk & Bảo vệ (`GUARD`):** Quét mã QR qua camera trình duyệt để mở cổng, giám sát ra/vào, mở cổng thủ công có xác thực và kích hoạt **Sơ tán khẩn cấp một chạm** khi có sự cố.
- **Giám sát & Nhân sự (`SUPERVISOR`, `HR`):** Quản lý hồ sơ nhân viên, phê duyệt điều chỉnh công, theo dõi bảng công (hỗ trợ ca đêm), chốt/mở kỳ lương và xuất báo cáo `CSV / XLSX / PDF`.
- **Quản trị & Ban điều hành (`ADMIN`, `EXECUTIVE`):** Cấu hình nhà máy, cổng, ca làm việc, ngày lễ, phân quyền truy cập, theo dõi trạng thái thiết bị trực tuyến và xem báo cáo tổng hợp.
- **Kiểm toán (`AUDITOR`):** Tra cứu và xuất nhật ký kiểm toán bất biến ở chế độ chỉ đọc.

---

## Link Demo

> [!TIP]
> **Video & Tài liệu Demo (Google Drive):** [Xem thư mục Demo TMC](https://drive.google.com/drive/folders/1K7LSLTcJYPc474DmhGCtyL1iIF0KqQyU?usp=drive_link)
>
> URL trực tiếp: https://drive.google.com/drive/folders/1K7LSLTcJYPc474DmhGCtyL1iIF0KqQyU?usp=drive_link

---

## Hướng dẫn sử dụng

### 1. Chuẩn bị môi trường

Chỉ cần cài sẵn **Docker Desktop** (có hỗ trợ `docker compose`).

Tải mã nguồn và tạo 2 file cấu hình cục bộ từ file mẫu (cả 2 file này đều tự động bị bỏ qua bởi `.gitignore`):

```bash
git clone https://github.com/phatrose/tmc-project.git
cd tmc-project/tmc-system
cp .env.example .env
cp .env.preview.example .env.verify.local
```

Mở `tmc-system/.env` và điền mật khẩu PostgreSQL cục bộ:

```env
TMC_DB_NAME=tmc
TMC_DB_USER=tmc
TMC_DB_PASSWORD=<mat-khau-postgres-cua-ban>
```

File `tmc-system/.env.verify.local` (copy từ [`.env.preview.example`](tmc-system/.env.preview.example)) đã đặt sẵn mật khẩu dùng thử hợp lệ (**≥16 ký tự**) cho môi trường preview:

```env
TMC_PREVIEW_PASSWORD=TmcPreview@2026!
```

### 2. Khởi chạy hệ thống

Chạy lệnh sau trong thư mục `tmc-system`:

```bash
docker compose -f compose.yml -f compose.preview.yml up -d --build
```

Đợi khoảng 1–2 phút cho đến khi cả 3 dịch vụ (`postgres`, `central`, `frontend`) ở trạng thái `healthy`, sau đó mở trình duyệt và truy cập:

- **Ứng dụng Web TMC:** http://127.0.0.1:5173

*(Nếu cổng `5173` hoặc `8080` đang bị ứng dụng khác chiếm, có thể chạy ở cổng dự phòng `15173`:)*

```bash
docker compose -f compose.yml -f compose.preview.yml -f compose.verify.yml -p tmc-verify-isolated up -d --build
```

### 3. Đăng nhập & Tài khoản dùng thử

> [!IMPORTANT]
> **Mật khẩu dùng thử (chế độ Preview):** `TmcPreview@2026!` *(nạp từ `TMC_PREVIEW_PASSWORD` trong `.env.verify.local`; mật khẩu cũ `123456` đã bỏ và hệ thống yêu cầu tối thiểu 16 ký tự. Chế độ production `compose.production.yml` không nạp file này và không tạo tài khoản mẫu).*

Bạn có thể bắt đầu sử dụng bằng **1 trong 2 cách**:

#### Cách 1: Dùng 6 tài khoản mẫu có sẵn (chế độ Preview)

Tất cả 6 tài khoản dưới đây dùng chung mật khẩu **`TmcPreview@2026!`** (có thể đổi bằng cách sửa `TMC_PREVIEW_PASSWORD` ≥16 ký tự trong `.env.verify.local` rồi chạy lại `docker compose -f compose.yml -f compose.preview.yml up -d`):

| Tên đăng nhập | Mật khẩu mặc định (Preview) | Vai trò | Màn hình sử dụng chính |
|---|---|---|---|
| `admin` | `TmcPreview@2026!` | Quản trị (`ADMIN`, `HR`, `EMPLOYEE`) | Quản trị hệ thống, Nhân sự, Chấm công, Báo cáo & Xuất file |
| `preview.admin` | `TmcPreview@2026!` | Quản trị thử nghiệm (`ADMIN`, `HR`, `EMPLOYEE`) | Tương đương `admin`, phục vụ kiểm thử nhanh toàn hệ thống |
| `hr` | `TmcPreview@2026!` | Nhân sự (`HR`, `EMPLOYEE`) | Quản lý nhân viên, Duyệt điều chỉnh công, Chốt kỳ lương |
| `guard` | `TmcPreview@2026!` | Bảo vệ (`GUARD`, `EMPLOYEE`) | Vận hành cổng, Sơ tán khẩn cấp, Kiosk quét QR |
| `emp` | `TmcPreview@2026!` | Nhân viên (`EMPLOYEE`) | Xem mã QR động cá nhân, xem công và gửi điều chỉnh công |
| `auditor` | `TmcPreview@2026!` | Kiểm toán (`AUDITOR`) | Xem & xuất nhật ký kiểm toán (chỉ đọc) |

*(Để trải nghiệm thêm vai trò `SUPERVISOR` hoặc `EXECUTIVE`, đăng nhập `admin` → vào **Quản trị** để tạo tài khoản mới và gán vai trò tương ứng.)*

#### Cách 2: Tự đăng ký tài khoản mới bằng Gmail

1. Tại màn hình đăng nhập (`http://127.0.0.1:5173`), chuyển sang tab **Đăng ký**.
2. Nhập tên hiển thị, địa chỉ `@gmail.com` và mật khẩu mạnh (**tối thiểu 12 ký tự**, gồm ít nhất 3/4 nhóm: chữ hoa, chữ thường, số, ký tự đặc biệt).
3. Kích hoạt tài khoản qua liên kết xác minh email *(ở chế độ preview cục bộ chưa cấu hình SMTP, liên kết xác minh sẽ hiển thị trực tiếp ngay trên màn hình để bạn bấm kích hoạt)*, sau đó quay lại đăng nhập bằng Gmail và mật khẩu vừa tạo.

### 4. Hướng dẫn thao tác nhanh các luồng chính

1. **Lấy mã QR & Quét qua cổng:**
   - Đăng nhập tài khoản `emp` → vào mục **Mã QR của tôi** để hiển thị mã QR động (tự động làm mới sau mỗi 60 giây).
   - Mở thêm một cửa sổ trình duyệt khác, đăng nhập tài khoản `guard` (hoặc `admin`) → vào mục **Kiosk quét QR** → chọn cổng và đưa mã QR vào camera để hệ thống xác thực và ghi nhận lượt vào/ra.
2. **Vận hành cổng & Sơ tán khẩn cấp:**
   - Đăng nhập `guard` → vào **Vận hành cổng** để xem trạng thái cổng, thực hiện mở cổng thủ công (có xác thực lại) hoặc bấm nút **Sơ tán khẩn cấp** khi có tình huống khẩn.
3. **Theo dõi công, duyệt điều chỉnh & xuất báo cáo:**
   - Đăng nhập `hr` hoặc `admin` → vào **Chấm công** để xem dữ liệu công theo ngày và phê duyệt các đề xuất điều chỉnh công.
   - Vào **Báo cáo & Kỳ lương** để chốt kỳ lương hoặc xuất bảng công ra file **CSV / XLSX / PDF**.
4. **Quản trị danh mục & thiết bị:**
   - Đăng nhập `admin` → vào **Quản trị** để thêm/cấu hình nhà máy, cổng, ca làm việc, ngày lễ, phân quyền truy cập và theo dõi trạng thái kết nối thiết bị.

### 5. Dừng hệ thống

```bash
cd tmc-system
docker compose -f compose.yml -f compose.preview.yml down
```

*(Thêm cờ `-v` ở cuối nếu muốn xóa toàn bộ dữ liệu mẫu và khởi tạo lại từ đầu.)*
