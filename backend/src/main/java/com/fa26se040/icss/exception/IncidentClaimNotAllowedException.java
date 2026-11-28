package com.fa26se040.icss.exception;

/**
 * G3–G5 (V154): bảo vệ không đủ điều kiện nhận sự cố. SecurityIncidentController trả 403 kèm {@link #getErrorCode()}.
 * Không kế thừa IllegalStateException để không rơi vào nhánh 409 INCIDENT_ALREADY_CLAIMED.
 */
public class IncidentClaimNotAllowedException extends RuntimeException {

    /** G3: không đang trong ca theo C1, hoặc tài khoản bị khoá / xoá mềm. */
    public static final String NOT_ON_SHIFT = "INCIDENT_CLAIM_NOT_ON_SHIFT";
    /** G4: bảo vệ chính là người bị camera nhận diện trong sự cố. */
    public static final String SUBJECT_CONFLICT = "INCIDENT_CLAIM_SUBJECT_CONFLICT";
    /** G5: đang giữ đủ INCIDENT_CLAIM_MAX_CONCURRENT sự cố CLAIMED. */
    public static final String LIMIT_REACHED = "INCIDENT_CLAIM_LIMIT_REACHED";

    private final String errorCode;

    public IncidentClaimNotAllowedException(String errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public String getErrorCode() {
        return errorCode;
    }
}
