package com.fa26se040.icss.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.OptionalInt;
import java.util.UUID;

/**
 * V160: phiên bản phiên đăng nhập (users.token_version). Tăng bằng MỘT câu UPDATE nguyên tử (không đọc rồi ghi), nên hai
 * lần đổi mật khẩu cùng lúc không làm mất lượt tăng nào. Dùng JDBC để lấy giá trị mới bằng {@code RETURNING}; chạy trong
 * transaction của người gọi (cùng connection với JPA). Cột này không ghi qua entity (updatable = false) nên save() của luồng
 * khác (bộ đếm đăng nhập V114, sửa hồ sơ) không ghi đè.
 */
@Repository
@RequiredArgsConstructor
public class UserTokenVersionRepository {

    private static final String INCREMENT_SQL =
            "UPDATE users SET token_version = token_version + 1 WHERE id = :id RETURNING token_version";

    private static final String INCREMENT_ALL_SQL =
            "UPDATE users SET token_version = token_version + 1 WHERE id IN (:ids)";

    private final NamedParameterJdbcTemplate jdbc;

    /** @return phiên bản mới; rỗng khi không còn dòng của tài khoản. */
    public OptionalInt increment(UUID userId) {
        List<Integer> rows = jdbc.query(INCREMENT_SQL, new MapSqlParameterSource("id", userId),
                (rs, i) -> rs.getInt("token_version"));
        return rows.isEmpty() ? OptionalInt.empty() : OptionalInt.of(rows.get(0));
    }

    /**
     * Tăng phiên bản của nhiều tài khoản bằng một câu UPDATE (xoá lô import). Cùng transaction của người gọi.
     * @return số dòng đã tăng; danh sách rỗng trả 0 mà không chạy câu lệnh.
     */
    public int incrementAll(Collection<UUID> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return 0;
        }
        return jdbc.update(INCREMENT_ALL_SQL, new MapSqlParameterSource("ids", userIds));
    }
}
