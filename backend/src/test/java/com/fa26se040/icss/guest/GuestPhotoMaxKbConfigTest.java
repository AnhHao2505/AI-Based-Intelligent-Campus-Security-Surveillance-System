package com.fa26se040.icss.guest;

import com.fa26se040.icss.config.TechnicalDefaults;
import com.fa26se040.icss.entity.Guest;
import com.fa26se040.icss.entity.GuestVisit;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.GuestVisitStatus;
import com.fa26se040.icss.service.GuestPhotoService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

/**
 * V141 + V191: dung lượng tối đa ảnh khách đọc từ @Value guestPhotoMaxKb (mặc định TechnicalDefaults.GUEST_PHOTO_MAX_KB = 2048).
 */
class GuestPhotoMaxKbConfigTest extends GuestTestSupport {

    @Autowired private GuestPhotoService photoService;
    @Autowired private JdbcTemplate jdbc;

    @AfterEach
    void restoreDefault() {
        ReflectionTestUtils.setField(photoService, "guestPhotoMaxKb", TechnicalDefaults.GUEST_PHOTO_MAX_KB);
    }

    private void setPhotoMaxKb(int kb) {
        ReflectionTestUtils.setField(photoService, "guestPhotoMaxKb", kb);
    }

    private int eligibilityLimit() throws Exception {
        MvcResult r = send(get("/api/guest-visits/eligibility"), hostL2, null).andReturn();
        assertEquals(200, status(r), r.getResponse().getContentAsString());
        return json(r).path("data").path("photoMaxKb").asInt();
    }

    /** Host tạo lượt 1 khách, ảnh JPG đúng {@code bytes} byte. */
    private MvcResult createWithPhoto(int bytes) throws Exception {
        Map<String, Object> body = createBody(future(60), future(180), List.of(internalArea),
                List.of(guestInput("Khách Giới Hạn", null)));
        return createVisitRaw(hostL2, withConsent(body),
                List.of(photo("khach.jpg", "image/jpeg", new byte[bytes]))).andReturn();
    }

    /** Host gắn / thay ảnh cho một khách của lượt mình. */
    private MvcResult attach(User actor, GuestVisit v, Guest g, int bytes) throws Exception {
        return mockMvc.perform(multipart("/api/guest-visits/" + v.getId() + "/guests/" + g.getId() + "/photo")
                .file(new MockMultipartFile("file", "khach.jpg", "image/jpeg", new byte[bytes]))
                .param("consentConfirmed", "true")
                .param("consentNoticeVersion", TechnicalDefaults.GUEST_CONSENT_NOTICE_VERSION)
                .header("Authorization", bearer(actor))).andReturn();
    }

    private void assertTooBig(MvcResult r, int expectedKb) throws Exception {
        assertEquals(400, status(r), r.getResponse().getContentAsString());
        assertEquals("ERR_GUEST_033", errorCode(r));
        assertTrue(message(r).contains("tối đa " + expectedKb + " KB"), message(r));
    }

    @Test
    @DisplayName("V191: khoá GUEST_PHOTO_MAX_KB không còn trong DB; service và /eligibility đọc mặc định 2048 KB")
    void seededConfig() throws Exception {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM system_configurations WHERE config_key = 'GUEST_PHOTO_MAX_KB'", Integer.class);
        assertEquals(0, count);
        assertEquals(2048, TechnicalDefaults.GUEST_PHOTO_MAX_KB);
        assertEquals(2048, photoService.getPhotoMaxKb());
        assertEquals(2048, eligibilityLimit());
    }

    @Test
    @DisplayName("V141 + V191: đổi guestPhotoMaxKb có hiệu lực ngay cho tạo lượt, gắn ảnh, thay ảnh và /eligibility")
    void updatedLimit_appliesImmediatelyToAllPhotoPaths() throws Exception {
        setPhotoMaxKb(100);
        assertEquals(100, eligibilityLimit());

        assertTooBig(createWithPhoto(100 * 1024 + 1), 100);
        MvcResult created = createWithPhoto(100 * 1024);
        assertEquals(201, status(created), created.getResponse().getContentAsString());

        GuestVisit v = newVisit(hostL2, GuestVisitStatus.PENDING, future(300), future(420), List.of(internalArea), "Khách Gắn Ảnh");
        Guest g = guestsOf(v.getId()).get(0);
        assertTooBig(attach(hostL2, v, g, 100 * 1024 + 1), 100);
        MvcResult attached = attach(hostL2, v, g, 100 * 1024);
        assertEquals(200, status(attached), attached.getResponse().getContentAsString());

        assertTooBig(attach(hostL2, v, g, 150 * 1024), 100);

        setPhotoMaxKb(300);
        assertEquals(300, eligibilityLimit());
        MvcResult replaced = attach(hostL2, v, g, 150 * 1024);
        assertEquals(200, status(replaced), replaced.getResponse().getContentAsString());
        assertTooBig(attach(hostL2, v, g, 300 * 1024 + 1), 300);
    }

    @Test
    @DisplayName("V141 + V191: giá trị ngoài khoảng 100–10240 tự fallback về mặc định 2048 KB")
    void legacyOutOfRangeValue_fallsBackToDefault() throws Exception {
        setPhotoMaxKb(50);

        assertEquals(TechnicalDefaults.GUEST_PHOTO_MAX_KB, photoService.getPhotoMaxKb());
        assertEquals(2048, eligibilityLimit());
        GuestVisit v = newVisit(hostL2, GuestVisitStatus.PENDING, future(300), future(420), List.of(internalArea), "Khách Dữ Liệu Cũ");
        MvcResult r = attach(hostL2, v, guestsOf(v.getId()).get(0), 1000 * 1024);
        assertEquals(200, status(r), r.getResponse().getContentAsString());
    }

    @Test
    @DisplayName("ADMIN không còn gắn ảnh khách (403): đường nhận ảnh chỉ còn tạo lượt và gắn / thay ảnh của host")
    void adminCannotAttachPhoto() throws Exception {
        GuestVisit v = newVisit(hostL2, GuestVisitStatus.PENDING, future(300), future(420), List.of(internalArea), "Khách Admin");
        MvcResult r = attach(admin, v, guestsOf(v.getId()).get(0), 1024);
        assertEquals(403, status(r));
    }
}
