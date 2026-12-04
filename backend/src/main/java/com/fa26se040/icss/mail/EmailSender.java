package com.fa26se040.icss.mail;

/**
 * Tầng gửi e-mail HTML. {@code NotificationService} chỉ dựng nội dung rồi gọi interface này; việc đi qua SMTP hay
 * HTTPS API do biến {@code MAIL_PROVIDER} chọn (xem {@link MailConfig}).
 * Chạy đồng bộ trong luồng gọi (NotificationService đã chạy nền trên mailExecutor).
 */
public interface EmailSender {

    /**
     * @throws EmailSendException khi gửi không thành công (không phải 2xx / SMTP lỗi / timeout / thiếu cấu hình).
     *                            Thông điệp lỗi không chứa khoá API, mật khẩu hay nội dung mail.
     */
    void send(String to, String subject, String html);
}
