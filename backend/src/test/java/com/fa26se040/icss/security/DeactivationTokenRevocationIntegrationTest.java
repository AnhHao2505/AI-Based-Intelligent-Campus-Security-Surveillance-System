package com.fa26se040.icss.security;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.config.WebSocketAuthChannelInterceptor;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.service.NotificationService;
import com.fa26se040.icss.service.UserService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessagingException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * V160: vô hiệu hoá / xoá tài khoản làm mọi JWT phát trước đó mất hiệu lực vĩnh viễn (users.token_version tăng cùng
 * transaction), nên kích hoạt lại / khôi phục sau đó không làm token cũ dùng được trở lại. Dùng đăng nhập thật và
 * UserService thật (commit thật). Cùng bộ mock với TokenRevocationIntegrationTest để dùng chung Spring context.
 */
class DeactivationTokenRevocationIntegrationTest extends AbstractIntegrationTest {

    private static final String PROTECTED_URL = "/api/notifications/unread-count";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository userRepository;
    @Autowired private UserService userService;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private WebSocketAuthChannelInterceptor stompInterceptor;

    @MockBean private NotificationService notificationService;
    @MockBean private GoogleTokenVerifier googleTokenVerifier;

    private final String password = "Pw" + UUID.randomUUID().toString().substring(0, 8) + "1a";
    private final List<UUID> createdIds = new ArrayList<>();
    private User admin;

    @AfterAll
    void cleanUp() {
        for (UUID id : createdIds) {
            userRepository.findById(id).ifPresent(u -> {
                u.setIsActive(false);
                userRepository.save(u);
            });
        }
    }

    private User newUser(Role role) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        User u = userRepository.save(User.builder()
                .email("dtr." + role.name().toLowerCase() + "." + suffix + "@fpt.edu.vn")
                .userCode("DTR-" + suffix)
                .fullName("DTR " + suffix)
                .password(passwordEncoder.encode(password))
                .role(role)
                .accessLevel(1)
                .isActive(true)
                .build());
        createdIds.add(u.getId());
        return u;
    }

    private User admin() {
        if (admin == null) {
            admin = newUser(Role.ADMIN);
        }
        return admin;
    }

    private static MockHttpServletRequestBuilder fromUniqueIp(MockHttpServletRequestBuilder builder) {
        String ip = "10.161." + ThreadLocalRandom.current().nextInt(1, 255) + "." + ThreadLocalRandom.current().nextInt(1, 255);
        return builder.with(request -> {
            request.setRemoteAddr(ip);
            return request;
        });
    }

    /** Đăng nhập thật bằng e-mail + mật khẩu, trả JWT (không in ra log). */
    private String loginToken(User user) throws Exception {
        MvcResult r = mockMvc.perform(fromUniqueIp(post("/api/auth/login"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("email", user.getEmail(), "password", password))))
                .andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        JsonNode body = objectMapper.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
        return body.path("data").path("accessToken").asText();
    }

    private int status(String token) throws Exception {
        return mockMvc.perform(get(PROTECTED_URL).header("Authorization", "Bearer " + token)).andReturn().getResponse().getStatus();
    }

    private int dbTokenVersion(User user) {
        Integer v = jdbc.queryForObject("SELECT token_version FROM users WHERE id = ?", Integer.class, user.getId());
        return v != null ? v : -1;
    }

    private void stompConnect(String token) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(StompCommand.CONNECT);
        accessor.setSessionId("dtr-" + UUID.randomUUID());
        accessor.setNativeHeader("Authorization", "Bearer " + token);
        accessor.setLeaveMutable(true);
        Message<byte[]> message = MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
        stompInterceptor.preSend(message, mock(MessageChannel.class));
    }

    @Test
    @DisplayName("Vô hiệu hoá rồi kích hoạt lại: token cũ bị 401 (REST) và bị từ chối ở STOMP CONNECT; đăng nhập lại dùng được")
    void deactivateThenReactivate_oldTokenStaysRevoked() throws Exception {
        User user = newUser(Role.GUARD);
        User bystander = newUser(Role.NORMAL_USER);
        String oldToken = loginToken(user);
        String bystanderToken = loginToken(bystander);
        assertThat(status(oldToken)).isEqualTo(200);
        assertThat(dbTokenVersion(user)).isZero();

        userService.toggleActive(user.getId(), admin().getEmail());   // vô hiệu hoá
        userService.toggleActive(user.getId(), admin().getEmail());   // kích hoạt lại
        assertThat(userRepository.findById(user.getId()).orElseThrow().getIsActive()).isTrue();
        assertThat(dbTokenVersion(user)).isEqualTo(1);

        assertThat(status(oldToken)).isEqualTo(401);
        assertThatThrownBy(() -> stompConnect(oldToken)).isInstanceOf(MessagingException.class);

        String newToken = loginToken(user);
        assertThat(status(newToken)).isEqualTo(200);
        assertThatCode(() -> stompConnect(newToken));

        assertThat(dbTokenVersion(bystander)).isZero();
        assertThat(status(bystanderToken)).isEqualTo(200);
    }

    @Test
    @DisplayName("Xoá mềm tài khoản: tăng phiên bản; người khác không bị ảnh hưởng")
    void softDelete_bumpsTokenVersion() throws Exception {
        User user = newUser(Role.FACILITY_MANAGER);
        User bystander = newUser(Role.NORMAL_USER);
        loginToken(user);

        userService.softDelete(user.getId(), admin().getEmail());

        assertThat(dbTokenVersion(user)).isEqualTo(1);
        assertThat(dbTokenVersion(bystander)).isZero();
    }

    @Test
    @DisplayName("Gỡ cả lô import: mọi tài khoản trong lô tăng phiên bản; tài khoản ngoài lô không bị ảnh hưởng")
    void deleteBatch_bumpsTokenVersionOfBatchOnly() {
        UUID batchId = UUID.randomUUID();
        User inBatchA = newUser(Role.NORMAL_USER);
        User inBatchB = newUser(Role.NORMAL_USER);
        User outside = newUser(Role.NORMAL_USER);
        jdbc.update("UPDATE users SET import_batch_id = ? WHERE id IN (?, ?)", batchId, inBatchA.getId(), inBatchB.getId());

        userService.deleteBatch(batchId, admin().getEmail());

        assertThat(dbTokenVersion(inBatchA)).isEqualTo(1);
        assertThat(dbTokenVersion(inBatchB)).isEqualTo(1);
        assertThat(dbTokenVersion(outside)).isZero();
    }

    private static void assertThatCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable callable) {
        org.assertj.core.api.Assertions.assertThatCode(callable).doesNotThrowAnyException();
    }
}
