package com.fa26se040.icss.mail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mail.javamail.JavaMailSender;

/**
 * Chọn tầng gửi mail theo MAIL_PROVIDER: {@code smtp} (mặc định, như cũ) hoặc {@code brevo-api}.
 * Thiếu biến của Brevo, hoặc giá trị MAIL_PROVIDER lạ: log ERROR lúc khởi động, KHÔNG làm sập ứng dụng
 * (mỗi lần gửi mail sẽ lỗi và chỉ ghi WARN).
 */
@Configuration
public class MailConfig {

    private static final Logger log = LoggerFactory.getLogger(MailConfig.class);

    @Bean
    public EmailSender emailSender(MailProperties props, JavaMailSender javaMailSender) {
        switch (props.provider()) {
            case MailProperties.PROVIDER_BREVO_API -> {
                if (!props.brevoConfigured()) {
                    log.error("MAIL_PROVIDER=brevo-api but BREVO_API_KEY or MAIL_FROM_EMAIL is missing: "
                            + "emails will NOT be sent until both are set (BREVO_API_KEY set: {}, MAIL_FROM_EMAIL set: {})",
                            !props.brevoApiKey().isEmpty(), !props.fromEmail().isEmpty());
                } else {
                    log.info("Mail provider: brevo-api (HTTPS), sender configured");
                }
                return new BrevoEmailSender(props);
            }
            case MailProperties.PROVIDER_SMTP -> {
                log.info("Mail provider: smtp");
                return new SmtpEmailSender(javaMailSender);
            }
            default -> {
                log.error("Unknown MAIL_PROVIDER '{}' (expected 'smtp' or 'brevo-api'): falling back to smtp", props.provider());
                return new SmtpEmailSender(javaMailSender);
            }
        }
    }
}
