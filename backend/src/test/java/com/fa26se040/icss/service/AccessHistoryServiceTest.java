package com.fa26se040.icss.service;

import com.fa26se040.icss.entity.CameraAccessLog;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AccessResult;
import com.fa26se040.icss.repository.CameraAccessLogRepository;
import com.fa26se040.icss.repository.UserRepository;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Expression;
import jakarta.persistence.criteria.Path;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AccessHistoryServiceTest {

    @Mock
    private CameraAccessLogRepository cameraAccessLogRepository;
    @Mock
    private UserRepository userRepository;

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Test
    void search_locksValidAccessResultsEvenWhenDeniedRequested() {
        AccessHistoryService service = new AccessHistoryService(cameraAccessLogRepository, userRepository);
        when(cameraAccessLogRepository.findAll(any(Specification.class), any(Pageable.class)))
                .thenReturn(Page.empty());

        OffsetDateTime from = OffsetDateTime.now().minusDays(2);
        OffsetDateTime to = OffsetDateTime.now();
        service.search(null, null, null, AccessResult.UNAUTHORIZED_PERSON, from, to, 0, 20);

        ArgumentCaptor<Specification<CameraAccessLog>> specCaptor = ArgumentCaptor.forClass(Specification.class);
        verify(cameraAccessLogRepository).findAll(specCaptor.capture(), any(Pageable.class));

        Root<CameraAccessLog> root = mock(Root.class);
        CriteriaQuery<?> query = mock(CriteriaQuery.class);
        CriteriaBuilder cb = mock(CriteriaBuilder.class);
        Path accessResultPath = mock(Path.class);
        Path loggedAtPath = mock(Path.class);
        when(root.get("accessResult")).thenReturn(accessResultPath);
        when(root.get("loggedAt")).thenReturn(loggedAtPath);
        when(accessResultPath.in(any(Collection.class))).thenReturn(mock(Predicate.class));
        when(cb.greaterThanOrEqualTo(any(), any(OffsetDateTime.class))).thenReturn(mock(Predicate.class));
        when(cb.lessThanOrEqualTo(any(), any(OffsetDateTime.class))).thenReturn(mock(Predicate.class));
        when(cb.and(any(Predicate[].class))).thenReturn(mock(Predicate.class));

        specCaptor.getValue().toPredicate(root, query, cb);

        ArgumentCaptor<Collection<AccessResult>> inCaptor = ArgumentCaptor.forClass(Collection.class);
        verify(accessResultPath).in(inCaptor.capture());
        assertThat(inCaptor.getValue()).containsExactlyInAnyOrder(
                AccessResult.AUTHORIZED_PERSON,
                AccessResult.AUTHORIZED_ACCESS
        );
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Test
    void getMyHistory_doesNotFilterOutDeniedLogs() {
        AccessHistoryService service = new AccessHistoryService(cameraAccessLogRepository, userRepository);
        User user = User.builder().id(UUID.randomUUID()).email("sv@fpt.edu.vn").build();
        when(userRepository.findByEmail("sv@fpt.edu.vn")).thenReturn(Optional.of(user));
        when(cameraAccessLogRepository.findAll(any(Specification.class), any(Pageable.class)))
                .thenReturn(Page.empty());

        service.getMyHistory("sv@fpt.edu.vn", null, null, 0, 20);

        ArgumentCaptor<Specification<CameraAccessLog>> specCaptor = ArgumentCaptor.forClass(Specification.class);
        verify(cameraAccessLogRepository).findAll(specCaptor.capture(), any(Pageable.class));

        Root<CameraAccessLog> root = mock(Root.class);
        CriteriaQuery<?> query = mock(CriteriaQuery.class);
        CriteriaBuilder cb = mock(CriteriaBuilder.class);
        Path userPath = mock(Path.class);
        Path userIdPath = mock(Path.class);
        Path loggedAtPath = mock(Path.class);
        when(root.get("user")).thenReturn(userPath);
        when(userPath.get("id")).thenReturn(userIdPath);
        when(root.get("loggedAt")).thenReturn(loggedAtPath);
        when(cb.equal(any(Expression.class), any(Object.class))).thenReturn(mock(Predicate.class));
        when(cb.greaterThanOrEqualTo(any(), any(OffsetDateTime.class))).thenReturn(mock(Predicate.class));
        when(cb.lessThanOrEqualTo(any(), any(OffsetDateTime.class))).thenReturn(mock(Predicate.class));
        when(cb.and(any(Predicate[].class))).thenReturn(mock(Predicate.class));

        specCaptor.getValue().toPredicate(root, query, cb);

        verify(root, org.mockito.Mockito.never()).get("accessResult");
    }

    @Test
    void stripRoiEntryPrefix_removesAllRedundantRoiTags() {
        assertThat(CameraAccessLogService.stripRoiEntryPrefix(
                "[VÀO ROI: Vùng phát hiện xâm nhập 1] Cấp độ truy cập không đủ (Khu vực Cấp 2, người dùng Cấp 1)"))
                .isEqualTo("Cấp độ truy cập không đủ (Khu vực Cấp 2, người dùng Cấp 1)");
        assertThat(CameraAccessLogService.stripRoiEntryPrefix(
                "[VÀO ROI: Vùng giám sát] Có đơn xin quyền hợp lệ"))
                .isEqualTo("Có đơn xin quyền hợp lệ");
        assertThat(CameraAccessLogService.stripRoiEntryPrefix(
                "[VÀO ROI: Toàn khung hình] Cấp độ truy cập không đủ"))
                .isEqualTo("Cấp độ truy cập không đủ");
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Test
    void getMyHistory_supportsAreaResultAndSearchFilters() {
        AccessHistoryService service = new AccessHistoryService(cameraAccessLogRepository, userRepository);
        User user = User.builder().id(UUID.randomUUID()).email("sv@fpt.edu.vn").build();
        when(userRepository.findByEmail("sv@fpt.edu.vn")).thenReturn(Optional.of(user));
        when(cameraAccessLogRepository.findAll(any(Specification.class), any(Pageable.class)))
                .thenReturn(Page.empty());

        UUID areaId = UUID.randomUUID();
        service.getMyHistory("sv@fpt.edu.vn", areaId, AccessResult.UNAUTHORIZED_PERSON, "Phòng Họp", null, null, 0, 20);

        ArgumentCaptor<Specification<CameraAccessLog>> specCaptor = ArgumentCaptor.forClass(Specification.class);
        verify(cameraAccessLogRepository).findAll(specCaptor.capture(), any(Pageable.class));

        Root<CameraAccessLog> root = mock(Root.class);
        CriteriaQuery<?> query = mock(CriteriaQuery.class);
        CriteriaBuilder cb = mock(CriteriaBuilder.class);
        Path userPath = mock(Path.class);
        Path areaPath = mock(Path.class);
        Path accessResultPath = mock(Path.class);
        jakarta.persistence.criteria.Join areaJoin = mock(jakarta.persistence.criteria.Join.class);
        when(root.get("user")).thenReturn(userPath);
        when(userPath.get("id")).thenReturn(mock(Path.class));
        when(root.get("area")).thenReturn(areaPath);
        when(areaPath.get("id")).thenReturn(mock(Path.class));
        when(root.join("area", jakarta.persistence.criteria.JoinType.LEFT)).thenReturn(areaJoin);
        when(areaJoin.get("name")).thenReturn(mock(Path.class));
        when(root.get("cameraCode")).thenReturn(mock(Path.class));
        when(root.get("reasonDetails")).thenReturn(mock(Path.class));
        when(root.get("accessResult")).thenReturn(accessResultPath);
        when(root.get("loggedAt")).thenReturn(mock(Path.class));
        when(cb.equal(any(Expression.class), any(Object.class))).thenReturn(mock(Predicate.class));
        when(cb.lower(any())).thenReturn(mock(Expression.class));
        when(cb.like(any(), any(String.class))).thenReturn(mock(Predicate.class));
        when(cb.or(any(Predicate.class), any(Predicate.class), any(Predicate.class))).thenReturn(mock(Predicate.class));
        when(accessResultPath.in(any(Collection.class))).thenReturn(mock(Predicate.class));
        when(cb.greaterThanOrEqualTo(any(), any(OffsetDateTime.class))).thenReturn(mock(Predicate.class));
        when(cb.lessThanOrEqualTo(any(), any(OffsetDateTime.class))).thenReturn(mock(Predicate.class));
        when(cb.and(any(Predicate[].class))).thenReturn(mock(Predicate.class));

        specCaptor.getValue().toPredicate(root, query, cb);

        ArgumentCaptor<Collection<AccessResult>> resultCaptor = ArgumentCaptor.forClass(Collection.class);
        verify(accessResultPath).in(resultCaptor.capture());
        assertThat(resultCaptor.getValue()).contains(AccessResult.UNAUTHORIZED_PERSON, AccessResult.UNAUTHORIZED_ACCESS);
        verify(cb, org.mockito.Mockito.times(3)).like(any(), org.mockito.ArgumentMatchers.eq("%phòng họp%"));
    }
}
