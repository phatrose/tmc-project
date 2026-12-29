package vn.tmc.central;

import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import vn.tmc.central.attendanceprocessing.api.AttendanceQueries;
import vn.tmc.central.reportingaudit.api.ReportingSources;
import vn.tmc.central.systemadmin.api.Administration;
import vn.tmc.central.systemadmin.api.DeviceStatusView;
import vn.tmc.central.systemadmin.api.FactoryView;
import vn.tmc.central.usermgmt.api.*;

/**
 * PHỤ TRÁCH: Task 8 (REPORT-01).
 * Nối trực tiếp 6 ReportingSources provider từ public API của các module thật (usermgmt, attendanceprocessing, systemadmin)
 * cho mọi runtime profile (trừ profile platform-only), không dùng mock.
 */
@Configuration(proxyBeanMethods = false)
@Profile("!platform")
public class PreviewReportingConfiguration {

    private static final ActorContext SYSTEM_REPORTING_ACTOR = new ActorContext(
            "00000000-0000-4000-8000-000000000001",
            null,
            List.of(Role.ADMIN, Role.HR),
            List.of("employee.read", "attendance.read", "report.read", "payroll.close"),
            List.of(),
            List.of(),
            ActorContext.SCOPE_GLOBAL
    );

    static ActorContext actor(ReportingSources.ActorContext a) {
        return new ActorContext(a.userId(), a.employeeId(), a.roles(), a.permissions(),
                a.factoryIds(), a.departmentIds(), a.scope());
    }

