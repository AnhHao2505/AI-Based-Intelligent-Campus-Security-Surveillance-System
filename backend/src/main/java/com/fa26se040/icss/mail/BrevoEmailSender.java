package com.fa26se040.icss.mail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.ResponseErrorHandler;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * MAIL_PROVIDER=brevo-api: gửi qua Brevo HTTPS API (Railway gói thấp chặn cổng SMTP).
 * <pre>POST https://api.brevo.com/v3/smtp/email   header api-key   201 + {"messageId": ...}</pre>
 * Quy tắc log: không ghi khoá API, không ghi body (có e-mail người nhận / mật khẩu tạm / link); chỉ ghi mã HTTP,
 * mã lỗi Brevo (rút gọn) và messageId. Không retry.
 */
public class BrevoEmailSender implements EmailSender {

    private static final Logger log = LoggerFactory.getLogger(BrevoEmailSender.class);
    /** Mã lỗi Brevo chỉ được ghi log khi giống một từ khoá ngắn, tránh ghi nguyên văn thông điệp có e-mail. */
    private static final Pattern SAFE_CODE = Pattern.compile("[A-Za-z_ ]{1,40}");
    private static final List<String> AUTH_CODES = List.of("unauthorized", "permission_denied", "authentication failed");

    private final RestTemplate restTemplate;
    private final MailProperties props;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public BrevoEmailSender(MailProperties props) {
        this(props, createRestTemplate(props));
    }

    /** Cho test: truyền RestTemplate đã gắn MockRestServiceServer. */
    BrevoEmailSender(MailProperties props, RestTemplate restTemplate) {
        this.props = props;
        this.restTemplate = restTemplate;
        // Không ném lỗi theo mã HTTP: tự đọc mã trả về để phân loại
        this.restTemplate.setErrorHandler(new ResponseErrorHandler() {
            @Override
            public boolean hasError(org.springframework.http.client.ClientHttpResponse response) {
                return false;
            }

            @Override
            public void handleError(org.springframework.http.client.ClientHttpResponse response) {
                // không dùng: hasError luôn false
            }
        });
    }

    private static RestTemplate createRestTemplate(MailProperties props) {
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(props.brevoConnectTimeoutMs()))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofMillis(props.brevoReadTimeoutMs()));
        return new RestTemplate(factory);
    }

    @Override
    public void send(String to, String subject, String html) {
        if (!props.brevoConfigured()) {
            throw new EmailSendException("Brevo is not configured (BREVO_API_KEY / MAIL_FROM_EMAIL missing)");
        }
        HttpHeaders headers = new HttpHeaders();
        headers.set("api-key", props.brevoApiKey());
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        Map<String, Object> body = Map.of(
                "sender", Map.of("name", props.fromName(), "email", props.fromEmail()),
                "to", List.of(Map.of("email", to)),
                "subject", subject,
                "htmlContent", html);

        ResponseEntity<String> response;
        try {
            response = restTemplate.exchange(props.brevoUrl(), HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
        } catch (RestClientException e) {
            // Timeout / không kết nối được. Thông điệp của exception có thể chứa URL, không chứa key (key nằm ở header)
            throw new EmailSendException("Brevo request failed: " + e.getClass().getSimpleName(), e);
        }

        int status = response.getStatusCode().value();
        if (response.getStatusCode().is2xxSuccessful()) {
            log.info("Brevo accepted email, HTTP {}, messageId={}", status, field(response.getBody(), "messageId"));
            return;
        }
        String code = safeCode(field(response.getBody(), "code"));
        if (status == 401 || status == 403 || AUTH_CODES.contains(code.toLowerCase())) {
            log.error("Brevo auth error (HTTP {}), kiểm tra API key, sender đã Verified và Authorized IPs", status);
            throw new EmailSendException("Brevo authentication/authorization error, HTTP " + status);
        }
        throw new EmailSendException("Brevo returned HTTP " + status + (code.isEmpty() ? "" : ", code=" + code));
    }

    private String field(String json, String name) {
        if (json == null || json.isBlank()) {
            return "";
        }
        try {
            JsonNode node = objectMapper.readTree(json).get(name);
            return node == null || node.isNull() ? "" : node.asText();
        } catch (Exception e) {
            return "";
        }
    }

    private static String safeCode(String code) {
        return SAFE_CODE.matcher(code).matches() ? code : "";
    }
}
