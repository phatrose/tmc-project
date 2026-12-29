package vn.tmc.central.attendanceprocessing.api;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

/**
 * PHỤ TRÁCH: Task 3.
 * VAI TRÒ: DTO bộ lọc khoảng thời gian theo CONTRACT-V1.md §2 & §10.
 * AttendanceFilter = {factoryId:UUID?, employeeId:UUID?, from:LocalDate, to:LocalDate, page:int, size:int}
 * 
 * QUY ƯỚC:
 * - Khoảng [from, to) là nửa mở: từ đầu ngày from đến trước đầu ngày to trong timezone nhà máy.
 * - from < to, tối đa 366 ngày.
 */
public record AttendanceFilter(
        UUID factoryId,
        UUID employeeId,
        LocalDate from,
        LocalDate to,
        int page,
        int size
) {
    public AttendanceFilter {
        if (from == null) throw new IllegalArgumentException("from: bắt buộc có dạng YYYY-MM-DD.");
        if (to == null) throw new IllegalArgumentException("to: bắt buộc có dạng YYYY-MM-DD.");
        if (!from.isBefore(to)) {
            throw new IllegalArgumentException("from: phải nhỏ hơn to.");
        }
        long days = ChronoUnit.DAYS.between(from, to);
        if (days > 366) {
            throw new IllegalArgumentException("from/to: khoảng tra cứu không được vượt quá 366 ngày.");
        }
        // Biên page/size thống nhất toàn API (400), không clamp lặng lẽ.
        vn.tmc.contracts.Pagination.validate(page, size);
    }
}
