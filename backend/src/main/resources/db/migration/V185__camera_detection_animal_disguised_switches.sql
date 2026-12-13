-- V185: công tắc theo camera cho cảnh báo động vật xâm nhập (ANIMAL_INTRUSION) và người hoá trang / che mặt
-- (DISGUISED_PERSON). Mặc định bật để giữ hành vi trước V185.
-- Tắt DISGUISED_PERSON: người che mặt đi theo luật người lạ (unknown_alert_enabled), người mặc đồ thú đi theo luật động vật.
ALTER TABLE camera_detection_settings
    ADD COLUMN animal_alert_enabled BOOLEAN NOT NULL DEFAULT true,
    ADD COLUMN disguised_alert_enabled BOOLEAN NOT NULL DEFAULT true;
