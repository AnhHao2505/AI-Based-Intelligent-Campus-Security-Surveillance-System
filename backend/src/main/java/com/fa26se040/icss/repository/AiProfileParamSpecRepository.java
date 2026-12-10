package com.fa26se040.icss.repository;

import com.fa26se040.icss.entity.AiProfileParamSpec;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface AiProfileParamSpecRepository extends JpaRepository<AiProfileParamSpec, String> {

    List<AiProfileParamSpec> findAllByOrderByGroupCodeAscDisplayOrderAsc();
}
