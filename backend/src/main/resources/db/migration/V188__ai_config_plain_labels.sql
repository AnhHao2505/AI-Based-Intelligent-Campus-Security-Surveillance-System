UPDATE system_configurations
SET description = 'Thời gian chờ trước khi báo máy quay mất kết nối',
    tooltip = 'Hệ thống chỉ báo máy quay ngoại tuyến khi mất kết nối liên tục đủ số giây này. Tăng thì ít báo nhầm khi mạng chập chờn. Giảm thì phát hiện mất kết nối sớm hơn. Khuyến nghị 20 giây.'
WHERE config_key = 'CAMERA_OFFLINE_CONFIRM_SECONDS';

UPDATE system_configurations
SET description = 'Thời gian chờ máy quay xác nhận đã áp dụng cấu hình mới',
    tooltip = 'Sau khi kích hoạt cấu hình mới, máy quay trực tuyến có số giây này để xác nhận đã áp dụng. Nếu quá hạn mà máy vẫn dùng phiên bản cũ, hệ thống báo áp dụng thất bại và thông báo cho quản trị viên. Tăng thì máy có thêm thời gian xác nhận. Giảm thì quản trị viên nhận thông báo sớm hơn nếu máy chưa áp dụng. Khuyến nghị 30 giây.'
WHERE config_key = 'AI_PROFILE_APPLY_TIMEOUT_SECONDS';

UPDATE system_configurations
SET description = 'Dung lượng tối đa của tệp mô hình tải lên',
    tooltip = 'Giới hạn dung lượng tệp mô hình nhận diện vật thể YOLO (.onnx hoặc .pt) áp dụng từ lần tải lên tiếp theo. Tăng thì có thể tải lên mô hình lớn hơn, nhưng tốn thêm dung lượng lưu trữ và thiết bị biên mất nhiều thời gian tải về hơn. Giảm thì hệ thống chặn sớm các tệp quá lớn. Khuyến nghị 200 MB.'
WHERE config_key = 'AI_MODEL_MAX_UPLOAD_MB';

UPDATE system_configurations
SET description = 'Thời gian chờ kiểm tra mô hình mới',
    tooltip = 'Thiết bị biên có số giây này để chuyển tệp .pt sang .onnx hoặc chạy thử mô hình. Quá hạn mà chưa có kết quả, hệ thống từ chối mô hình. Quản trị viên có thể chọn Kiểm tra lại. Tăng thì thiết bị chậm có thêm thời gian xử lý mô hình lớn. Giảm thì phát hiện sớm hơn khi thiết bị không phản hồi. Khuyến nghị 300 giây.'
WHERE config_key = 'AI_MODEL_CONVERT_TIMEOUT_SECONDS';

UPDATE system_configurations
SET description = 'Thời gian chờ tối đa trước khi đổi sang mô hình mới',
    tooltip = 'Máy quay chờ đến khi không còn theo dõi người hay vật trong khung hình rồi mới đổi mô hình. Hết thời gian chờ, máy sẽ đổi ngay. Thời gian này được cộng vào thời hạn xác nhận áp dụng cấu hình khi đổi mô hình. Tăng thì giảm nguy cơ mất dấu người hoặc vật. Giảm thì máy đổi mô hình sớm hơn. Đặt 0 để đổi ngay. Khuyến nghị 120 giây.'
WHERE config_key = 'AI_MODEL_SWAP_MAX_WAIT_SECONDS';

UPDATE system_configurations
SET description = 'Thời hạn bảo vệ phải đến hiện trường sau khi nhận sự cố',
    tooltip = 'Ở khu vực an ninh cao, sự cố xâm nhập do vật thể chuyển động hoặc động vật phải được xác minh tại hiện trường trước khi đóng. Từ lúc nhận sự cố, bảo vệ có số phút này để được máy quay trong khu vực nhận diện hoặc tự xác nhận đã đến nơi bằng ảnh. Tăng thì bảo vệ có thêm thời gian đến nơi. Giảm thì bảo vệ phải đến sớm hơn. Khuyến nghị 5 phút.'
WHERE config_key = 'ONSITE_ARRIVAL_DEADLINE_MINUTES';

UPDATE system_configurations
SET description = 'Thời gian đối chiếu hình ảnh trước và sau khi bảo vệ tự xác nhận đã đến nơi',
    tooltip = 'Khi bảo vệ tự xác nhận đã đến nơi, hệ thống kiểm tra xem máy quay trong khu vực có phát hiện người trong số giây này trước và cùng số giây đó sau lúc xác nhận hay không. Hệ thống ghi nhận có người, không có người hoặc máy quay ngoại tuyến. Tăng thì khoảng thời gian đối chiếu rộng hơn. Giảm thì chỉ xét thời điểm gần lúc xác nhận hơn. Khuyến nghị 60 giây trước và 60 giây sau khi xác nhận.'
WHERE config_key = 'ONSITE_CROSSCHECK_SECONDS';

UPDATE system_configurations
SET description = 'Dung lượng tối đa của ảnh bảo vệ dùng để tự xác nhận đã đến nơi',
    tooltip = 'Giới hạn này áp dụng cho ảnh định dạng JPEG mà bảo vệ tải lên để tự xác nhận đã đến hiện trường. Tăng thì có thể tải ảnh có dung lượng lớn hơn. Giảm thì ảnh vượt giới hạn mới sẽ bị từ chối. Khuyến nghị 10 MB.'
WHERE config_key = 'ONSITE_IMAGE_MAX_MB';
