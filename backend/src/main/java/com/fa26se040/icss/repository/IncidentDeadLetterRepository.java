package com.fa26se040.icss.repository;

import com.fa26se040.icss.entity.IncidentDeadLetter;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

import java.util.UUID;

public interface IncidentDeadLetterRepository
        extends JpaRepository<IncidentDeadLetter, UUID>, JpaSpecificationExecutor<IncidentDeadLetter> {
}
