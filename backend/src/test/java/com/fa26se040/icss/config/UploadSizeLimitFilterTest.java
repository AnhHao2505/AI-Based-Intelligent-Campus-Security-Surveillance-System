package com.fa26se040.icss.config;

import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.service.GuestPhotoService;
import com.fa26se040.icss.service.SystemConfigService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.Part;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.util.unit.DataSize;

import java.io.BufferedReader;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** UploadSizeLimitFilter: quyết định theo Content-Length + đường dẫn, không đọc body. */
class UploadSizeLimitFilterTest {

    private static final long MB = 1024L * 1024;

    private static UploadLimitProperties props() {
        Map<String, DataSize> paths = new LinkedHashMap<>();
        paths.put("/api/ai-profile/models", DataSize.ofMegabytes(500));
        paths.put("/api/users/normal/bulk-import", DataSize.ofMegabytes(120));
        paths.put("/api/users/staff/bulk-import", DataSize.ofMegabytes(120));
        paths.put("/api/guest-visits/*/guests/*/photo", DataSize.ofMegabytes(10));
        paths.put("/api/guard-chat/messages/image", DataSize.ofMegabytes(10));
        return new UploadLimitProperties(DataSize.ofMegabytes(10), paths, DataSize.ofMegabytes(500));
    }

    private static UploadSizeLimitFilter filter(int maxGuests, int photoMaxKb) {
        SystemConfigService configs = mock(SystemConfigService.class);
        when(configs.getInt(ConfigKey.GUEST_MAX_PER_VISIT)).thenReturn(maxGuests);
        GuestPhotoService photos = mock(GuestPhotoService.class);
        when(photos.getPhotoMaxKb()).thenReturn(photoMaxKb);
        ObjectProvider<SystemConfigService> cp = provider(configs, SystemConfigService.class);
        ObjectProvider<GuestPhotoService> pp = provider(photos, GuestPhotoService.class);
        return new UploadSizeLimitFilter(props(),
                Map.of(UploadLimitConfig.GUEST_VISIT_CREATE_PATH, () -> UploadLimitConfig.guestVisitCreateLimit(cp, pp)),
                new ObjectMapper());
    }

    private static <T> ObjectProvider<T> provider(T bean, Class<T> type) {
        StaticListableBeanFactory bf = new StaticListableBeanFactory();
        bf.addBean(type.getSimpleName(), bean);
        return bf.getBeanProvider(type);
    }

    /** Request multipart chỉ có header; đọc body / parameter / part sẽ làm test fail. */
    private static HttpServletRequestWrapper request(String uri, long contentLength) {
        MockHttpServletRequest raw = new MockHttpServletRequest("POST", uri);
        raw.setContentType("multipart/form-data; boundary=xyz");
        if (contentLength < 0) {
            raw.addHeader("Transfer-Encoding", "chunked");
        }
        return new HttpServletRequestWrapper(raw) {
            @Override public long getContentLengthLong() { return contentLength; }
            @Override public int getContentLength() { return (int) Math.min(contentLength, Integer.MAX_VALUE); }
            @Override public ServletInputStream getInputStream() { throw new AssertionError("filter read the body"); }
            @Override public BufferedReader getReader() { throw new AssertionError("filter read the body"); }
            @Override public String getParameter(String name) { throw new AssertionError("filter parsed parameters"); }
            @Override public Map<String, String[]> getParameterMap() { throw new AssertionError("filter parsed parameters"); }
            @Override public Collection<Part> getParts() { throw new AssertionError("filter parsed parts"); }
        };
    }

    private record Result(int status, boolean passed, String body) {}

    private static Result run(UploadSizeLimitFilter f, HttpServletRequestWrapper req) throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        AtomicBoolean passed = new AtomicBoolean(false);
        FilterChain chain = (rq, rs) -> passed.set(true);
        f.doFilter(req, res, chain);
        return new Result(res.getStatus(), passed.get(), res.getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("Ảnh khách 5MB -> qua filter")
    void guestPhoto5MbPasses() throws Exception {
        Result r = run(filter(10, 2048), request("/api/guest-visits/v1/guests/g1/photo", 5 * MB));
        assertThat(r.passed()).isTrue();
    }

    @Test
    @DisplayName("Ảnh khách 20MB -> 413 PAYLOAD_TOO_LARGE, không gọi chain, không đọc body, Connection: close")
    void guestPhoto20MbRejected() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        AtomicBoolean passed = new AtomicBoolean(false);
        filter(10, 2048).doFilter(request("/api/guest-visits/v1/guests/g1/photo", 20 * MB), res, (a, b) -> passed.set(true));

        assertThat(passed).isFalse();
        assertThat(res.getStatus()).isEqualTo(413);
        assertThat(res.getHeader("Connection")).isEqualTo("close");
        String body = res.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(body).contains("\"errorCode\":\"PAYLOAD_TOO_LARGE\"").contains("\"httpCode\":413").contains("tối đa 10MB");
    }

