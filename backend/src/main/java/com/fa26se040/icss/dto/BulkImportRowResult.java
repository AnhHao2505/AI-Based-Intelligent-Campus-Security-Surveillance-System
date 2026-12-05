package com.fa26se040.icss.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class BulkImportRowResult {
    /** Chỉ số dòng nội bộ (= sequenceNo + 1, dòng tiêu đề là 1); dùng cho log và giữ tương thích. */
    private int rowIndex;
    /** Số thứ tự (STT) hiển thị: thứ tự dòng dữ liệu trong file, dòng đầu dưới tiêu đề = 1 (= rowIndex - 1). */
    private int sequenceNo;
    private String userCode;
    private String fullName;
    private String email;
    private String role;
    private String status;
    private String errorMessage;
    /** B1: mã lỗi của dòng FAILED: ERR_FACE_xxx (ảnh khuôn mặt) hoặc ERR_AUDIT_001; null với lỗi khác hoặc dòng SUCCESS. */
    private String errorCode;
}
