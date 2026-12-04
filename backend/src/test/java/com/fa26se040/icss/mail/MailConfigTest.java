package com.fa26se040.icss.mail;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mail.javamail.JavaMailSender;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Chọn provider theo MAIL_PROVIDER; thiếu biến Brevo chỉ log ERROR lúc khởi động, không ném lỗi. */
@ExtendWith(OutputCaptureExtension.class)
class MailConfigTest {

    private final MailConfig config = new MailConfig();
    private final JavaMailSender javaMailSender = mock(JavaMailSender.class);

    private static MailProperties props(String provider, String apiKey, String fromEmail) {
        return new MailProperties(provider, fromEmail, "Campus Security", apiKey, "https://api.brevo.com/v3/smtp/email", 5000, 10000);
    }

    @Test
    @DisplayName("MAIL_PROVIDER=smtp (hoặc mặc định) -> đường SMTP cũ")
    void smtp_usesSmtpSender() {
        assertThat(config.emailSender(props("smtp", "", ""), javaMailSender)).isInstanceOf(SmtpEmailSender.class);
    }

    @Test
    @DisplayName("MAIL_PROVIDER=brevo-api đủ biến -> BrevoEmailSender, không ERROR")
    void brevo_configured(CapturedOutput output) {
        assertThat(config.emailSender(props("brevo-api", "k", "a@fpt.edu.vn"), javaMailSender)).isInstanceOf(BrevoEmailSender.class);
        assertThat(output.getAll()).doesNotContain("ERROR");
    }

    @Test
    @DisplayName("MAIL_PROVIDER=brevo-api thiếu biến -> log ERROR rõ ràng, vẫn tạo bean (không crash)")
    void brevo_missingVars_logsErrorNoCrash(CapturedOutput output) {
        assertThat(config.emailSender(props("brevo-api", "", ""), javaMailSender)).isInstanceOf(BrevoEmailSender.class);
        assertThat(output.getAll()).contains("ERROR").contains("BREVO_API_KEY or MAIL_FROM_EMAIL is missing");
    }

    @Test
    @DisplayName("MAIL_PROVIDER lạ -> log ERROR và dùng smtp")
    void unknownProvider_fallsBackToSmtp(CapturedOutput output) {
        assertThat(config.emailSender(props("gmail-api", "", ""), javaMailSender)).isInstanceOf(SmtpEmailSender.class);
        assertThat(output.getAll()).contains("ERROR").contains("Unknown MAIL_PROVIDER");
    }

    @Test
    @DisplayName("toString của MailProperties không in khoá API")
    void toString_hidesKey() {
        assertThat(props("brevo-api", "super-secret-key", "a@fpt.edu.vn").toString()).doesNotContain("super-secret-key");
    }
}
