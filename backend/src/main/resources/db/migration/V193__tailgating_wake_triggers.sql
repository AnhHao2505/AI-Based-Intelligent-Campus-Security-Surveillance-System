-- V193: Chuyển thuật toán nghi ngờ bám đuôi sang Co-Moving Wake & Shadow Tracking
--   Mở rộng CHECK constraint cột trigger của surveillance_suspicions để hỗ trợ 3 mẫu mới
--   (TRAILING, SWALLOWED, PEEL_OFF), đồng thời giữ tương thích dữ liệu lịch sử cũ (OCCLUSION, SUDDEN_APPEARANCE).

ALTER TABLE surveillance_suspicions
    DROP CONSTRAINT IF EXISTS chk_surveillance_suspicions_trigger;

ALTER TABLE surveillance_suspicions
    ADD CONSTRAINT chk_surveillance_suspicions_trigger
    CHECK (trigger IN ('TRAILING', 'SWALLOWED', 'PEEL_OFF', 'OCCLUSION', 'SUDDEN_APPEARANCE'));
