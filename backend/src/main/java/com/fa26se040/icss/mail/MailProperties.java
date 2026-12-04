package com.fa26se040.icss.mail;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Cấu hình gửi mail đọc từ biến môi trường (xem application.yml, mục icss.mail). {@code BREVO_API_KEY} chỉ nằm ở biến
 * môi trường; {@link #toString()} cố tình không in khoá.
 */
@Component
public class MailProperties {

    public static final String PROVIDER_SMTP = "smtp";
    public static final String PROVIDER_BREVO_API = "brevo-api";

    private final String provider;
    private final String fromEmail;
    private final String fromName;
    private final String brevoApiKey;
    private final String brevoUrl;
    private final int brevoConnectTimeoutMs;
    private final int brevoReadTimeoutMs;

    public MailProperties(
            @Value("${icss.mail.provider:smtp}") String provider,
            @Value("${icss.mail.from-email:}") String fromEmail,
            @Value("${icss.mail.from-name:Campus Security}") String fromName,
            @Value("${icss.mail.brevo.api-key:}") String brevoApiKey,
            @Value("${icss.mail.brevo.url:https://api.brevo.com/v3/smtp/email}") String brevoUrl,
            @Value("${icss.mail.brevo.connect-timeout-ms:5000}") int brevoConnectTimeoutMs,
            @Value("${icss.mail.brevo.read-timeout-ms:10000}") int brevoReadTimeoutMs) {
        this.provider = provider == null ? PROVIDER_SMTP : provider.trim().toLowerCase();
        this.fromEmail = fromEmail == null ? "" : fromEmail.trim();
        this.fromName = fromName == null || fromName.isBlank() ? "Campus Security" : fromName.trim();
        this.brevoApiKey = brevoApiKey == null ? "" : brevoApiKey.trim();
        this.brevoUrl = brevoUrl;
        this.brevoConnectTimeoutMs = brevoConnectTimeoutMs;
        this.brevoReadTimeoutMs = brevoReadTimeoutMs;
    }

    public String provider() { return provider; }
    public String fromEmail() { return fromEmail; }
    public String fromName() { return fromName; }
    public String brevoApiKey() { return brevoApiKey; }
    public String brevoUrl() { return brevoUrl; }
    public int brevoConnectTimeoutMs() { return brevoConnectTimeoutMs; }
    public int brevoReadTimeoutMs() { return brevoReadTimeoutMs; }

    public boolean brevoConfigured() {
        return !brevoApiKey.isEmpty() && !fromEmail.isEmpty();
    }

    @Override
    public String toString() {
        return "MailProperties{provider=" + provider + ", brevoApiKey=" + (brevoApiKey.isEmpty() ? "<unset>" : "<set>") + "}";
    }
}
