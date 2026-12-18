package com.fa26se040.icss.config;

import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.service.GuestPhotoService;
import com.fa26se040.icss.service.SystemConfigService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Đăng ký {@link UploadSizeLimitFilter} với order {@link Ordered#HIGHEST_PRECEDENCE}: chạy trước Spring Security
 * (DelegatingFilterProxy, order -100) và mọi filter có thể gọi getParameter().
 */
@Slf4j
@Configuration
@EnableConfigurationProperties(UploadLimitProperties.class)
public class UploadLimitConfig {

    /** Tạo lượt khách: một request mang ảnh của mọi khách (GuestVisitController.create). */
    static final String GUEST_VISIT_CREATE_PATH = "/api/guest-visits";
    /** Phần dự phòng cho JSON "data" + ranh giới multipart ở request tạo lượt khách. */
    static final long GUEST_VISIT_FORM_OVERHEAD_BYTES = 1024L * 1024;

    @Bean
    public FilterRegistrationBean<UploadSizeLimitFilter> uploadSizeLimitFilter(
            UploadLimitProperties properties,
            ObjectProvider<SystemConfigService> systemConfigService,
            ObjectProvider<GuestPhotoService> guestPhotoService,
            ObjectMapper objectMapper) {
        LongSupplier guestVisitCreate = () -> guestVisitCreateLimit(systemConfigService, guestPhotoService);
        UploadSizeLimitFilter filter = new UploadSizeLimitFilter(
                properties, Map.of(GUEST_VISIT_CREATE_PATH, guestVisitCreate), objectMapper);
        FilterRegistrationBean<UploadSizeLimitFilter> reg = new FilterRegistrationBean<>(filter);
        reg.setName("uploadSizeLimitFilter");
        reg.addUrlPatterns("/*");
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return reg;
    }

    /**
     * Giới hạn request tạo lượt khách = GUEST_MAX_PER_VISIT (system_configurations, đọc từ cache của
     * SystemConfigService, đổi trên màn hình là có hiệu lực ngay) x dung lượng ảnh khách tối đa
     * (GuestPhotoService.getPhotoMaxKb, icss.technical.guest-photo-max-kb từ V191) + 1MB cho phần form.
     * Không đọc được thì dùng mặc định 10 x 2MB + 1MB. Filter kẹp thêm theo hardCap.
     */
    static long guestVisitCreateLimit(ObjectProvider<SystemConfigService> systemConfigService,
                                      ObjectProvider<GuestPhotoService> guestPhotoService) {
        int maxGuests = Integer.parseInt(ConfigKey.GUEST_MAX_PER_VISIT.getDefaultValue());
        int photoMaxKb = TechnicalDefaults.GUEST_PHOTO_MAX_KB;
        try {
            SystemConfigService configs = systemConfigService.getIfAvailable();
            if (configs != null) {
                maxGuests = configs.getInt(ConfigKey.GUEST_MAX_PER_VISIT);
            }
            GuestPhotoService photos = guestPhotoService.getIfAvailable();
            if (photos != null) {
                photoMaxKb = photos.getPhotoMaxKb();
            }
        } catch (RuntimeException e) {
            log.warn("Cannot read guest upload limit config, using defaults: {}", e.getMessage());
            maxGuests = Integer.parseInt(ConfigKey.GUEST_MAX_PER_VISIT.getDefaultValue());
            photoMaxKb = TechnicalDefaults.GUEST_PHOTO_MAX_KB;
        }
        return (long) Math.max(1, maxGuests) * photoMaxKb * 1024L + GUEST_VISIT_FORM_OVERHEAD_BYTES;
    }
}
