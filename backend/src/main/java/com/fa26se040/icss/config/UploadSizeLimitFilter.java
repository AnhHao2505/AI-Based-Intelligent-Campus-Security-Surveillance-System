package com.fa26se040.icss.config;

import com.fa26se040.icss.dto.common.ApiResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * Chặn request multipart quá dung lượng theo đường dẫn, CHỈ dựa vào header Content-Length, trước khi body bị đọc.
 * <p>
 * Đăng ký với order cao nhất ({@link UploadLimitConfig}), trước Spring Security filter chain: filter nào gọi
 * getParameter() trên request multipart sẽ khiến Tomcat parse và ghi các part ra thư mục tạm. Filter này không gọi
 * getParameter / getInputStream / getParts.
 * <ul>
 *   <li>Content-Length vượt giới hạn -> 413 ngay, kèm Connection: close (Tomcat không nuốt phần body còn lại quá
 *       server.tomcat.max-swallow-size).</li>
 *   <li>Request multipart không có Content-Length mà có Transfer-Encoding (chunked) -> 411. Không có cả hai header thì
 *       body rỗng (RFC 9112 §6.3), cho qua. Chọn 411 thay vì bọc input
 *       stream: không cần biết trước Tomcat đọc body ở đâu, không có trường hợp part đã ghi một nửa ra đĩa rồi mới
 *       cắt; trình duyệt (FormData), Dio (app bảo vệ) và Swagger đều gửi Content-Length cho multipart.</li>
 *   <li>Request không phải multipart: bỏ qua.</li>
 * </ul>
 * Giới hạn: mẫu đường dẫn cụ thể nhất trong icss.upload-limits.paths; không khớp thì icss.upload-limits.default-max.
 * Riêng tạo lượt khách (POST /api/guest-visits) tính động theo cấu hình hiện hành, xem {@link UploadLimitConfig}.
 */
@Slf4j
public class UploadSizeLimitFilter extends OncePerRequestFilter {

    private final UploadLimitProperties properties;
    private final Map<String, LongSupplier> dynamicLimits;
    private final ObjectMapper objectMapper;
    private final AntPathMatcher matcher = new AntPathMatcher();

    public UploadSizeLimitFilter(UploadLimitProperties properties, Map<String, LongSupplier> dynamicLimits,
                                 ObjectMapper objectMapper) {
        this.properties = properties;
        this.dynamicLimits = dynamicLimits == null ? Map.of() : Map.copyOf(dynamicLimits);
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String contentType = request.getContentType();
        return contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("multipart/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = pathWithinApplication(request);
        long limit = resolveLimit(path);
        long contentLength = request.getContentLengthLong();

        // Không có Content-Length: chỉ khi có Transfer-Encoding (chunked) mới có body chưa biết độ dài. Không có cả hai
        // header thì body rỗng theo HTTP/1.1 (RFC 9112 §6.3), không có gì để ghi ra đĩa -> cho qua.
        if (contentLength < 0 && request.getHeader(HttpHeaders.TRANSFER_ENCODING) != null) {
            log.warn("Rejected multipart request without Content-Length: {} {}", request.getMethod(), path);
            reject(response, HttpStatus.LENGTH_REQUIRED, "LENGTH_REQUIRED",
                    "Yêu cầu tải lên phải có header Content-Length (không hỗ trợ gửi dạng chunked)");
            return;
        }
        if (contentLength > limit) {
            log.warn("Rejected multipart request over limit: {} {} contentLength={} limit={}",
                    request.getMethod(), path, contentLength, limit);
            reject(response, HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                    "Dung lượng tải lên vượt quá giới hạn cho phép của chức năng này (tối đa " + formatMb(limit) + ")");
            return;
        }
        chain.doFilter(request, response);
    }

    /** Giới hạn (byte) cho đường dẫn: giới hạn động > mẫu cụ thể nhất trong paths > defaultMax; luôn ≤ hardCap. */
    long resolveLimit(String path) {
        long hardCap = properties.hardCap().toBytes();
        Optional<String> dynamicKey = mostSpecific(path, dynamicLimits.keySet());
        if (dynamicKey.isPresent()) {
            return Math.min(dynamicLimits.get(dynamicKey.get()).getAsLong(), hardCap);
        }
        long limit = mostSpecific(path, properties.paths().keySet())
                .map(p -> properties.paths().get(p).toBytes())
                .orElse(properties.defaultMax().toBytes());
        return Math.min(limit, hardCap);
    }

    private Optional<String> mostSpecific(String path, java.util.Collection<String> patterns) {
        Comparator<String> cmp = matcher.getPatternComparator(path);
        return patterns.stream().filter(p -> matcher.match(p, path)).min(cmp);
    }

    private static String pathWithinApplication(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String ctx = request.getContextPath();
        if (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx)) {
            uri = uri.substring(ctx.length());
        }
        return uri.isEmpty() ? "/" : uri;
    }

    static String formatMb(long bytes) {
        double mb = bytes / (1024.0 * 1024.0);
        return (mb == Math.rint(mb) ? String.valueOf((long) mb) : String.format(Locale.ROOT, "%.1f", mb)) + "MB";
    }

    private void reject(HttpServletResponse response, HttpStatus status, String errorCode, String message)
            throws IOException {
        response.setStatus(status.value());
        response.setHeader(HttpHeaders.CONNECTION, "close");
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        objectMapper.writeValue(response.getOutputStream(), ApiResponse.error(status.value(), errorCode, message));
    }
}