    static UUID toUuid(String raw) {
        if (raw == null || raw.isBlank()) return UUID.nameUUIDFromBytes("unknown".getBytes(StandardCharsets.UTF_8));
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ignored) {
            return UUID.nameUUIDFromBytes(raw.trim().getBytes(StandardCharsets.UTF_8));
        }
    }

    @Bean
    @ConditionalOnMissingBean(ReportingSources.SessionQuery.class)
    ReportingSources.SessionQuery reportSessions(Authentication auth) {
        return token -> {
            var a = auth.getActorContext(token);
            return new ReportingSources.ActorContext(a.userId(), a.employeeId(), a.roles(), a.permissions(),
                    a.factoryIds(), a.departmentIds(), a.scope());
        };
    }

    @Bean
    @ConditionalOnMissingBean(ReportingSources.EmployeeSource.class)
    ReportingSources.EmployeeSource reportEmployees(EmployeeManagement employees) {
        return (a, id) -> {
            var e = employees.getEmployee(actor(a), id);
            return new ReportingSources.EmployeeInfo(e.id(), e.factoryId(), e.departmentId());
        };
    }

    @Bean
    @ConditionalOnMissingBean(ReportingSources.AttendanceSource.class)
    ReportingSources.AttendanceSource reportAttendance(AttendanceQueries queries) {
        return (a, f) -> {
            var p = queries.dailyRecords(actor(a),
                    new vn.tmc.central.attendanceprocessing.api.AttendanceFilter(
                            f.factoryId(), f.employeeId(), f.from(), f.to(), f.page(), f.size()));
            return new ReportingSources.Page<>(
                    p.items().stream().map(d -> new ReportingSources.DailyAttendance(
                            d.employeeId(), d.factoryId(), d.shiftId(), d.workDate(),
                            d.firstIn(), d.lastOut(), d.workedMinutes(), d.lateMinutes(),
                            d.earlyMinutes(), d.flags(), d.version())).toList(),
                    p.page(), p.size(), p.totalElements());
        };
    }

    @Bean
    @ConditionalOnMissingBean(ReportingSources.ConfigurationQuery.class)
    ReportingSources.ConfigurationQuery reportConfiguration(Administration administration,
            @Autowired(required = false) JdbcTemplate jdbcTemplate, Clock clock) {
        return new ReportingSources.ConfigurationQuery() {
            @Override
            public List<ReportingSources.FactoryView> factories() {
                return administration.findAllFactories().stream()
                        .map(f -> new ReportingSources.FactoryView(toUuid(f.id()), f.zoneId()))
                        .toList();
            }

            @Override
            public ReportingSources.FactorySnapshot snapshot(UUID factoryId) {
                FactoryView match = administration.findAllFactories().stream()
                        .filter(f -> toUuid(f.id()).equals(factoryId))
                        .findFirst()
                        .orElse(null);
                String zone = match != null ? match.zoneId() : "Asia/Ho_Chi_Minh";
                return new ReportingSources.FactorySnapshot(new ReportingSources.FactoryView(factoryId, zone), 1L);
            }

            @Override
            public List<ReportingSources.EdgeHealth> edgeHealth(UUID factoryId) {
                // Số pending/failed THẬT: hàng đợi do edge báo qua heartbeat
                // (admin_device_statuses.pending_count/failed_count, V015) cộng
                // xung đột sync chưa xử lý ở central.
                // Chưa từng báo cáo hàng đợi -> -1 (chưa biết), không coi là 0,
                // nên điều kiện chốt kỳ sẽ chặn. Heartbeat quá 90s -> OFFLINE.
                return administration.getDeviceStatuses(null).stream()
                        .filter(d -> "EDGE_NODE".equalsIgnoreCase(d.deviceType()))
                        .filter(d -> factoryId.toString().equals(d.factoryId())
                                || toUuid(d.factoryId()).equals(factoryId))
                        .map(d -> {
                            boolean online = "ONLINE".equalsIgnoreCase(d.status())
                                    && d.lastHeartbeatAt() != null
                                    && !d.lastHeartbeatAt().isBefore(clock.instant().minusSeconds(90));
                            int[] queue = edgeQueueCounts(jdbcTemplate, d.deviceId());
                            return new ReportingSources.EdgeHealth(
                                    toUuid(d.deviceId()),
                                    online ? "ONLINE" : "OFFLINE",
                                    queue[0], queue[1]);
                        })
                        .toList();
            }
        };
    }

    @Bean
    @ConditionalOnMissingBean(ReportingSources.RosterQuery.class)
    ReportingSources.RosterQuery reportRoster(EmployeeManagement employees,
            @Autowired(required = false) JdbcTemplate jdbcTemplate) {
        return (factoryId, date, zoneId) -> {
            // Mục 8: shiftIds thật từ policy_assignments còn hiệu lực trong ngày
            // (trước đây luôn Set.of() nên dashboard expected/absent luôn 0).
            Map<UUID, Set<UUID>> shiftsByEmployee = new HashMap<>();
            if (jdbcTemplate != null) {
                java.sql.Timestamp dayStart = java.sql.Timestamp.from(date.atStartOfDay(zoneId).toInstant());
                java.sql.Timestamp dayEnd = java.sql.Timestamp.from(date.plusDays(1).atStartOfDay(zoneId).toInstant());
                jdbcTemplate.query(
                        // Chỉ ca còn trong danh mục admin_shifts, đang active và
                        // cùng nhà máy với nhân viên mới tính là có ca hôm nay;
                        // valid_until là mốc loại trừ (hết hạn đúng đầu ngày = không còn hiệu lực).
                        "SELECT pa.employee_id, pas.shift_id FROM policy_assignments pa "
                                + "JOIN policy_assignment_shifts pas ON pas.assignment_id = pa.id "
                                + "JOIN employees e ON e.id = pa.employee_id AND e.active = TRUE "
                                + "JOIN admin_shifts s ON s.id = pas.shift_id AND s.active = TRUE "
                                + "AND s.factory_id = e.factory_id "
                                + "WHERE pa.valid_from < ? AND (pa.valid_until IS NULL OR pa.valid_until > ?)",
                        rs -> {
                            shiftsByEmployee
                                    .computeIfAbsent(toUuid(rs.getString(1)), k -> new HashSet<>())
                                    .add(toUuid(rs.getString(2)));
                        }, dayEnd, dayStart);
            }
            List<ReportingSources.RosterEntry> entries = new ArrayList<>();
            int page = 0;
            while (true) {
                var res = employees.listEmployees(SYSTEM_REPORTING_ACTOR, null, null, true, page, 100);
                for (EmployeeView e : res.items()) {
                    if (toUuid(e.factoryId()).equals(factoryId)) {
                        entries.add(new ReportingSources.RosterEntry(
                                toUuid(e.id()),
                                e.departmentId() == null ? null : toUuid(e.departmentId()),
                                e.active(),
                                shiftsByEmployee.getOrDefault(toUuid(e.id()), Set.of())));
                    }
                }
                if (res.items().size() < 100 || (long) (page + 1) * 100 >= res.totalElements()) break;
                page++;
            }
            return entries;
        };
    }

    @Bean
    @ConditionalOnMissingBean(ReportingSources.PayrollAttendance.class)
    ReportingSources.PayrollAttendance reportPayrollAttendance(AttendanceQueries queries, Clock clock,
            @Autowired(required = false) JdbcTemplate jdbcTemplate) {
        return new ReportingSources.PayrollAttendance() {
            // Không giữ trạng thái chốt kỳ trong RAM: nguồn sự thật là
            // payroll_periods trong DB, PayrollExportService cập nhật trạng
            // thái CLOSED/REOPENED trong cùng transaction với snapshot/audit,
            // và PeriodLockGuard đọc trực tiếp bảng đó khi ghi công.

            @Override
            public ReportingSources.PayrollAttendanceSnapshot freeze(UUID factoryId, YearMonth period, int periodVersion) {
                LocalDate from = period.atDay(1);
                LocalDate to = period.plusMonths(1).atDay(1);
                List<ReportingSources.DailyAttendance> rows = new ArrayList<>();
                int page = 0;
                while (true) {
                    var p = queries.dailyRecords(SYSTEM_REPORTING_ACTOR,
                            new vn.tmc.central.attendanceprocessing.api.AttendanceFilter(factoryId, null, from, to, page, 100));
                    for (var d : p.items()) {
                        rows.add(new ReportingSources.DailyAttendance(
                                d.employeeId(), d.factoryId(), d.shiftId(), d.workDate(),
                                d.firstIn(), d.lastOut(), d.workedMinutes(), d.lateMinutes(),
                                d.earlyMinutes(), d.flags(), d.version()));
                    }
                    if (p.items().size() < 100 || (long) (page + 1) * 100 >= p.totalElements()) break;
                    page++;
                }
                return new ReportingSources.PayrollAttendanceSnapshot(factoryId, period, periodVersion, clock.instant(), rows);
            }

            @Override
            public void reopen(UUID factoryId, YearMonth period, int periodVersion) {
                // Trạng thái REOPENED do PayrollExportService ghi vào
                // payroll_periods (kèm period_history + audit) trong cùng
                // transaction; không còn bản sao RAM cần xóa.
            }

            @Override
            public Optional<YearMonth> firstKnownPeriod(UUID factoryId) {
                // Kỳ sớm nhất có dữ liệu thật (daily/event/kỳ đã biết), không
                // lấy sự kiện mới nhất trong 7 ngày như trước (bỏ qua kỳ cũ).
                // Không có dữ liệu -> empty, không tự bịa kỳ hiện tại.
                if (jdbcTemplate == null) {
                    return Optional.empty();
                }
                ZoneId zone = ZoneId.of("Asia/Ho_Chi_Minh");
                List<YearMonth> candidates = new ArrayList<>();
                try {
                    var workDate = jdbcTemplate.queryForObject(
                            "SELECT MIN(work_date) FROM daily_attendance_records WHERE factory_id = ?",
                            java.sql.Date.class, factoryId);
                    if (workDate != null) candidates.add(YearMonth.from(workDate.toLocalDate()));
                    var observed = jdbcTemplate.queryForObject(
                            "SELECT MIN(observed_at) FROM attendance_events WHERE factory_id = ?",
                            java.sql.Timestamp.class, factoryId);
                    if (observed != null) {
                        candidates.add(YearMonth.from(observed.toInstant().atZone(zone)));
                    }
                    var period = jdbcTemplate.queryForObject(
                            "SELECT MIN(period) FROM payroll_periods WHERE factory_id = ?",
                            String.class, factoryId);
                    if (period != null) candidates.add(YearMonth.parse(period));
                } catch (RuntimeException failure) {
                    return Optional.empty();
                }
                return candidates.stream().min(Comparator.naturalOrder());
            }
        };
    }

    /**
     * @return {pending, failed}; -1 nghĩa là chưa biết (edge chưa từng báo
     *         cáo hàng đợi hoặc không đọc được DB), không phải 0.
     */
    static int[] edgeQueueCounts(JdbcTemplate jdbc, String deviceId) {
        if (jdbc == null) {
            return new int[]{-1, -1};
        }
        String edgeUuid = toUuid(deviceId).toString();
        try {
            var rows = jdbc.query(
                    "SELECT pending_count, failed_count FROM admin_device_statuses WHERE device_id = ?",
                    (rs, row) -> new Integer[]{
                            (Integer) rs.getObject("pending_count"),
                            (Integer) rs.getObject("failed_count")},
                    deviceId);
            if (rows.isEmpty() || rows.get(0)[0] == null || rows.get(0)[1] == null) {
                return new int[]{-1, -1};
            }
            int pending = rows.get(0)[0];
            int failed = rows.get(0)[1];
            // Xung đột sync chưa xử lý ở central tính vào failed, trừ dấu vết
            // PERIOD_CLOSED (đã theo dõi riêng ở late_event_rejections, thuộc
            // kỳ đã đóng nên không chặn chốt các kỳ sau).
            Integer conflicts = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM sync_conflicts WHERE edge_id IN (?, ?) "
                            + "AND id NOT LIKE 'CONF-PERIOD-%'",
                    Integer.class, deviceId, edgeUuid);
            if (conflicts != null) failed += conflicts;
            return new int[]{pending, failed};
        } catch (RuntimeException failure) {
            return new int[]{-1, -1};
        }
    }
}
