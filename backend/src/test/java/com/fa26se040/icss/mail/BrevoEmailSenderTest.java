package com.fa26se040.icss.mail;

import com.fa26se040.icss.service.NotificationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.net.SocketTimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * Brevo HTTPS API (không gọi mạng thật, MockRestServiceServer): 201 / 400 / 401 / 403 / 500 / timeout, header api-key,
 * cấu trúc body, log không chứa khoá API, mật khẩu tạm, link đặt lại hay e-mail đầy đủ.
 */
@ExtendWith(OutputCaptureExtension.class)
class BrevoEmailSenderTest {

    private static final String URL = "https://api.brevo.com/v3/smtp/email";
    private static final String API_KEY = "test-api-key-not-a-real-secret-123";

    private MockRestServiceServer server;
    private BrevoEmailSender sender;
    private NotificationService notificationService;

    private static MailProperties props(String apiKey, String fromEmail) {
        return new MailProperties("brevo-api", fromEmail, "Campus Security", apiKey, URL, 5000, 10000);
    }

    @BeforeEach
    void setUp() {
        RestTemplate restTemplate = new RestTemplate();
        server = MockRestServiceServer.bindTo(restTemplate).build();
        sender = new BrevoEmailSender(props(API_KEY, "noreply@fpt.edu.vn"), restTemplate);
        notificationService = new NotificationService(sender);
    }

    @Test
    @DisplayName("201: gửi đúng URL, header api-key, JSON sender/to/subject/htmlContent; log chỉ có messageId")
    void created_sendsExpectedRequest(CapturedOutput output) {
        server.expect(requestTo(URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("api-key", API_KEY))
                .andExpect(header("Content-Type", MediaType.APPLICATION_JSON_VALUE))
                .andExpect(header("Accept", MediaType.APPLICATION_JSON_VALUE))
                .andExpect(jsonPath("$.sender.email").value("noreply@fpt.edu.vn"))
                .andExpect(jsonPath("$.sender.name").value("Campus Security"))
                .andExpect(jsonPath("$.to[0].email").value("user@fpt.edu.vn"))
                .andExpect(jsonPath("$.subject").value("Chủ đề"))
                .andExpect(jsonPath("$.htmlContent").value("<p>Nội dung</p>"))
                .andRespond(withStatus(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"messageId\":\"<abc.123@smtp-relay.mailin.fr>\"}"));

        assertThatCode(() -> sender.send("user@fpt.edu.vn", "Chủ đề", "<p>Nội dung</p>")).doesNotThrowAnyException();

        server.verify();
        // logback-spring.xml che mọi chuỗi giống e-mail (kể cả messageId), nên chỉ kiểm tiền tố và phần miền
        assertThat(output.getAll()).contains("Brevo accepted email, HTTP 201, messageId=<").contains("@smtp-relay.mailin.fr>")
                .doesNotContain(API_KEY).doesNotContain("user@fpt.edu.vn");
    }

    @Test
    @DisplayName("400: ném EmailSendException kèm mã lỗi Brevo, không kèm thông điệp có e-mail")
    void badRequest_throwsWithCode() {
        server.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON)
                .body("{\"code\":\"invalid_parameter\",\"message\":\"email victim@fpt.edu.vn is invalid\"}"));

