package vn.tmc.contracts;

import java.util.List;

/**
 * Quy ước phân trang duy nhất theo CONTRACT-V1 §2: page bắt đầu từ 0,
 * size từ 1 đến 100. Page vượt quá dữ liệu trả items rỗng (không tràn
 * offset int khi page cực lớn), totalElements/totalPages vẫn đúng.
 */
public final class Pagination {
    public static final int MAX_SIZE = 100;
    private Pagination() {}

    public static void validate(int page, int size) {
        if (page < 0) throw new IllegalArgumentException("page: phải lớn hơn hoặc bằng 0.");
        if (size < 1 || size > MAX_SIZE) throw new IllegalArgumentException("size: phải từ 1 đến 100.");
    }

    public static long totalPages(long totalElements, int size) {
        if (totalElements <= 0 || size < 1) return 0;
        return (totalElements + size - 1) / size;
    }

    /** Cắt trang an toàn tràn số: offset tính bằng long rồi kẹp theo kích thước danh sách. */
    public static <T> List<T> slice(List<T> all, int page, int size) {
        validate(page, size);
        int from = (int) Math.min((long) page * size, all.size());
        int to = Math.min(from + size, all.size());
        return List.copyOf(all.subList(from, to));
    }
}
