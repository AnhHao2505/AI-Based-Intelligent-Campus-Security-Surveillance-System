package com.fa26se040.icss.service;

import com.fa26se040.icss.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

class AiConfigPlainLabelsMigrationIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void v192UsesBusinessPlainLabelsForModelOpsAndSystemSettings() {
        assertLabel("CAMERA_OFFLINE_CONFIRM_SECONDS", 20, 5, 120,
                "Thời gian chờ xác nhận trạng thái camera mất kết nối",
                "Camera phải mất tín hiệu liên tục đủ số giây này mới bị đổi trạng thái hiển thị sang Ngoại tuyến trên bản đồ và màn hình giám sát. Tăng lên để tránh đổi trạng thái liên tục khi mạng chập chờn ngắn.");
        assertLabel("AI_PROFILE_APPLY_TIMEOUT_SECONDS", 30, 10, 300,
                "Thời gian chờ camera xác nhận cấu hình mới",
                "Sau khi kích hoạt thay đổi mô hình/cấu hình, các camera đang kết nối phải xác nhận đã áp dụng trong khoảng thời gian này. Quá hạn mà chưa phản hồi sẽ báo áp dụng thất bại để quản trị viên xử lý.");
        assertLabel("AI_MODEL_MAX_UPLOAD_MB", 200, 10, 500,
                "Dung lượng tối đa tệp mô hình tải lên",
                "Giới hạn kích thước tệp mô hình AI (.onnx hoặc .pt) khi tải lên hệ thống. Tăng để cho phép tải mô hình nặng hơn nhưng tốn thời gian đồng bộ xuống máy xử lý; giảm để chặn sớm tệp quá lớn.");
        assertLabel("AI_MODEL_CONVERT_TIMEOUT_SECONDS", 300, 60, 1800,
                "Thời gian chờ xử lý và kiểm tra mô hình mới",
                "Thời gian tối đa hệ thống chờ chuyển đổi tệp .pt sang .onnx và chạy thử kiểm tra tương thích. Quá hạn chưa xong sẽ đánh dấu kiểm tra thất bại (có thể bấm Kiểm tra lại). Tăng nếu máy xử lý chậm hoặc mô hình lớn.");
        assertLabel("AI_MODEL_SWAP_MAX_WAIT_SECONDS", 120, 0, 1800,
                "Thời gian chờ khung hình trống trước khi đổi mô hình",
                "Trước khi chuyển sang mô hình mới, camera chờ tối đa số giây này để tránh cắt ngang lúc đang theo dõi người/vật. Hết giờ chờ sẽ tự động đổi ngay. Đặt 0 để đổi tức thì.");
        assertLabel("ONSITE_ARRIVAL_DEADLINE_MINUTES", 5, 1, 60,
                "Thời hạn bảo vệ phải có mặt tại hiện trường",
                "Áp dụng cho sự cố chuyển động lạ hoặc động vật ở khu vực Bảo mật cao: kể từ lúc nhận việc, bảo vệ có số phút này để đến hiện trường (qua camera khu vực hoặc chụp ảnh xác nhận tại chỗ).");
    }

    private void assertLabel(String key, int value, int min, int max, String description, String tooltip) {
        var row = jdbc.queryForMap(
                "SELECT config_value, min_value, max_value, description, tooltip FROM system_configurations WHERE config_key = ?", key);
        assertThat(row.get("description")).as("%s description", key).isEqualTo(description);
        assertThat((String) row.get("tooltip")).as("%s tooltip", key).isNotBlank().isEqualTo(tooltip);
        assertThat(row.get("config_value")).as("%s value", key).isEqualTo(String.valueOf(value));
        assertThat(((Number) row.get("min_value")).doubleValue()).as("%s min", key).isEqualTo((double) min);
        assertThat(((Number) row.get("max_value")).doubleValue()).as("%s max", key).isEqualTo((double) max);
    }
}
