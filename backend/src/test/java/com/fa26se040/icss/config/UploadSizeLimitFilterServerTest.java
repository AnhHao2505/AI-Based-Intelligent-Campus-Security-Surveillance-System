package com.fa26se040.icss.config;

import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.security.JwtTokenProvider;
import com.fa26se040.icss.service.SystemConfigService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * UploadSizeLimitFilter trên Tomcat thật (cổng ngẫu nhiên), gửi request bằng socket thô:
 * <ul>
 *   <li>Chỉ gửi header (Content-Length khai lớn), KHÔNG gửi body. Nếu server đọc body (parse multipart) thì sẽ treo chờ
 *       tới timeout; nhận được phản hồi ngay chứng tỏ filter trả lời mà không đọc body.</li>
 *   <li>Không gửi token: qua được filter thì Spring Security trả 401; bị filter chặn thì 413/411. Nhận 413 thay vì 401
 *       chứng tỏ filter chạy TRƯỚC Spring Security filter chain.</li>
 *   <li>spring.servlet.multipart.location trỏ vào thư mục tạm riêng: sau request bị chặn, thư mục vẫn rỗng.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UploadSizeLimitFilterServerTest {

    private static final long MB = 1024L * 1024;
    private static final Path MULTIPART_TMP;

    static {
        try {
            MULTIPART_TMP = Files.createTempDirectory("icss-multipart-test");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void multipartLocation(DynamicPropertyRegistry registry) {
        registry.add("spring.servlet.multipart.location", MULTIPART_TMP::toString);
    }

    @LocalServerPort private int port;
    @Autowired private SystemConfigService systemConfigService;
    @Autowired private UserRepository userRepository;
    @Autowired private JwtTokenProvider jwtTokenProvider;

    private String originalMaxGuests;

    @AfterAll
    void restoreConfig() {
        if (originalMaxGuests != null) {
            systemConfigService.update(ConfigKey.GUEST_MAX_PER_VISIT.getKey(), originalMaxGuests,
                    "Khôi phục giá trị sau test giới hạn upload", "admin@fpt.edu.vn");
        }
    }

    /** Gửi header (và tuỳ chọn một phần body), trả status line; null nếu server không trả lời trong timeout. */
    private String send(String path, String extraHeaders, byte[] body) throws IOException {
        try (Socket s = new Socket("localhost", port)) {
            s.setSoTimeout(5000);
            OutputStream out = s.getOutputStream();
            String head = "POST " + path + " HTTP/1.1\r\n"
                    + "Host: localhost:" + port + "\r\n"
                    + "Content-Type: multipart/form-data; boundary=----icssboundary\r\n"
                    + extraHeaders
                    + "\r\n";
            out.write(head.getBytes(StandardCharsets.US_ASCII));
            if (body != null) {
                out.write(body);
            }
            out.flush();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            try {
                int b;
                while ((b = in.read()) != -1 && b != '\n') {
                    line.write(b);
                }
            } catch (SocketTimeoutException e) {
                return null;
            }
            return line.toString(StandardCharsets.US_ASCII).trim();
        }
    }

    private static int status(String statusLine) {
        assertThat(statusLine).as("server không trả lời (đang đọc body?)").isNotNull();
        return Integer.parseInt(statusLine.split(" ")[1]);
    }

    private static boolean tmpDirEmpty() {
        File[] files = MULTIPART_TMP.toFile().listFiles();
        return files == null || files.length == 0;
    }

    @Test
    @DisplayName("Ảnh khách 20MB (chỉ header, không body, không token) -> 413 ngay, trước Security (không phải 401), không ghi file tạm")
    void guestPhoto20MbRejectedBeforeBodyAndSecurity() throws Exception {
        String path = "/api/guest-visits/" + UUID.randomUUID() + "/guests/" + UUID.randomUUID() + "/photo";
        String statusLine = send(path, "Content-Length: " + (20 * MB) + "\r\n", null);

        assertThat(status(statusLine)).isEqualTo(413);
        assertThat(tmpDirEmpty()).isTrue();
    }

    @Test
    @DisplayName("Ảnh khách 20MB gửi kèm 64KB body đầu -> vẫn 413, thư mục tạm multipart rỗng")
    void guestPhoto20MbWithPartialBodyWritesNoTempFile() throws Exception {
        String path = "/api/guest-visits/" + UUID.randomUUID() + "/guests/" + UUID.randomUUID() + "/photo";
        byte[] partial = ("------icssboundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.jpg\"\r\n"
                + "Content-Type: image/jpeg\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        byte[] body = new byte[64 * 1024];
        System.arraycopy(partial, 0, body, 0, partial.length);
        String statusLine = send(path, "Content-Length: " + (20 * MB) + "\r\n", body);

        assertThat(status(statusLine)).isEqualTo(413);
        assertThat(tmpDirEmpty()).isTrue();
    }

    @Test
    @DisplayName("Có token hợp lệ (qua Security, DispatcherServlet sẽ parse multipart): ảnh khách 20MB vẫn 413 ngay, không đọc body")
    void guestPhoto20MbRejectedWithValidToken() throws Exception {
        String token = jwtTokenProvider.generateToken(userRepository.findByEmail("student.tuan@fpt.edu.vn").orElseThrow());
        String path = "/api/guest-visits/" + UUID.randomUUID() + "/guests/" + UUID.randomUUID() + "/photo";
        String statusLine = send(path, "Authorization: Bearer " + token + "\r\nContent-Length: " + (20 * MB) + "\r\n", null);

        assertThat(status(statusLine)).isEqualTo(413);
        assertThat(tmpDirEmpty()).isTrue();
    }

    @Test
    @DisplayName("Ảnh khách 5MB -> qua filter (không token nên Security trả 401, không phải 413)")
    void guestPhoto5MbPassesFilter() throws Exception {
        String path = "/api/guest-visits/" + UUID.randomUUID() + "/guests/" + UUID.randomUUID() + "/photo";
        assertThat(status(send(path, "Content-Length: " + (5 * MB) + "\r\n", null))).isEqualTo(401);
    }

    @Test
    @DisplayName("Model AI 200MB -> qua filter (401 do không token, không phải 413)")
    void model200MbPassesFilter() throws Exception {
        assertThat(status(send("/api/ai-profile/models", "Content-Length: " + (200 * MB) + "\r\n", null))).isEqualTo(401);
    }

    @Test
    @DisplayName("Multipart chunked, không Content-Length -> 411 ngay")
    void chunkedMultipartRejected() throws Exception {
        String statusLine = send("/api/guard-chat/messages/image", "Transfer-Encoding: chunked\r\n", null);
        assertThat(status(statusLine)).isEqualTo(411);
        assertThat(tmpDirEmpty()).isTrue();
    }

    @Test
    @DisplayName("Đổi GUEST_MAX_PER_VISIT lên 20 qua SystemConfigService.update -> 20 khách x 2MB không bị 413, không restart")
    void guestVisitCreateLimitFollowsConfigImmediately() throws Exception {
        long twentyGuests = 20 * 2 * MB + 512 * 1024;
        assertThat(status(send("/api/guest-visits", "Content-Length: " + twentyGuests + "\r\n", null)))
                .as("mặc định 10 khách: 40.5MB bị chặn").isEqualTo(413);

        originalMaxGuests = String.valueOf(systemConfigService.getInt(ConfigKey.GUEST_MAX_PER_VISIT));
        systemConfigService.update(ConfigKey.GUEST_MAX_PER_VISIT.getKey(), "20",
                "Test giới hạn upload theo số khách tối đa", "admin@fpt.edu.vn");

        assertThat(status(send("/api/guest-visits", "Content-Length: " + twentyGuests + "\r\n", null)))
                .as("20 khách x 2MB qua filter, không token nên 401").isEqualTo(401);
    }
}
