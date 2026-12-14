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
    void v188UsesPlainLabelsForAllEightSettings() {
        assertLabel("CAMERA_OFFLINE_CONFIRM_SECONDS", 20, 5, 120,
                "Thời gian chờ trước khi báo máy quay mất kết nối",
                "Hệ thống chỉ báo máy quay ngoại tuyến khi mất kết nối liên tục đủ số giây này. Tăng thì ít báo nhầm khi mạng chập chờn. Giảm thì phát hiện mất kết nối sớm hơn. Khuyến nghị 20 giây.");
        assertLabel("AI_PROFILE_APPLY_TIMEOUT_SECONDS", 30, 10, 300,
                "Thời gian chờ máy quay xác nhận đã áp dụng cấu hình mới",
                "Sau khi kích hoạt cấu hình mới, máy quay trực tuyến có số giây này để xác nhận đã áp dụng. Nếu quá hạn mà máy vẫn dùng phiên bản cũ, hệ thống báo áp dụng thất bại và thông báo cho quản trị viên. Tăng thì máy có thêm thời gian xác nhận. Giảm thì quản trị viên nhận thông báo sớm hơn nếu máy chưa áp dụng. Khuyến nghị 30 giây.");
        assertLabel("AI_MODEL_MAX_UPLOAD_MB", 200, 10, 500,
                "Dung lượng tối đa của tệp mô hình tải lên",
                "Giới hạn dung lượng tệp mô hình nhận diện vật thể YOLO (.onnx hoặc .pt) áp dụng từ lần tải lên tiếp theo. Tăng thì có thể tải lên mô hình lớn hơn, nhưng tốn thêm dung lượng lưu trữ và thiết bị biên mất nhiều thời gian tải về hơn. Giảm thì hệ thống chặn sớm các tệp quá lớn. Khuyến nghị 200 MB.");
        assertLabel("AI_MODEL_CONVERT_TIMEOUT_SECONDS", 300, 60, 1800,
                "Thời gian chờ kiểm tra mô hình mới",
                "Thiết bị biên có số giây này để chuyển tệp .pt sang .onnx hoặc chạy thử mô hình. Quá hạn mà chưa có kết quả, hệ thống từ chối mô hình. Quản trị viên có thể chọn Kiểm tra lại. Tăng thì thiết bị chậm có thêm thời gian xử lý mô hình lớn. Giảm thì phát hiện sớm hơn khi thiết bị không phản hồi. Khuyến nghị 300 giây.");
        assertLabel("AI_MODEL_SWAP_MAX_WAIT_SECONDS", 120, 0, 1800,
                "Thời gian chờ tối đa trước khi đổi sang mô hình mới",
                "Máy quay chờ đến khi không còn theo dõi người hay vật trong khung hình rồi mới đổi mô hình. Hết thời gian chờ, máy sẽ đổi ngay. Thời gian này được cộng vào thời hạn xác nhận áp dụng cấu hình khi đổi mô hình. Tăng thì giảm nguy cơ mất dấu người hoặc vật. Giảm thì máy đổi mô hình sớm hơn. Đặt 0 để đổi ngay. Khuyến nghị 120 giây.");
        assertLabel("ONSITE_ARRIVAL_DEADLINE_MINUTES", 5, 1, 60,
                "Thời hạn bảo vệ phải đến hiện trường sau khi nhận sự cố",
                "Ở khu vực an ninh cao, sự cố xâm nhập do vật thể chuyển động hoặc động vật phải được xác minh tại hiện trường trước khi đóng. Từ lúc nhận sự cố, bảo vệ có số phút này để được máy quay trong khu vực nhận diện hoặc tự xác nhận đã đến nơi bằng ảnh. Tăng thì bảo vệ có thêm thời gian đến nơi. Giảm thì bảo vệ phải đến sớm hơn. Khuyến nghị 5 phút.");
        assertLabel("ONSITE_CROSSCHECK_SECONDS", 60, 10, 600,
                "Thời gian đối chiếu hình ảnh trước và sau khi bảo vệ tự xác nhận đã đến nơi",
                "Khi bảo vệ tự xác nhận đã đến nơi, hệ thống kiểm tra xem máy quay trong khu vực có phát hiện người trong số giây này trước và cùng số giây đó sau lúc xác nhận hay không. Hệ thống ghi nhận có người, không có người hoặc máy quay ngoại tuyến. Tăng thì khoảng thời gian đối chiếu rộng hơn. Giảm thì chỉ xét thời điểm gần lúc xác nhận hơn. Khuyến nghị 60 giây trước và 60 giây sau khi xác nhận.");
        assertLabel("ONSITE_IMAGE_MAX_MB", 10, 1, 50,
                "Dung lượng tối đa của ảnh bảo vệ dùng để tự xác nhận đã đến nơi",
                "Giới hạn này áp dụng cho ảnh định dạng JPEG mà bảo vệ tải lên để tự xác nhận đã đến hiện trường. Tăng thì có thể tải ảnh có dung lượng lớn hơn. Giảm thì ảnh vượt giới hạn mới sẽ bị từ chối. Khuyến nghị 10 MB.");
    }

    private void assertLabel(String key, int value, int min, int max, String description, String tooltip) {
        var row = jdbc.queryForMap(
                "SELECT config_value, min_value, max_value, description, tooltip FROM system_configurations WHERE config_key = ?", key);
        assertThat(row.get("description")).as("%s description", key).isEqualTo(description);
        assertThat((String) row.get("tooltip")).as("%s tooltip", key)
                .contains("Tăng thì", "Giảm thì", "Khuyến nghị").isEqualTo(tooltip);
        assertThat(row.get("config_value")).as("%s value", key).isEqualTo(String.valueOf(value));
        assertThat(((Number) row.get("min_value")).doubleValue()).as("%s min", key).isEqualTo((double) min);
        assertThat(((Number) row.get("max_value")).doubleValue()).as("%s max", key).isEqualTo((double) max);
    }
}
