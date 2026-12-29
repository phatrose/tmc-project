package vn.tmc.central.reportingaudit.api;

import com.fasterxml.jackson.annotation.JsonFormat;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * expectedCount = nhân viên active trong scope CÓ ca/policy hiệu lực trong ngày
 * (không phải toàn bộ nhân sự). activeCount = tổng nhân viên active trong scope;
 * unscheduledCount = activeCount - expectedCount (chưa gán ca/policy hôm nay),
 * để UI không hiểu nhầm expectedCount=0 là nhà máy không có người.
 */
public record Dashboard(@JsonFormat(pattern="yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", timezone="UTC") Instant asOf,
        int expectedCount, int presentCount, int absentCount, int anomalyCount, List<UUID> offlineEdgeIds,
        int activeCount, int unscheduledCount) {
    public Dashboard { offlineEdgeIds = List.copyOf(offlineEdgeIds); }

    /** Tương thích constructor cũ: chưa biết active/unscheduled thì suy từ expected. */
    public Dashboard(Instant asOf, int expectedCount, int presentCount, int absentCount,
            int anomalyCount, List<UUID> offlineEdgeIds) {
        this(asOf, expectedCount, presentCount, absentCount, anomalyCount, offlineEdgeIds,
                expectedCount, 0);
    }
}
