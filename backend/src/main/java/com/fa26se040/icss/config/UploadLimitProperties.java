package com.fa26se040.icss.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

import java.util.Map;

/**
 * Giới hạn dung lượng request multipart theo đường dẫn (icss.upload-limits trong application.yml), đọc bởi
 * {@link UploadSizeLimitFilter}. Tham số kỹ thuật chống làm đầy đĩa tạm, không phải tham số nghiệp vụ.
 *
 * @param defaultMax giới hạn cho mọi endpoint multipart không có trong {@code paths}
 * @param paths      mẫu đường dẫn (AntPathMatcher, không gồm context path) -> giới hạn
 * @param hardCap    trần chung, bằng spring.servlet.multipart.max-request-size; giới hạn tính động không vượt mức này
 */
@ConfigurationProperties(prefix = "icss.upload-limits")
public record UploadLimitProperties(
        @DefaultValue("10MB") DataSize defaultMax,
        Map<String, DataSize> paths,
        @DefaultValue("500MB") DataSize hardCap
) {
    public UploadLimitProperties {
        paths = paths == null ? Map.of() : Map.copyOf(paths);
    }
}
