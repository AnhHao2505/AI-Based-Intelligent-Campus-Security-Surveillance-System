package com.fa26se040.icss.controller;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Sort;

import static org.assertj.core.api.Assertions.assertThat;

/** Whitelist tham số sort của GET /api/users (UserController.resolveUserSort). */
class UserControllerSortTest {

    @ParameterizedTest
    @CsvSource({
            "'fullName,asc', fullName, ASC",
            "'fullName,DESC', fullName, DESC",
            "'userCode,Asc', userCode, ASC",
            "'email,desc', email, DESC",
            "'createdAt,asc', createdAt, ASC",
            "' fullName , asc ', fullName, ASC"
    })
    @DisplayName("Field trong whitelist + chiều asc/desc (không phân biệt hoa thường) -> dùng đúng giá trị client gửi")
    void allowedFieldAndDirection(String sort, String property, Sort.Direction direction) {
        assertThat(UserController.resolveUserSort(sort)).isEqualTo(Sort.by(direction, property));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "password,asc",
            "password,desc",
            "abc,asc",
            "role,asc",
            "fullName,sideways",
            "fullName",
            "fullName,asc,extra",
            "fullname,asc",
            ",asc"
    })
    @DisplayName("Giá trị không hợp lệ -> rơi về sắp xếp mặc định createdAt,desc")
    void invalidValueFallsBackToDefault(String sort) {
        assertThat(UserController.resolveUserSort(sort)).isEqualTo(Sort.by(Sort.Direction.DESC, "createdAt"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @DisplayName("Không gửi sort -> mặc định createdAt,desc")
    void missingSortFallsBackToDefault(String sort) {
        assertThat(UserController.resolveUserSort(sort)).isEqualTo(Sort.by(Sort.Direction.DESC, "createdAt"));
    }
}
