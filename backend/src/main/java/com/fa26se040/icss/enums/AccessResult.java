package com.fa26se040.icss.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.List;

/**
 * Phân loại kết quả kiểm soát ra vào theo Ma trận kiểm soát an ninh (5 Tag chuẩn hóa).
 */
@Getter
@RequiredArgsConstructor
public enum AccessResult {
    // 5 Tag Chuẩn hóa toàn hệ thống
    AUTHORIZED_PERSON("Hợp lệ", "#10b981"),
    UNAUTHORIZED_PERSON("Không có quyền", "#ef4444"),
    UNKNOWN_PERSON("Đối tượng không xác định", "#8b5cf6"),
    PERSON_INTRUSION("Đột nhập sau giờ hoạt động", "#ef4444"),
    SUSPICIOUS_MOVING_OBJECT("Vật thể chuyển động bất thường", "#f97316"),
    ANIMAL_INTRUSION("Động vật xâm nhập khu vực", "#f59e0b"),
    DISGUISED_PERSON("Người hoá trang / che mặt", "#ec4899"),
    FACE_SPOOF("Giả mạo khuôn mặt", "#e11d48"),
    TAILGATING("Bám đuôi / đi kèm trái phép", "#f97316"),

    // Tương thích dữ liệu cũ trong CSDL (Legacy Compatibility): chỉ để đọc dòng chưa migrate (V95 đã đổi tên),
    // KHÔNG ghi mới. Sai khung giờ (ACCESS_OUT_OF_TIME) nay ghi là UNAUTHORIZED_PERSON.
    // Nhãn hiển thị = nhãn của mã mới tương ứng (canonical()), để dòng chưa migrate hiện cùng nhãn.
    @Deprecated AUTHORIZED_ACCESS("Hợp lệ", "#10b981"),
    @Deprecated UNAUTHORIZED_ACCESS("Không có quyền", "#ef4444"),
    @Deprecated ACCESS_OUT_OF_TIME("Không có quyền", "#f59e0b"),
    @Deprecated INTRUSION("Đột nhập sau giờ hoạt động", "#eab308");

    /** Các nhãn chuẩn, theo thứ tự hiển thị trên Dashboard / báo cáo. */
    public static final List<AccessResult> CANONICAL = List.of(
            AUTHORIZED_PERSON, UNAUTHORIZED_PERSON, UNKNOWN_PERSON, PERSON_INTRUSION,
            SUSPICIOUS_MOVING_OBJECT, ANIMAL_INTRUSION, DISGUISED_PERSON, FACE_SPOOF, TAILGATING);

    private final String description;
    private final String colorCode;

    /** Nhãn chuẩn tương ứng: tên cũ chưa migrate quy về nhãn mới (sai khung giờ = không có quyền). */
    @SuppressWarnings("deprecation")
    public AccessResult canonical() {
        return switch (this) {
            case AUTHORIZED_ACCESS -> AUTHORIZED_PERSON;
            case UNAUTHORIZED_ACCESS, ACCESS_OUT_OF_TIME -> UNAUTHORIZED_PERSON;
            case INTRUSION -> PERSON_INTRUSION;
            default -> this;
        };
    }
}
