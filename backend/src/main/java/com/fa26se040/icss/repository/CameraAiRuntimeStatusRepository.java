package com.fa26se040.icss.repository;

import com.fa26se040.icss.entity.CameraAiRuntimeStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.UUID;

@Repository
public interface CameraAiRuntimeStatusRepository extends JpaRepository<CameraAiRuntimeStatus, UUID> {
}
