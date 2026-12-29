package vn.tmc.central.attendanceprocessing.internal.repository;

import vn.tmc.central.attendanceprocessing.internal.model.AdjustmentHistory;
import vn.tmc.central.attendanceprocessing.internal.model.Attendance;
import vn.tmc.central.attendanceprocessing.internal.model.AttendanceAdjustment;
import vn.tmc.central.attendanceprocessing.internal.model.AttendanceEvent;
import vn.tmc.central.attendanceprocessing.internal.model.DailyAttendanceRecord;
import vn.tmc.central.attendanceprocessing.internal.model.SyncConflict;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * PHỤ TRÁCH: Task 3.
 * Triển khai in-memory thread-safe của các repository chấm công theo CONTRACT-V1.md.
 */
public class InMemoryAttendanceRepository implements
        AttendanceRepository,
        DailyAttendanceRepository,
        AttendanceAdjustmentRepository,
        SyncConflictRepository {

    private static final Comparator<AttendanceEvent> EVENT_WIRE_ORDER =
            Comparator.comparing(AttendanceEvent::getObservedAt, Comparator.reverseOrder())
                    .thenComparing(AttendanceEvent::getEventId, Comparator.reverseOrder());

    private final Map<UUID, AttendanceEvent> eventsByUuid = new ConcurrentHashMap<>();
    private final Map<String, AttendanceEvent> eventsByEdgeAndSeq = new ConcurrentHashMap<>();
    private final Map<UUID, AttendanceEvent> eventsByJti = new ConcurrentHashMap<>();
    private final Map<String, DailyAttendanceRecord> dailyRecords = new ConcurrentHashMap<>();
    private final Map<UUID, AttendanceAdjustment> adjustments = new ConcurrentHashMap<>();
    private final List<AdjustmentHistory> adjustmentHistories = new CopyOnWriteArrayList<>();
    private final List<SyncConflict> syncConflicts = new CopyOnWriteArrayList<>();
    private final Map<String, Long> lastContiguousSequence = new ConcurrentHashMap<>();
    private final Map<String, Attendance> legacyAttendances = new ConcurrentHashMap<>();
    /** Mục 6: dấu vết event đã áp dụng vào công ngày (bản JDBC: bảng attendance_event_daily_applications). */
    private final Set<UUID> dailyAppliedEventIds = ConcurrentHashMap.newKeySet();

    // --- AttendanceRepository ---

    @Override
    public Optional<AttendanceEvent> findByEventId(UUID eventId) {
        if (eventId == null) return Optional.empty();
        return Optional.ofNullable(eventsByUuid.get(eventId));
    }

    @Override
    public boolean existsByEventId(UUID eventId) {
        if (eventId == null) return false;
        return eventsByUuid.containsKey(eventId);
    }

    @Override
    public Optional<AttendanceEvent> findByEdgeIdAndSequenceNo(UUID edgeId, long sequenceNo) {
        if (edgeId == null) return Optional.empty();
        return Optional.ofNullable(eventsByEdgeAndSeq.get(edgeId + ":" + sequenceNo));
    }

    @Override
    public boolean saveEvent(AttendanceEvent event) {
        if (event == null) return false;
        boolean inserted = eventsByUuid.putIfAbsent(event.getEventId(), event) == null;
        if (inserted) {
            eventsByEdgeAndSeq.putIfAbsent(event.getEdgeId() + ":" + event.getSequenceNo(), event);
            if (event.getJti() != null) {
                eventsByJti.putIfAbsent(event.getJti(), event);
            }
        }
        return inserted;
    }

    @Override
    public boolean isDailyApplied(UUID eventId) {
        return eventId != null && dailyAppliedEventIds.contains(eventId);
    }

    @Override
    public void markDailyApplied(AttendanceEvent event, LocalDate workDate) {
        if (event != null && event.getEventId() != null) {
            dailyAppliedEventIds.add(event.getEventId());
        }
    }

    @Override
    public List<AttendanceEvent> findByEmployeeIdAndDateRange(UUID employeeId, Instant from, Instant to) {
        return eventsByUuid.values().stream()
                .filter(e -> employeeId == null || employeeId.equals(e.getEmployeeId()))
                .filter(e -> (from == null || !e.getObservedAt().isBefore(from)) &&
                             (to == null || e.getObservedAt().isBefore(to)))
                .sorted(EVENT_WIRE_ORDER)
                .toList();
    }

    @Override
    public List<AttendanceEvent> findByFactoryIdAndDateRange(UUID factoryId, Instant from, Instant to) {
        return eventsByUuid.values().stream()
                .filter(e -> factoryId == null || factoryId.equals(e.getFactoryId()))
                .filter(e -> (from == null || !e.getObservedAt().isBefore(from)) &&
                             (to == null || e.getObservedAt().isBefore(to)))
                .sorted(EVENT_WIRE_ORDER)
                .toList();
    }

    @Override
    public List<AttendanceEvent> findByJti(UUID jti) {
        if (jti == null) return List.of();
        return eventsByUuid.values().stream()
                .filter(e -> jti.equals(e.getJti()))
                .toList();
    }

    @Override
    public Optional<AttendanceEvent> findLastByEmployeeId(UUID employeeId) {
        if (employeeId == null) return Optional.empty();
        return eventsByUuid.values().stream()
                .filter(e -> employeeId.equals(e.getEmployeeId()) && e.getDirection() != null)
                .max(Comparator.comparing(AttendanceEvent::getObservedAt)
                        .thenComparing(AttendanceEvent::getReceivedAt)
                        .thenComparing(AttendanceEvent::getEventId));
    }

    @Override
    public long nextSequenceNo(UUID edgeId) {
        if (edgeId == null) return 1L;
        return eventsByUuid.values().stream()
                .filter(e -> edgeId.equals(e.getEdgeId()))
                .mapToLong(AttendanceEvent::getSequenceNo)
                .max().orElse(0L) + 1L;
    }

    @Override
    public List<AttendanceEvent> findLatestEventsByFactoryId(UUID factoryId) {
        return eventsByUuid.values().stream()
                .filter(e -> factoryId == null || factoryId.equals(e.getFactoryId()))
                .sorted(EVENT_WIRE_ORDER)
                .toList();
    }

    @Override
    public Optional<Attendance> findById(String id) {
        return Optional.ofNullable(legacyAttendances.get(id));
    }

    @Override
    public void save(Attendance value) {
        if (value != null && value.eventId() != null) {
            legacyAttendances.put(value.eventId(), value);
        }
    }

    // --- DailyAttendanceRepository ---

    @Override
    public Optional<DailyAttendanceRecord> findByEmployeeIdAndWorkDate(UUID employeeId, LocalDate workDate) {
        String key = employeeId + "_" + workDate;
        return Optional.ofNullable(dailyRecords.get(key));
    }

    @Override
    public List<DailyAttendanceRecord> findByEmployeeIdAndDateRange(UUID employeeId, LocalDate fromDate, LocalDate toDate) {
        return dailyRecords.values().stream()
                .filter(r -> employeeId == null || employeeId.equals(r.getEmployeeId()))
                .filter(r -> (fromDate == null || !r.getWorkDate().isBefore(fromDate)) &&
                             (toDate == null || r.getWorkDate().isBefore(toDate)))
                .sorted(Comparator.comparing(DailyAttendanceRecord::getWorkDate))
                .toList();
    }

    @Override
    public List<DailyAttendanceRecord> findByFactoryIdAndDateRange(UUID factoryId, LocalDate fromDate, LocalDate toDate) {
        return dailyRecords.values().stream()
                .filter(r -> factoryId == null || factoryId.equals(r.getFactoryId()))
                .filter(r -> (fromDate == null || !r.getWorkDate().isBefore(fromDate)) &&
                             (toDate == null || r.getWorkDate().isBefore(toDate)))
                .sorted(Comparator.comparing(DailyAttendanceRecord::getWorkDate))
                .toList();
    }

    @Override
    public boolean save(DailyAttendanceRecord record) {
        if (record == null) return false;
        String key = record.getEmployeeId() + "_" + record.getWorkDate();
        // Kiểm tra version lạc quan như bản JDBC: bản ghi khác object mà
        // version không phải version hiện tại + 1 là bản cũ (lost-update).
        // Cùng một object (find trả về chính object đã lưu) thì đã mutate tại
        // chỗ nên luôn chấp nhận.
        boolean[] accepted = {true};
        dailyRecords.compute(key, (k, existing) -> {
            if (existing == null || existing == record
                    || record.getVersion() == existing.getVersion() + 1) {
                return record;
            }
            accepted[0] = false;
            return existing;
        });
        return accepted[0];
    }

    // --- AttendanceAdjustmentRepository ---

    @Override
    public Optional<AttendanceAdjustment> findAdjustmentById(UUID id) {
        if (id == null) return Optional.empty();
        return Optional.ofNullable(adjustments.get(id));
    }

    @Override
    public List<AttendanceAdjustment> findByEmployeeId(UUID employeeId) {
        return adjustments.values().stream()
                .filter(a -> employeeId == null || employeeId.equals(a.getEmployeeId()))
                .sorted(Comparator.comparing(AttendanceAdjustment::getCreatedAt).reversed())
                .toList();
    }

    @Override
    public List<AttendanceAdjustment> findByState(String state) {
        return adjustments.values().stream()
                .filter(a -> state == null || a.getState().equalsIgnoreCase(state))
                .sorted(Comparator.comparing(AttendanceAdjustment::getCreatedAt).reversed())
                .toList();
    }

    @Override
    public List<AttendanceAdjustment> findAll() {
        return adjustments.values().stream()
                .sorted(Comparator.comparing(AttendanceAdjustment::getCreatedAt).reversed())
                .toList();
    }

    @Override
    public boolean save(AttendanceAdjustment adjustment) {
        if (adjustment == null || adjustment.getId() == null) return false;
        boolean[] accepted = {true};
        adjustments.compute(adjustment.getId(), (k, existing) -> {
            if (existing == null || existing == adjustment
                    || adjustment.getVersion() == existing.getVersion() + 1) {
                return adjustment;
            }
            accepted[0] = false;
            return existing;
        });
        return accepted[0];
    }

    @Override
    public void saveHistory(AdjustmentHistory history) {
        if (history != null) {
            adjustmentHistories.add(history);
        }
    }

    @Override
    public List<AdjustmentHistory> findHistoriesByAdjustmentId(UUID adjustmentId) {
        return adjustmentHistories.stream()
                .filter(h -> adjustmentId.toString().equals(h.getAdjustmentId()))
                .sorted(Comparator.comparing(AdjustmentHistory::getTimestamp))
                .toList();
    }

    // --- SyncConflictRepository ---

    @Override
    public void recordConflict(SyncConflict conflict) {
        // Cùng id thì bỏ qua, khớp ON CONFLICT (id) DO NOTHING của bản JDBC:
        // retry không tạo bản ghi xung đột trùng.
        if (conflict != null && syncConflicts.stream().noneMatch(c -> c.getId().equals(conflict.getId()))) {
            syncConflicts.add(conflict);
        }
    }

    @Override
    public List<SyncConflict> findConflicts() {
        return List.copyOf(syncConflicts);
    }

    @Override
    public long getLastContiguousSequenceNo(String edgeId) {
        if (edgeId == null) return 0;
        return lastContiguousSequence.getOrDefault(edgeId, 0L);
    }

    @Override
    public void updateLastContiguousSequenceNo(String edgeId, long sequenceNo) {
        if (edgeId != null) {
            lastContiguousSequence.put(edgeId, sequenceNo);
        }
    }
}