    @Test
    @DisplayName("Model AI 200MB -> qua filter (giới hạn 500MB)")
    void model200MbPasses() throws Exception {
        assertThat(run(filter(10, 2048), request("/api/ai-profile/models", 200 * MB)).passed()).isTrue();
    }

    @Test
    @DisplayName("Model AI 501MB -> 413")
    void modelOverHardCapRejected() throws Exception {
        assertThat(run(filter(10, 2048), request("/api/ai-profile/models", 501 * MB)).status()).isEqualTo(413);
    }

    @Test
    @DisplayName("Bulk import 110MB -> qua; 121MB -> 413")
    void bulkImport() throws Exception {
        assertThat(run(filter(10, 2048), request("/api/users/normal/bulk-import", 110 * MB)).passed()).isTrue();
        assertThat(run(filter(10, 2048), request("/api/users/staff/bulk-import", 121 * MB)).status()).isEqualTo(413);
    }

    @Test
    @DisplayName("Endpoint multipart khác (tạo tài khoản) -> mặc định 10MB")
    void defaultLimit() throws Exception {
        assertThat(run(filter(10, 2048), request("/api/users/staff-accounts", 9 * MB)).passed()).isTrue();
        assertThat(run(filter(10, 2048), request("/api/users/staff-accounts", 11 * MB)).status()).isEqualTo(413);
    }

    @Test
    @DisplayName("Multipart không có Content-Length (chunked) -> 411 LENGTH_REQUIRED")
    void chunkedRejected() throws Exception {
        Result r = run(filter(10, 2048), request("/api/guard-chat/messages/image", -1));
        assertThat(r.passed()).isFalse();
        assertThat(r.status()).isEqualTo(411);
        assertThat(r.body()).contains("\"errorCode\":\"LENGTH_REQUIRED\"");
    }

    @Test
    @DisplayName("Multipart không có cả Content-Length lẫn Transfer-Encoding (body rỗng theo HTTP/1.1) -> cho qua")
    void noLengthNoTransferEncodingPasses() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/guard-chat/messages/image");
        req.setContentType("multipart/form-data; boundary=xyz");
        MockHttpServletResponse res = new MockHttpServletResponse();
        AtomicBoolean passed = new AtomicBoolean(false);
        filter(10, 2048).doFilter(req, res, (a, b) -> passed.set(true));
        assertThat(passed).isTrue();
    }

    @Test
    @DisplayName("Request không phải multipart -> bỏ qua (kể cả thiếu Content-Length)")
    void nonMultipartSkipped() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/guest-visits/v1/guests/g1/photo");
        req.setContentType("application/json");
        MockHttpServletResponse res = new MockHttpServletResponse();
        AtomicBoolean passed = new AtomicBoolean(false);
        filter(10, 2048).doFilter(req, res, (a, b) -> passed.set(true));
        assertThat(passed).isTrue();
    }

    @Test
    @DisplayName("Tạo lượt khách mặc định (10 khách x 2MB + 1MB = 21MB): 21MB qua, 22MB -> 413")
    void guestVisitCreateDefault() throws Exception {
        assertThat(run(filter(10, 2048), request("/api/guest-visits", 21 * MB)).passed()).isTrue();
        assertThat(run(filter(10, 2048), request("/api/guest-visits", 22 * MB)).status()).isEqualTo(413);
    }

    @Test
    @DisplayName("GUEST_MAX_PER_VISIT = 20 -> request 20 khách x 2MB (+ phần form) không bị 413")
    void guestVisitCreateFollowsConfig() throws Exception {
        assertThat(run(filter(20, 2048), request("/api/guest-visits", 20 * 2 * MB + 512 * 1024)).passed()).isTrue();
    }

    @Test
    @DisplayName("Giới hạn tạo lượt khách không vượt trần 500MB (50 khách x 10MB + 1MB)")
    void guestVisitCreateCappedByHardCap() {
        assertThat(filter(50, 10240).resolveLimit("/api/guest-visits")).isEqualTo(500 * MB);
    }

    @Test
    @DisplayName("Không đọc được cấu hình -> mặc định 10 x 2MB + 1MB")
    void guestVisitCreateFallsBackWhenConfigFails() {
        SystemConfigService configs = mock(SystemConfigService.class);
        when(configs.getInt(ConfigKey.GUEST_MAX_PER_VISIT)).thenThrow(new IllegalStateException("cache down"));
        long limit = UploadLimitConfig.guestVisitCreateLimit(
                provider(configs, SystemConfigService.class), new StaticListableBeanFactory().getBeanProvider(GuestPhotoService.class));
        assertThat(limit).isEqualTo(10 * 2 * MB + MB);
    }
}
