package com.fa26se040.icss.repository;

import com.fa26se040.icss.entity.SystemConfiguration;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface SystemConfigurationRepository extends JpaRepository<SystemConfiguration, String> {

    List<SystemConfiguration> findAllByOrderByConfigGroupAscDisplayOrderAsc();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    List<SystemConfiguration> findByConfigKeyInOrderByConfigKeyAsc(List<String> configKeys);
}