        assertThatThrownBy(() -> sender.send("victim@fpt.edu.vn", "s", "h"))
                .isInstanceOf(EmailSendException.class)
                .hasMessage("Brevo returned HTTP 400, code=invalid_parameter");
    }

    @Test
    @DisplayName("401: log ERROR một dòng 'Brevo auth error' kèm gợi ý kiểm tra, không log khoá")
    void unauthorized_logsErrorWithoutKey(CapturedOutput output) {
        server.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.UNAUTHORIZED).contentType(MediaType.APPLICATION_JSON)
                .body("{\"code\":\"unauthorized\",\"message\":\"Key not found\"}"));

        assertThatThrownBy(() -> sender.send("user@fpt.edu.vn", "s", "h")).isInstanceOf(EmailSendException.class);

        assertThat(output.getAll()).contains("ERROR").contains("Brevo auth error (HTTP 401), kiểm tra API key, sender đã Verified và Authorized IPs")
                .doesNotContain(API_KEY).doesNotContain("user@fpt.edu.vn");
    }

    @Test
    @DisplayName("403: coi như lỗi xác thực / sender chưa verify")
    void forbidden_logsError(CapturedOutput output) {
        server.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.FORBIDDEN));

        assertThatThrownBy(() -> sender.send("user@fpt.edu.vn", "s", "h")).isInstanceOf(EmailSendException.class);

        assertThat(output.getAll()).contains("Brevo auth error (HTTP 403), kiểm tra API key, sender đã Verified và Authorized IPs");
    }

    @Test
    @DisplayName("500: ném EmailSendException, không retry (server chỉ nhận đúng 1 request)")
    void serverError_throwsNoRetry() {
        server.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR).body("boom"));

        assertThatThrownBy(() -> sender.send("user@fpt.edu.vn", "s", "h"))
                .isInstanceOf(EmailSendException.class).hasMessage("Brevo returned HTTP 500");

        server.verify();
    }

    @Test
    @DisplayName("timeout: ném EmailSendException chỉ nêu loại lỗi")
    void timeout_throws() {
        server.expect(requestTo(URL)).andRespond(withException(new SocketTimeoutException("Read timed out")));

        assertThatThrownBy(() -> sender.send("user@fpt.edu.vn", "s", "h"))
                .isInstanceOf(EmailSendException.class).hasMessage("Brevo request failed: ResourceAccessException");
    }

    @Test
    @DisplayName("thiếu BREVO_API_KEY hoặc MAIL_FROM_EMAIL: không gọi mạng, ném EmailSendException")
    void notConfigured_throwsWithoutCall() {
        BrevoEmailSender noKey = new BrevoEmailSender(props("", "noreply@fpt.edu.vn"), new RestTemplate());
        BrevoEmailSender noFrom = new BrevoEmailSender(props(API_KEY, ""), new RestTemplate());

        assertThatThrownBy(() -> noKey.send("a@fpt.edu.vn", "s", "h")).isInstanceOf(EmailSendException.class);
        assertThatThrownBy(() -> noFrom.send("a@fpt.edu.vn", "s", "h")).isInstanceOf(EmailSendException.class);
    }

    @Test
    @DisplayName("qua NotificationService: Brevo trả 401 -> không ném ra, log không có khoá, mật khẩu tạm, link, e-mail đầy đủ")
    void notificationService_brevoFailure_logsNothingSensitive(CapturedOutput output) {
        server.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.UNAUTHORIZED));
        server.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON)
                .body("{\"code\":\"invalid_parameter\",\"message\":\"bad secret.user@fpt.edu.vn\"}"));

        assertThatCode(() -> {
            notificationService.sendStaffAccountSetupEmail("secret.user@fpt.edu.vn", "Tên", "SV-1", "Secr3tTmpPw");
            notificationService.sendResetPasswordEmail("secret.user@fpt.edu.vn", "http://x.local/?token=tok-123", 15);
        }).doesNotThrowAnyException();

        assertThat(output.getAll()).contains("Failed to send staff account setup email to s***@fpt.edu.vn")
                .contains("Failed to send reset password email to s***@fpt.edu.vn")
                .doesNotContain(API_KEY).doesNotContain("Secr3tTmpPw").doesNotContain("tok-123")
                .doesNotContain("secret.user@fpt.edu.vn");
    }

    @Test
    @DisplayName("200 OK dạng JSON không có messageId vẫn là thành công (2xx)")
    void anyTwoXx_isSuccess() {
        server.expect(requestTo(URL)).andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        assertThatCode(() -> sender.send("user@fpt.edu.vn", "s", "h")).doesNotThrowAnyException();
    }
}
