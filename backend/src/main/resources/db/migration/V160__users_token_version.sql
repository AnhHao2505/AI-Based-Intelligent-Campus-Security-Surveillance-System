-- V160: thu hồi JWT khi đổi / đặt lại mật khẩu.
--   token_version : phiên bản phiên đăng nhập của tài khoản. JWT mang claim "tv" = giá trị lúc phát; claim khác giá trị
--                   trong DB thì token bị từ chối (REST và STOMP CONNECT). Token cũ không có claim được coi là 0.
-- Chỉ tăng bằng UPDATE nguyên tử (UserTokenVersionRepository); entity User chỉ đọc cột này, giống 3 cột khoá của V114,
-- để save() của luồng khác không ghi đè bằng giá trị cũ.
ALTER TABLE users
    ADD COLUMN token_version INTEGER NOT NULL DEFAULT 0;
