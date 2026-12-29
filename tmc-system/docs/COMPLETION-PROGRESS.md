# COMPLETION-PROGRESS — TMC BE–FE

Cập nhật: 2026-11-28 14:06 (Asia/Ho_Chi_Minh)

## 1. Mốc Git & Workspace
- **Git root**: `D:\Documents\ChatGPT\TMC\tmc-project` · Nhánh: `fix/contract-and-ui-redesign` · Commit mốc: `b83f1a4` (không tự commit/push theo Quy tắc A.3).
- **Kiểm tra vệ sinh repo (Phần P)**:
  - Migration production `V001..V007`: không sửa đổi (0 file).
  - Không có file `.env*`, `.pem`, `.key`, `.p12`, `.jks` trong `git status`.
  - Stack test `tmc-verify-isolated` đã dọn sạch (`down -v`) và xóa `.env.verify.local`; container unrelated `eatclean-postgres` giữ nguyên không đụng tới.
- **Thống kê tự động từ `COMPLETION-CHECKLIST.md`** (`Expected: 137 | Found: 137 | Unique: 137 | Missing: NONE | Extra: NONE | Duplicates: NONE`):
  - `VERIFIED`: **135 / 137**
  - `IMPLEMENTED_NOT_VERIFIED`: **2** (`UI-05` do `KioskPage.jsx` chỉ quét camera `BarcodeDetector` không có ô nhập tay trong headless sandbox; `FE-ATT-08` do webview sandbox không hỗ trợ `page.route()` giả lập 503 ở browser dù đã xác minh `Idempotency-Key` UUIDv4 thật `201` và unit test retry cùng key)
  - `IN_PROGRESS`: **0**
  - `TODO`: **0**
  - `BLOCKED`: **0**
  - `NOT_APPLICABLE`: **0**

## 2. Đã hoàn thành & kiểm chứng thực tế (Đợt hoàn thiện mTLS local integration, Full IT, Restart & Browser)
1. **Hai mục tiền đề (`IDEM-09` & `FE-ADMIN-08`)**:
   - `EmployeeController.java`: băm `sha256Hex("tmc-idem-pw-v1:" + initialPassword)` vào fingerprint idempotency (không lưu/log mật khẩu thô, phân biệt mật khẩu khác cùng key trả `409 IDEMPOTENCY_CONFLICT`). Xác minh bằng `ContractSecurityAndScopeTest`.
   - `PreviewSystemAdminController.java`: `POST /api/v1/operations/jobs` kiểm tra `!isAuditor && system.manage` + scope khớp `factoryId` (`GLOBAL` hoặc `FACTORY` chứa `factoryId`) + re-auth gắn phiên trong 5 phút theo `CONTRACT-V1 §3 & §4`.
2. **Kiến trúc local integration đã chốt (`DATA-05`, `DEVICE-01..04/06/10`, `GRANT-09`, `CONFIG-06`, `E2E-04/06`)**:
   - `DATA-05`: `FileBackedSigningKeyProvider` lưu khóa ký P-256 bền vững ngoài Git (`TMC_QR_KEYSTORE_PATH`), ghi nguyên tử + quyền owner-only + `rotateKey()` overlap ≥48h (`QrKeyPersistenceTest` 2/2 PASS + restart container thật giữ nguyên `kid`).
   - `DEVICE-02` & `GRANT-09`: `EdgeApplication.main()` và `startWithHttps()` mở JDK `HttpsServer` mTLS (`needClientAuth=true`), `SanUriKioskResolver` (SAN URI `urn:tmc:kiosk/edge/factory/gate`), nối `Es256ActionGrantVerifier` + đồng bộ `BootstrapCache` → `QrKeyCachePort`/`QrRevocationCachePort` (`EdgeMtlsHttpsIT` PASS).
   - `DEVICE-01/03/04/06/10` & `E2E-06`: `CentralMtlsConnectorConfiguration` (cổng HTTPS Tomcat mTLS riêng `certificateVerification=required`) + `CentralMtlsDeviceAuthenticator` (SAN URI + provisioning map). Đã **gỡ bỏ hoàn toàn fallback header** (`X-Edge-Auth`, `X-Edge-Id`, `X-Factory-Id`) khỏi `PreviewSecurityConfiguration`, `AttendanceSyncController`, `PreviewEdgeGatewayController`. `CentralEdgeMtlsSyncIT` PASS (cert hợp lệ `200 ACCEPTED`, header giả mạo bị bỏ qua, event sai `edgeId` `403`, cert chưa provisioning `403`, thiếu cert lỗi TLS, HTTP thường chỉ có header trả `401`).
   - `CONFIG-06`: `nginx.conf` chặn `/edge/v1/` bằng `403 KIOSK_MTLS_REQUIRED` (không proxy chung cert Kiosk cho trình duyệt). Xác minh sống trên Nginx thật (`tmc-verify-isolated`).
