package com.hamonsoft.netismaker.repository;

import com.hamonsoft.netismaker.entity.WorkRecordSession;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface WorkRecordSessionRepository extends JpaRepository<WorkRecordSession, Long> {

    Optional<WorkRecordSession> findByDeviceIdAndSessionId(Long deviceId, String sessionId);

    /** 그 작업에 붙은 세션, 어느 PC의 것이든. */
    List<WorkRecordSession> findByTaskIdOrderById(Long taskId);
}
