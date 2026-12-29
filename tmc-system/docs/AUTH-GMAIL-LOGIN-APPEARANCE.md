# Tài khoản, đăng ký Gmail, quên mật khẩu, ảnh đăng nhập

## Đăng nhập preview (6 tài khoản mẫu)

- Tài khoản: `preview.admin`, `admin`, `hr`, `guard`, `auditor`, `emp` — dùng chung một mật khẩu preview mạnh.
- Mật khẩu nằm trong file gitignored `tmc-system/.env.verify.local`, key `TMC_PREVIEW_PASSWORD`. Mở file đó trên máy local để xem; không commit, không gửi qua chat.
- Mỗi lần khởi động profile `integration-preview`, hệ thống cập nhật hash của 6 tài khoản mẫu theo env này. Muốn xoay mật khẩu: đổi giá trị key (tối thiểu 16 ký tự) rồi restart central với cả hai compose:
  `docker compose -f compose.yml -f compose.preview.yml up -d --build`
- Profile production không chạy seed preview.

## Đăng ký bằng Gmail

- Form tab **Đăng ký** ở trang đăng nhập: tên hiển thị, Gmail `@gmail.com`, mật khẩu tối thiểu 12 ký tự gồm ít nhất 3/4 nhóm (hoa/thường/số/đặc biệt).
- Tài khoản mới: role `EMPLOYEE`, scope `SELF`, trạng thái chờ xác minh email. Chưa xác minh thì chưa đăng nhập được.
- Token xác minh: một lần, hạn 24 giờ, DB chỉ lưu SHA-256 hash.
- Endpoint: `POST /api/v1/auth/register`, `POST /api/v1/auth/resend-verification`, `POST /api/v1/auth/verify-email`.

## Quên mật khẩu

- Link **Quên mật khẩu?** ở tab Đăng nhập. Phản hồi đồng nhất dù email có tồn tại hay không (chống dò email).
- Token đặt lại: một lần, hạn 45 phút, DB chỉ lưu hash. Đặt lại xong mọi phiên cũ bị đăng xuất, mọi token cũ bị vô hiệu, email được coi như đã xác minh (mở được link trong hộp thư).
- Endpoint: `POST /api/v1/auth/forgot-password`, `POST /api/v1/auth/reset-password`.
- Rate-limit riêng cho đăng ký/xác minh/quên/đặt lại (5 lượt/15 phút theo email, 20 lượt/15 phút theo IP, khóa tạm tăng dần) + audit; không ghi mật khẩu/token vào log/audit.

## Cấu hình SMTP (bắt buộc để gửi email thật)

Chưa cấu hình SMTP thì hệ thống **không giả vờ gửi**: phản hồi ghi `emailDelivery: NOT_CONFIGURED`, tài khoản đăng ký ở trạng thái chờ xác minh.

Đặt trong `tmc-system/.env` (gitignored, xem mẫu `.env.example`):

```
TMC_SMTP_HOST=smtp.gmail.com
TMC_SMTP_PORT=587
TMC_SMTP_USERNAME=<gmail gui cua he thong>
TMC_SMTP_PASSWORD=<Google App Password>
TMC_SMTP_FROM=<gmail gui cua he thong>
TMC_SMTP_AUTH=true
TMC_SMTP_STARTTLS=true
TMC_PUBLIC_BASE_URL=http://127.0.0.1:5173
```

Lưu ý: `TMC_SMTP_PASSWORD` là **App Password** của Google (bật xác minh 2 bước rồi tạo), không phải mật khẩu Gmail thường. Khi triển khai thật, đổi `TMC_PUBLIC_BASE_URL` thành domain HTTPS của frontend để link trong email đúng.

## Đổi ảnh trang đăng nhập

- Mặc định: pattern/gradient TMC Control Room (Midnight Navy, lưới hairline, điểm live lime), logo TMC hình học giữ nguyên.
- Quản trị (role `ADMIN`): đăng nhập rồi mở trang **Đăng nhập** trong workspace — panel "Ảnh trang đăng nhập (quản trị)" cho phép:
  - dán URL ảnh HTTPS rồi **Lưu URL**, hoặc
  - upload file JPEG/PNG/WebP tối đa 5 MB (kiểm tra magic bytes, lưu bền trong DB), hoặc
  - **Về mặc định** để xóa ảnh tùy chỉnh.
- Endpoint: `GET /api/v1/auth/login-appearance` (public), `GET /api/v1/auth/login-appearance/image` (public), `PUT/DELETE /api/v1/auth/login-appearance` và `POST /api/v1/auth/login-appearance/image` (chỉ ADMIN; cookie-auth vẫn cần header `X-TMC-CSRF: 1` như mọi mutation).

## Giới hạn còn lại

- Chưa có SMTP thật trên máy preview nên email xác minh/đặt lại chưa gửi được; luồng token đã kiểm chứng qua DB/script nội bộ.
- Tài khoản đăng ký Gmail chưa gắn hồ sơ nhân viên/nhà máy; quản trị cần cấp scope/factory/department trong quản lý tài khoản nếu muốn dùng chấm công theo nhà máy.
- Rate-limit đếm trong một instance central (trạng thái lưu DB); chạy nhiều instance cần khóa ở tầng DB/Redis.