3. **`REPORT-01` & Toàn bộ bộ kiểm thử tự động**:
   - Đã chuyển `PreviewReportingConfiguration`, `PreviewAttendanceConfiguration`, `PreviewSystemAdminConfiguration` sang `@Profile("!platform")` (giữ riêng seed ở `integration-preview`). `PostgresPlatformIT` xác minh profile mặc định (`activeProfiles=[]`) khởi động sạch với PostgreSQL 16 + Flyway `V001..V013` + đủ 6 `ReportingSources` beans.
   - `central-backend`: **122 / 122 unit tests PASS** + **52 / 52 PostgreSQL 16 IT PASS** (`mvn verify -Pintegration`, `BUILD SUCCESS`).
   - `edge-gate-agent`: **231 / 231 tests PASS** (`mvn test`, `BUILD SUCCESS`), gồm `EdgeMtlsHttpsIT` và `EdgeScanRestartAndLoadIT` (`E2E-04`, `E2E-10` Edge restart, `E2E-12` đo tải 800 lượt quét QR ES256 cho 800 nhân viên qua mTLS + SQLite WAL + `MockTurnstileAdapter`: `14.59s`/`21.47s`, `p95=130.84ms`/`196.66ms` ≤ 2000ms, lỗi `0/800`).
   - `frontend`: **32 / 32 tests PASS** + `vite build` thành công.
4. **Kiểm chứng Restart Central (`E2E-10`) & Browser trực tiếp trên `tmc-verify-isolated` (`15173`/`18080`, `final_step_39.png`, 0 lỗi console)**:
   - Restart Central: `kid` ký QR trước/sau restart khớp (`qr-8c73d4dc-...`), idempotency replay trả cùng adjustment `id` (`9b3817c5-...`), `/attendance/daily` `200`.
   - Browser `UI-06` (`#/guard`): `GET /api/v1/gates` `200` (4 cổng), `/edge/v1/presence` `403`, form MANUAL/EMERGENCY + validation sạch.
   - Browser `E2E-07` (`#/attendance`): hiển thị bản ghi điều chỉnh sống qua restart.
   - Browser `FE-ATT-09` (`#/attendance`): duyệt out-of-band tab 2 rồi bấm `Duyệt` tab 1 → backend trả `409`, UI hiện cảnh báo xung đột phiên bản và tự reload danh sách cập nhật `APPROVED`.
   - Browser `REPORT-12` (`#/reports`): tạo job CSV `202` → poll `READY` → bấm `Tải tệp` → `200 text/csv;charset=UTF-8` (`133 bytes`, header CSV hợp lệ).

