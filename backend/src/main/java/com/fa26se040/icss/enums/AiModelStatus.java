package com.fa26se040.icss.enums;

/**
 * V169 / V178 (G4): trạng thái model AI (cột ai_models.status, lưu dạng chuỗi).
 * <ul>
 *   <li>BUILT_IN: model dựng sẵn trên edge (yolo26n), không xoá.</li>
 *   <li>UPLOADED: file đã lưu MinIO, chưa được kiểm tra (chưa có edge trực tuyến lúc tải lên).</li>
 *   <li>CONVERTING: edge đang chuyển .pt sang .onnx.</li>
 *   <li>CONVERTED: file .pt đã chuyển xong; bản chạy được là model .onnx có source_model_id trỏ về (convertedModelId).</li>
 *   <li>VALIDATING: edge đang kiểm tra .onnx (task, class_names, imgsz, thời gian chạy 1 khung).</li>
 *   <li>VALIDATED: kiểm tra đạt, chọn được cho AI Profile version.</li>
 *   <li>REJECTED: kiểm tra / chuyển đổi lỗi, sai luật BR-AIM-07 hoặc edge không phản hồi (reject_reason).</li>
 *   <li>RETIRED: đã xoá (file MinIO đã gỡ), giữ dòng cho lịch sử.</li>
 * </ul>
 */
public enum AiModelStatus {
    BUILT_IN,
    UPLOADED,
    CONVERTING,
    CONVERTED,
    VALIDATING,
    VALIDATED,
    REJECTED,
    RETIRED;

    public boolean is(String value) {
        return name().equals(value);
    }
}
