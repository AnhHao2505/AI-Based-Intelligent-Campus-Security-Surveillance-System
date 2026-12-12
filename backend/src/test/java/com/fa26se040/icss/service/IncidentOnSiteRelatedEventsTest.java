package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.incident.IncidentRelatedEventResponse;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.entity.IncidentRelatedEvent;
import com.fa26se040.icss.repository.CameraRepository;
import com.fa26se040.icss.repository.IncidentRelatedEventRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class IncidentOnSiteRelatedEventsTest {

    @Mock private IncidentRelatedEventRepository relatedEventRepository;
    @Mock private CameraRepository cameraRepository;
    @InjectMocks private IncidentOnSiteService service;

    private final UUID incidentId = UUID.randomUUID();

    @Test
    void addsCameraCodesInEventOrderWithOneLookupForDistinctIds() {
        UUID firstCameraId = UUID.randomUUID();
        UUID secondCameraId = UUID.randomUUID();
        Set<UUID> cameraIds = Set.of(firstCameraId, secondCameraId);
        IncidentRelatedEvent firstEvent = event("edge-1", firstCameraId, 1);
        IncidentRelatedEvent secondEvent = event("edge-2", secondCameraId, 2);
        IncidentRelatedEvent thirdEvent = event("edge-3", firstCameraId, 3);
        when(relatedEventRepository.findByIncidentIdOrderByOccurredAtAsc(incidentId))
                .thenReturn(List.of(firstEvent, secondEvent, thirdEvent));
        when(cameraRepository.findAllById(cameraIds)).thenReturn(List.of(
                Camera.builder().id(secondCameraId).cameraCode("CAM-002").build(),
                Camera.builder().id(firstCameraId).cameraCode("CAM-001").build()));

        List<IncidentRelatedEventResponse> response = service.relatedEvents(incidentId);

        assertEquals(List.of("CAM-001", "CAM-002", "CAM-001"),
                response.stream().map(IncidentRelatedEventResponse::cameraCode).toList());
        assertEquals(List.of(firstEvent.getId(), secondEvent.getId(), thirdEvent.getId()),
                response.stream().map(IncidentRelatedEventResponse::id).toList());
        assertEquals(firstEvent.getCameraId(), response.getFirst().cameraId());
        assertEquals(firstEvent.getSnapshotKey(), response.getFirst().snapshotKey());
        verify(cameraRepository).findAllById(cameraIds);
        verifyNoMoreInteractions(cameraRepository);
    }

    @Test
    void leavesCameraCodeNullWhenTheCameraDoesNotExist() {
        UUID cameraId = UUID.randomUUID();
        when(relatedEventRepository.findByIncidentIdOrderByOccurredAtAsc(incidentId))
                .thenReturn(List.of(event("edge-1", cameraId, 1)));
        when(cameraRepository.findAllById(Set.of(cameraId))).thenReturn(List.of());

        IncidentRelatedEventResponse response = service.relatedEvents(incidentId).getFirst();

        assertEquals(cameraId, response.cameraId());
        assertNull(response.cameraCode());
        verify(cameraRepository).findAllById(Set.of(cameraId));
    }

    @Test
    void leavesCameraCodeNullWithoutLookingUpANullCameraId() {
        when(relatedEventRepository.findByIncidentIdOrderByOccurredAtAsc(incidentId))
                .thenReturn(List.of(event("edge-1", null, 1)));

        IncidentRelatedEventResponse response = service.relatedEvents(incidentId).getFirst();

        assertNull(response.cameraId());
        assertNull(response.cameraCode());
        verifyNoInteractions(cameraRepository);
    }

    @Test
    void doesNotQueryCamerasWhenThereAreNoEvents() {
        when(relatedEventRepository.findByIncidentIdOrderByOccurredAtAsc(incidentId)).thenReturn(List.of());

        assertTrue(service.relatedEvents(incidentId).isEmpty());

        verifyNoInteractions(cameraRepository);
    }

    private IncidentRelatedEvent event(String eventId, UUID cameraId, int minute) {
        return IncidentRelatedEvent.builder()
                .id(UUID.randomUUID())
                .incidentId(incidentId)
                .eventId(eventId)
                .eventType("UNKNOWN_PERSON")
                .cameraId(cameraId)
                .occurredAt(OffsetDateTime.parse("2026-12-12T08:00:00+07:00").plusMinutes(minute))
                .snapshotKey("cameras/" + eventId + ".jpg")
                .build();
    }
}
