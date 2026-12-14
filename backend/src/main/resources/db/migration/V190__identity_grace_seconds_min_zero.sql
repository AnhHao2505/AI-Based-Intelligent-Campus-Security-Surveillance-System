-- V190: Cho phép đặt Thời gian chờ xác định danh tính (identity_grace_seconds) tối thiểu bằng 0 giây.
UPDATE ai_profile_param_specs
SET min_value  = 0.0,
    tooltip_vi = 'Sau khi phát hiện người, AI chờ tối đa số giây này để nhận diện khuôn mặt trước khi đánh giá quyền vào khu vực. 0 = đánh giá ngay không chờ. Tăng: ít báo nhầm người lạ khi mặt chưa rõ, nhưng cảnh báo đến chậm hơn. Giảm: cảnh báo nhanh hơn, dễ báo nhầm.'
WHERE param_key = 'identity_grace_seconds';
