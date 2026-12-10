package com.fa26se040.icss.dto.aiprofile;

/**
 * G4 P2+P3: kết quả tải lên / kiểm tra lại model. rpcDispatched = đã gửi lệnh chuyển đổi / kiểm tra cho edge
 * {@code targetEdgeId}; false = chưa có edge trực tuyến (model giữ UPLOADED, ADMIN bấm kiểm tra lại sau).
 */
public record AiModelActionResponse(
        AiModelDetailResponse model,
        boolean rpcDispatched,
        String targetEdgeId
) {}
