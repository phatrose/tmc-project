package vn.tmc.central.attendanceprocessing.api;

import java.util.Objects;

/**
 * PHỤ TRÁCH: Task 3.
 * VAI TRÒ: DTO quyết định phê duyệt/từ chối điều chỉnh theo CONTRACT-V1.md §9.
 * POST /api/v1/attendance/adjustments/{id}/decision -> {decision:"APPROVE"|"REJECT", reason:string, version:int}
 */
public record AdjustmentDecision(
        String decision, // "APPROVE" | "REJECT"
        String reason,
        int version
) {
    public AdjustmentDecision {
        Objects.requireNonNull(decision, "decision must not be null");
        // Chỉ APPROVE/APPROVED hoặc REJECT/REJECTED hợp lệ; giá trị khác là lỗi
        // validation (HTTP 400), tuyệt đối không âm thầm coi là REJECTED.
        decision = switch (decision.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "APPROVE", "APPROVED" -> "APPROVE";
            case "REJECT", "REJECTED" -> "REJECT";
            default -> throw new IllegalArgumentException(
                    "decision must be APPROVE/APPROVED or REJECT/REJECTED, got: " + decision);
        };
        if (reason == null) throw new IllegalArgumentException("reason bắt buộc khác rỗng.");
        reason = reason.isBlank() ? "" : vn.tmc.central.validation.DisplayTextValidator
                .requireSafeReason("reason", reason, 500);
        if (version < 1) {
            throw new IllegalArgumentException("version must be at least 1, got: " + version);
        }
    }
}
