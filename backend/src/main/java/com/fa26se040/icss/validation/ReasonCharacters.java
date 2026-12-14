package com.fa26se040.icss.validation;

import java.util.regex.Pattern;

/**
 * Quy tắc ký tự của lý do tạo version / đổi model / rollback AI Profile (thay cho bước nhập mật khẩu). Độ dài KHÔNG kiểm ở đây: dùng
 * {@code @ReasonLength} / {@code ReasonValidator} (REASON_MIN_LENGTH..REASON_MAX_LENGTH, sửa được trên màn cấu hình).
 * <p>
 * Cho phép: chữ cái Unicode (kèm dấu kết hợp), chữ số, dấu cách (U+0020) và . , ; : ! ? ( ) - _ / ' " % + #.
 * Từ chối: ký tự điều khiển, xuống dòng, tab, &lt; &gt; \, mọi ký tự ngoài danh sách, và chuỗi không có chữ cái hay chữ số
 * (chỉ gồm dấu cách / dấu câu). Kiểm trên chuỗi gốc, không trim trước, để "\n" ở cuối không bị trim che mất.
 * Frontend dùng cùng quy tắc ở {@code frontend/src/utils/reasonRules.js}; backend là nơi quyết định.
 */
public final class ReasonCharacters {

    /** Câu báo lỗi hiển thị dưới ô lý do; giữ khớp {@code REASON_CHARACTERS_MESSAGE} ở frontend. */
    public static final String MESSAGE = "Lý do chỉ được dùng chữ cái, chữ số, dấu cách và các dấu "
            + ". , ; : ! ? ( ) - _ / ' \" % + #; không được xuống dòng, không được có < > \\ "
            + "và phải có ít nhất một chữ cái hoặc chữ số";

    private static final Pattern ALLOWED = Pattern.compile("[\\p{L}\\p{M}\\p{Nd} .,;:!?()\\-_/'\"%+#]*");
    private static final Pattern LETTER_OR_DIGIT = Pattern.compile("[\\p{L}\\p{Nd}]");

    private ReasonCharacters() {
    }

    /** null hoặc rỗng: false (thiếu lý do do {@code @NotBlank} báo); nội dung đạt quy tắc ký tự: true. */
    public static boolean isValid(String reason) {
        if (reason == null || reason.isEmpty()) {
            return false;
        }
        return ALLOWED.matcher(reason).matches() && LETTER_OR_DIGIT.matcher(reason).find();
    }
}
