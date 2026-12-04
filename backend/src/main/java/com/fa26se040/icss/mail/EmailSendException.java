package com.fa26se040.icss.mail;

/** Gửi mail thất bại. Thông điệp chỉ mô tả loại lỗi / mã lỗi, không kèm khoá API, mật khẩu hay nội dung mail. */
public class EmailSendException extends RuntimeException {

    public EmailSendException(String message) {
        super(message);
    }

    public EmailSendException(String message, Throwable cause) {
        super(message, cause);
    }
}
