package com.hamonsoft.netismaker.repository;

import com.hamonsoft.netismaker.entity.WorkRecordSession;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface WorkRecordSessionRepository extends JpaRepository<WorkRecordSession, Long> {

    Optional<WorkRecordSession> findByDeviceIdAndSessionId(Long deviceId, String sessionId);
}
