package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.UserInfo;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/** LC-04: tra cứu theo mã người dùng không được trả thêm dữ liệu — UserInfo không có createdAt. Không cần DB. */
@ExtendWith(MockitoExtension.class)
class UserServiceGetUserByCodeCreatedAtTest {

    @Mock
    private UserRepository userRepository;

    @InjectMocks
    private UserService userService;

    @Test
    @DisplayName("getUserByCode: createdAt luôn null dù user có ngày tạo; các trường cũ vẫn trả")
    void getUserByCode_doesNotExposeCreatedAt() {
        User u = User.builder().id(UUID.randomUUID()).userCode("SV19001").fullName("Nguyễn Văn A")
                .email("nva@fpt.edu.vn").role(Role.NORMAL_USER).isActive(true).accessLevel(1)
                .createdAt(OffsetDateTime.of(2026, 12, 3, 17, 30, 0, 0, ZoneOffset.UTC)).build();
        when(userRepository.findByUserCodeAndDeletedAtIsNull("SV19001")).thenReturn(Optional.of(u));

        UserInfo info = userService.getUserByCode("SV19001");

        assertThat(info.getCreatedAt()).isNull();
        assertThat(info.getUserCode()).isEqualTo("SV19001");
        assertThat(info.getEmail()).isEqualTo("nva@fpt.edu.vn");
    }
}
