package com.fa26se040.icss.exception;

import com.fa26se040.icss.dto.common.ApiResponse;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * GlobalExceptionHandler.handleDataIntegrityViolation phân loại theo SQLState, không gộp mọi lỗi thành 409.
 * Exception giả lập đúng chuỗi cause thật: Spring DataIntegrityViolationException -> Hibernate
 * ConstraintViolationException -> PSQLException.
 */
class DataIntegrityViolationHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    private static DataIntegrityViolationException wrap(SQLException sql, String constraint) {
        ConstraintViolationException hibernate = new ConstraintViolationException(
                "could not execute statement [" + sql.getMessage() + "]", sql, "insert into t values (?)", constraint);
        return new DataIntegrityViolationException(
                "could not execute statement; SQL [n/a]; constraint [" + constraint + "]", hibernate);
    }

    private static DataIntegrityViolationException psql(String sqlState, String serverMessage, String constraint) {
        return wrap(new PSQLException(serverMessage, PSQLState.valueOf(sqlState)), constraint);
    }

    @ParameterizedTest(name = "{0} -> HTTP {2}")
    @CsvSource({
            "UNIQUE_VIOLATION, 'ERROR: duplicate key value violates unique constraint \"uk_users_email\"', 409, Dữ liệu bị trùng lặp",
            "STRING_DATA_RIGHT_TRUNCATION, 'ERROR: value too long for type character varying(255)', 400, Dữ liệu nhập quá dài",
            "NOT_NULL_VIOLATION, 'ERROR: null value in column \"name\" violates not-null constraint', 400, Thiếu thông tin bắt buộc",
            "FOREIGN_KEY_VIOLATION, 'ERROR: insert or update on table \"x\" violates foreign key constraint \"fk_x_y\"', 409, Dữ liệu đang được tham chiếu hoặc không tồn tại"
    })
    @DisplayName("SQLState 23505 / 22001 / 23502 / 23503 -> đúng HTTP status và câu chung")
    void classifiesBySqlState(String state, String serverMessage, int expectedStatus, String expectedMessage) {
        ResponseEntity<ApiResponse<Object>> res = handler.handleDataIntegrityViolation(psql(state, serverMessage, "c"));

        assertThat(res.getStatusCode().value()).isEqualTo(expectedStatus);
        assertThat(res.getBody()).isNotNull();
        assertThat(res.getBody().getMessage()).isEqualTo(expectedMessage);
        assertThat(res.getBody().getHttpCode()).isEqualTo(expectedStatus);
    }

    @Test
    @DisplayName("SQLState lạ (23514 check) -> 500, câu 'Lỗi hệ thống. Mã tra cứu', không lộ tên ràng buộc / SQL")
    void unknownSqlStateReturns500WithoutDetails() {
        ResponseEntity<ApiResponse<Object>> res = handler.handleDataIntegrityViolation(psql(
                "CHECK_VIOLATION", "ERROR: new row violates check constraint \"chk_dispatch_dates\"", "chk_dispatch_dates"));

        assertThat(res.getStatusCode().value()).isEqualTo(500);
        assertThat(res.getBody().getMessage()).startsWith(SystemErrorReference.MESSAGE_PREFIX);
        assertThat(res.getBody().getMessage()).doesNotContain("chk_dispatch_dates").doesNotContain("ERROR");
    }

    @Test
    @DisplayName("Không có SQLException trong chuỗi cause -> 500 với mã tra cứu")
    void noSqlExceptionReturns500() {
        ResponseEntity<ApiResponse<Object>> res = handler.handleDataIntegrityViolation(
                new DataIntegrityViolationException("something odd"));

        assertThat(res.getStatusCode().value()).isEqualTo(500);
        assertThat(res.getBody().getMessage()).startsWith(SystemErrorReference.MESSAGE_PREFIX);
    }

    @Test
    @DisplayName("SQLException thuần (không phải PSQLException) cũng được đọc SQLState")
    void plainSqlExceptionIsClassified() {
        DataIntegrityViolationException ex = new DataIntegrityViolationException("x",
                new SQLException("value too long for type character varying(255)", "22001"));

        ResponseEntity<ApiResponse<Object>> res = handler.handleDataIntegrityViolation(ex);

        assertThat(res.getStatusCode().value()).isEqualTo(400);
        assertThat(res.getBody().getMessage()).isEqualTo("Dữ liệu nhập quá dài");
    }

    @Test
    @DisplayName("Câu trả client không chứa chi tiết SQL / tên ràng buộc (409 trùng chung)")
    void duplicateMessageHasNoSqlDetails() {
        ResponseEntity<ApiResponse<Object>> res = handler.handleDataIntegrityViolation(psql("UNIQUE_VIOLATION",
                "ERROR: duplicate key value violates unique constraint \"uk_users_email\"\n  Detail: Key (email)=(a@b.c) already exists.",
                "uk_users_email"));

        assertThat(res.getBody().getMessage()).doesNotContain("uk_users_email").doesNotContain("a@b.c");
        assertThat(res.getBody().getData()).isNull();
    }

    @Test
    @DisplayName("Regression: trùng tên khu cùng tầng (ux_areas_floor_name_active) -> 409 ERR_AREA_020, câu cũ")
    void areaFloorNameDuplicateKeepsOldMessage() {
        ResponseEntity<ApiResponse<Object>> res = handler.handleDataIntegrityViolation(psql("UNIQUE_VIOLATION",
                "ERROR: duplicate key value violates unique constraint \"ux_areas_floor_name_active\"",
                "ux_areas_floor_name_active"));

        assertThat(res.getStatusCode().value()).isEqualTo(409);
        assertThat(res.getBody().getErrorCode()).isEqualTo("ERR_AREA_020");
        assertThat(res.getBody().getMessage()).isEqualTo("Tên khu vực đã tồn tại trong cùng tầng");
    }

    @Test
    @DisplayName("Regression: phiên sự kiện đang mở trùng (ux_area_event_sessions_active) -> 409 ERR_AREA_030, câu cũ")
    void areaEventSessionDuplicateKeepsOldMessage() {
        ResponseEntity<ApiResponse<Object>> res = handler.handleDataIntegrityViolation(psql("UNIQUE_VIOLATION",
                "ERROR: duplicate key value violates unique constraint \"ux_area_event_sessions_active\"",
                "ux_area_event_sessions_active"));

        assertThat(res.getStatusCode().value()).isEqualTo(409);
        assertThat(res.getBody().getErrorCode()).isEqualTo("ERR_AREA_030");
        assertThat(res.getBody().getMessage())
                .isEqualTo("Trạng thái sự kiện đã thay đổi do có thao tác đồng thời. Vui lòng tải lại trang.");
    }
}