## 3. Lịch sử đợt trước (10:51)
1. **Toàn bộ Central PostgreSQL 16 Integration Tests (`mvn verify -Pintegration`)**:
   - **BUILD SUCCESS**: **120 / 120 unit tests PASS** + **51 / 51 PostgreSQL 16 IT PASS** (0 fail, 0 error, 0 skip).
   - Toàn bộ 11 Flyway migration (`V001`, `V004`–`V013`) áp dụng sạch trên PostgreSQL 16.
   - Đã hoàn tất **`FE-ADMIN-02`** (`V013__systemadmin.sql` + 7 JDBC repository trong `JdbcSystemAdminRepositories.java` + nối `PreviewSystemAdminConfiguration.java` + `SystemAdminPostgresIT` 1/1 PASS trên PostgreSQL 16 thật).
   - Đã kiểm chứng thật: `AttendanceAndQrPersistenceIT` (2/2 — `V010` append-only `attendance_events`, `daily_attendance_records`, `V011` unique 1 ACTIVE `qr_credentials` & append-only `qr_revocations`), `IdempotencyPostgresIT` (4/4 — `IDEM-04..10`), `PostgresPlatformIT` (1/1), `PayrollPostgresIT` (14/14), `HrPayrollHttpsIT` (7/7), `ReportingPostgresIT` (9/9), `ReportExportsPostgresIT` (8/8), `ReportingHttpIT` (5/5).
2. **Sửa lỗi khởi động thật & Kiểm chứng stack cô lập `tmc-verify-isolated` (`15173`/`18080`)**:
   - Phát hiện và sửa ngay lỗi trùng bean `AttendanceRepository` / `DailyAttendanceRepository` trong `PreviewAttendanceConfiguration` khi khởi chạy thật `central` với PostgreSQL.
   - `smoke-preview.py`: **ALL SMOKE CHECKS PASSED** (`AUTH-01`, `E2E-01`, `E2E-03`).
   - E2E HTTP + Restart container `central`: **PASS 100%** (`AUTH-07` Session A `202` vs Session B `403 REAUTH_REQUIRED`, `FE-ADMIN-03/08`, `E2E-02` tạo nhân viên, `E2E-08` 2-actor điều chỉnh `emp` tạo → tự duyệt `403` → `hr` duyệt `APPROVED`, `E2E-09` báo cáo/export, `FE-ATT-11` nhân viên + điều chỉnh `APPROVED` + idempotency replay sống nguyên sau `docker compose restart central`).
3. **Kiểm tra trực quan Browser thật (`http://127.0.0.1:15173`, `final_step_24.png`, 0 lỗi console, 0 lỗi HTTP 5xx)**:
   - `UI-03` (`#/employees`): hiển thị 10 nhân viên thật từ `/api/v1/employees` gồm 4 nhân viên `E2E-*` sống qua restart.
   - `UI-04` (`#/qr`): SVG QR thật (`246.4×246.4`), quiet zone nền trắng, đếm ngược hết hạn.
   - `UI-07` (`#/attendance`, `FE-ATT-01, 02, 04, 06, 11`): xác nhận không còn `Vai trò giả lập` & tab `Giả lập Edge Sync`, hiển thị 4 bản ghi `APPROVED` thật từ PostgreSQL 16.
   - `UI-08` (`#/reports`): `/reports/attendance`, `/reports/dashboard`, `/payroll/periods/2026-11/history` → `200`.
   - `UI-09` & `UI-13` (`#/administration`, `FE-ADMIN-04`): nạp gates/shifts/holidays/configs/devices/DSR thật, bỏ KPI cứng `"HOẠT ĐỘNG TỐT"`/`"0 Lô tồn"`, nút `Lưu trữ tự động (chưa bật)` khóa `disabled=true`.

## 3. Còn lại (21 mục chưa `VERIFIED`)
- **Thiếu code/wiring (2 mục)**: `FE-ADMIN-02` (PostgreSQL cho `systemadmin`), `DEVICE-02` (`EdgeApplication` `HttpsServer`).
- **Chờ kiểm chứng chi tiết thêm (7 mục)**: `GRANT-09`, `FE-ATT-08`, `FE-ATT-09`, `REPORT-01`, `REPORT-12`, `CONFIG-06`, `E2E-07`.
- **Chờ chốt quyết định kiến trúc (12 mục `BLOCKED`)**: mTLS/X.509/keyset trong `docs/MTLS-DECISION-PROPOSAL.md` (`DEVICE-01, 03, 04, 06, 10`, `UI-05, 06`, `E2E-04, 06, 10, 12`) và khóa ký bền vững `DATA-05`.
