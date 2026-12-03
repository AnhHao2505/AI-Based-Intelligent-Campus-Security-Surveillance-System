package com.fa26se040.icss.scheduler;

import com.fa26se040.icss.service.IncidentDeadLetterRetentionService;
import com.fa26se040.icss.service.MediaRetentionService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** V161: mỗi bước dọn của tác vụ hằng ngày bọc try/catch riêng, bước lỗi không chặn bước còn lại. */
class MediaRetentionSchedulerTest {

    private final MediaRetentionService media = mock(MediaRetentionService.class);
    private final IncidentDeadLetterRetentionService deadLetters = mock(IncidentDeadLetterRetentionService.class);
    private final MediaRetentionScheduler scheduler = new MediaRetentionScheduler(media, deadLetters);

    @Test
    @DisplayName("Dọn ảnh lỗi -> vẫn dọn tin MQTT sự cố lỗi đã xem")
    void mediaStepFails_deadLetterStepStillRuns() {
        doThrow(new IllegalStateException("MinIO down")).when(media).purgeExpiredMedia(any());

        assertDoesNotThrow(scheduler::purge);

        verify(deadLetters).purgeExpiredReviewed(any());
    }

    @Test
    @DisplayName("Dọn tin MQTT sự cố lỗi lỗi -> bước dọn ảnh vẫn chạy và lỗi không làm hỏng tác vụ")
    void deadLetterStepFails_mediaStepStillRunsAndNoException() {
        doThrow(new IllegalStateException("DB down")).when(deadLetters).purgeExpiredReviewed(any());

        assertDoesNotThrow(scheduler::purge);

        verify(media).purgeExpiredMedia(any());
        verify(deadLetters).purgeExpiredReviewed(any());
    }
}
