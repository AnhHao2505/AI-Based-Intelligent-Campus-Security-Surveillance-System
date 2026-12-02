package com.fa26se040.icss.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.fa26se040.icss.entity.User;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.UUID;

@Slf4j
@Component
public class JwtTokenProvider {

    private final SecretKey key;
    private final long expirationMs;

    public JwtTokenProvider(
            @Value("${app.jwt.secret}") String secret,
            @Value("${app.jwt.expiration-ms}") long expirationMs) {
        this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.expirationMs = expirationMs;
    }

    public String generateToken(User user) {
        Date now = new Date();
        Date expiryDate = new Date(now.getTime() + expirationMs);

        return Jwts.builder()
                .subject(user.getId().toString())
                .claim("email", user.getEmail())
                .claim("role", user.getRole().name())
                .claim("fullName", user.getFullName())
                .claim(TOKEN_VERSION_CLAIM, versionOf(user))
                .issuedAt(now)
                .expiration(expiryDate)
                .signWith(key)
                .compact();
    }

    /** V160: claim phiên bản phiên đăng nhập (users.token_version lúc phát token). */
    public static final String TOKEN_VERSION_CLAIM = "tv";

    /** Phiên bản hiện tại của tài khoản; null (entity chưa đọc lại từ DB sau khi tạo) coi như 0 = giá trị mặc định của cột. */
    public static int versionOf(User user) {
        return user.getTokenVersion() != null ? user.getTokenVersion() : 0;
    }

    /**
     * V160: phiên bản ghi trong token. Token phát trước V160 không có claim -> 0, để triển khai không đăng xuất mọi người
     * (tài khoản chưa đổi mật khẩu lần nào có token_version = 0). Claim không phải số -> -1, không khớp phiên bản nào.
     */
    public int getTokenVersionFromToken(String token) {
        Object value = getClaims(token).get(TOKEN_VERSION_CLAIM);
        if (value == null) {
            return 0;
        }
        return value instanceof Number number ? number.intValue() : -1;
    }

    public UUID getUserIdFromToken(String token) {
        Claims claims = getClaims(token);
        return UUID.fromString(claims.getSubject());
    }

    public String getEmailFromToken(String token) {
        Claims claims = getClaims(token);
        return claims.get("email", String.class);
    }

    public String getRoleFromToken(String token) {
        Claims claims = getClaims(token);
        return claims.get("role", String.class);
    }

    public boolean validateToken(String token) {
        try {
            Jwts.parser()
                    .verifyWith(key)
                    .build()
                    .parseSignedClaims(token);
            return true;
        } catch (JwtException | IllegalArgumentException e) {
            log.error("Invalid JWT token: {}", e.getMessage());
        }
        return false;
    }

    private Claims getClaims(String token) {
        return Jwts.parser()
                .verifyWith(key)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }
}
