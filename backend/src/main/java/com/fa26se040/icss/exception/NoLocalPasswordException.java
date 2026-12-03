package com.fa26se040.icss.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

/**
 * Đổi mật khẩu bị từ chối vì tài khoản chưa có mật khẩu cục bộ (chỉ đăng nhập bằng Google). 400, errorCode
 * {@link #ERROR_CODE}. Không phải lần nhập sai mật khẩu nên không đi qua bộ đếm khoá đăng nhập.
 */
@ResponseStatus(HttpStatus.BAD_REQUEST)
public class NoLocalPasswordException extends RuntimeException {

    public static final String ERROR_CODE = "NO_LOCAL_PASSWORD";

    public NoLocalPasswordException(String message) {
        super(message);
    }
}
