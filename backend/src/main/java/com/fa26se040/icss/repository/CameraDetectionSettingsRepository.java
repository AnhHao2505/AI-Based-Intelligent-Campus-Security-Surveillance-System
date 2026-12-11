package com.fa26se040.icss.repository;

import com.fa26se040.icss.entity.CameraDetectionSettings;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.UUID;

@Repository
public interface CameraDetectionSettingsRepository extends JpaRepository<CameraDetectionSettings, UUID> {
}
