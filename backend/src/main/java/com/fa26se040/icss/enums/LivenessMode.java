package com.fa26se040.icss.enums;

/**
 * V178: chế độ chống giả mạo khuôn mặt (ảnh in) của một camera.
 * OFF: tắt. SHADOW: chỉ đo và ghi log trên edge. ENFORCE: khung hình bị kết luận ảnh in thì bỏ kết quả khớp.
 */
public enum LivenessMode {
    OFF,
    SHADOW,
    ENFORCE
}
