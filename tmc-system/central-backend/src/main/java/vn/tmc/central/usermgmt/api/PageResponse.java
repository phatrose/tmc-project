package vn.tmc.central.usermgmt.api;

import java.util.List;

/**
 * PHỤ TRÁCH: Task 1.
 * Cấu trúc phân trang danh sách chuẩn theo CONTRACT-V1.md §2.
 * Shape wire: { items: T[], page: int, size: int, totalElements: int, totalPages: int }
 */
public record PageResponse<T>(
        List<T> items,
        int page,
        int size,
        long totalElements,
        long totalPages
) {
    public PageResponse(List<T> items, int page, int size, long totalElements) {
        this(items, page, size, totalElements, vn.tmc.contracts.Pagination.totalPages(totalElements, size));
    }
}
