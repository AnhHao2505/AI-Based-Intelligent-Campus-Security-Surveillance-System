package com.fa26se040.icss.service;

import com.fa26se040.icss.exception.IncidentOnSiteException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class IncidentOnSiteImageTest {

    @Test
    void rejectsOversizedMultipartBeforeReadingItsBytes() throws Exception {
        MultipartFile image = mock(MultipartFile.class);
        when(image.getSize()).thenReturn(2L * 1024 * 1024 + 1);

        assertThrows(IncidentOnSiteException.class, () -> IncidentOnSiteService.readJpeg(image, 2));

        verify(image, never()).getBytes();
    }

    @Test
    void requiresBothJpegMarkersAndAcceptsTheSizeLimit() {
        byte[] image = new byte[1024 * 1024];
        image[0] = (byte) 0xFF;
        image[1] = (byte) 0xD8;
        image[2] = (byte) 0xFF;
        image[image.length - 2] = (byte) 0xFF;
        image[image.length - 1] = (byte) 0xD9;
        assertArrayEquals(image, IncidentOnSiteService.readJpeg(new MockMultipartFile("image", image), 1));

        byte[] missingEoi = image.clone();
        missingEoi[missingEoi.length - 1] = 0;
        assertThrows(IncidentOnSiteException.class,
                () -> IncidentOnSiteService.readJpeg(new MockMultipartFile("image", missingEoi), 1));

        byte[] missingSoi = image.clone();
        missingSoi[2] = 0;
        assertThrows(IncidentOnSiteException.class,
                () -> IncidentOnSiteService.readJpeg(new MockMultipartFile("image", missingSoi), 1));
    }
}
