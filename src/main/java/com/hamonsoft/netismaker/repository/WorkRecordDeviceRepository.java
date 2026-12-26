package com.hamonsoft.netismaker.repository;

import com.hamonsoft.netismaker.entity.WorkRecordDevice;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface WorkRecordDeviceRepository extends JpaRepository<WorkRecordDevice, Long> {

    Optional<WorkRecordDevice> findByTokenHash(String tokenHash);

    Optional<WorkRecordDevice> findByUserIdAndPcName(String userId, String pcName);
}
