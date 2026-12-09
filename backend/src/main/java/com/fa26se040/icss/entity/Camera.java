package com.fa26se040.icss.entity;

import com.fa26se040.icss.dto.camera.RoiGeometry;
import com.fa26se040.icss.enums.CameraStatus;
import com.fa26se040.icss.enums.CameraType;
import com.fa26se040.icss.enums.OperationalStatus;
import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "cameras")
@Getter
@Setter
@ToString(exclude = {"streamConfiguration", "area"})
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class Camera {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", updatable = false, nullable = false)
    private UUID id;

    @Column(name = "camera_code", nullable = false, unique = true, length = 50)
    private String cameraCode;

    @Column(name = "name", nullable = false, length = 100)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(name = "camera_type", nullable = false, length = 30)
    @Builder.Default
    private CameraType cameraType = CameraType.RESTRICTED_AREA;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 50)
    private CameraStatus status;

    @Enumerated(EnumType.STRING)
    @Column(name = "operational_status", nullable = false, length = 50)
    private OperationalStatus operationalStatus;

    // V168: ý định bật stream của người dùng (bật stream thành công = true; ngắt / tắt / xoá = false).
    // Job đồng bộ trạng thái và heartbeat edge KHÔNG được ghi cột này.
    @Column(name = "stream_desired_enabled", nullable = false)
    private boolean streamDesiredEnabled;

    @Column(name = "created_at")
    private OffsetDateTime createdAt;

    @Column(name = "updated_at")
    private OffsetDateTime updatedAt;

    @Column(name = "deleted_at")
    private OffsetDateTime deletedAt;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "roi_geometry", columnDefinition = "jsonb")
    private RoiGeometry roiGeometry;

    @Column(name = "map_longitude")
    private Double mapLongitude;

    @Column(name = "map_latitude")
    private Double mapLatitude;

    @Column(name = "map_building", length = 100)
    private String mapBuilding;

    @Column(name = "map_floor_order")
    private Integer mapFloorOrder;

    @OneToOne(mappedBy = "camera", cascade = CascadeType.ALL, fetch = FetchType.LAZY)
    private CameraStreamConfiguration streamConfiguration;

    @ManyToOne(fetch = FetchType.LAZY, optional = true)
    @JoinColumn(name = "area_id", nullable = true)
    private Area area;

    @PrePersist
    protected void onCreate() {
        if (createdAt == null) {
            createdAt = OffsetDateTime.now();
        }
        if (updatedAt == null) {
            updatedAt = OffsetDateTime.now();
        }
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = OffsetDateTime.now();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        Camera camera = (Camera) o;
        return id != null && Objects.equals(id, camera.id);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }
}
