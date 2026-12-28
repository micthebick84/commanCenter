package com.hamonsoft.netismaker.repository;

import com.hamonsoft.netismaker.entity.WorkRecordSession;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface WorkRecordSessionRepository extends JpaRepository<WorkRecordSession, Long> {

    Optional<WorkRecordSession> findByDeviceIdAndSessionId(Long deviceId, String sessionId);

    /** 그 작업에 붙은 세션, 어느 PC의 것이든. */
    List<WorkRecordSession> findByTaskIdOrderById(Long taskId);

    interface SessionWithPc {
        WorkRecordSession getSession();

        String getPcName();
    }

    /** 화면용 — 여러 작업의 세션을 PC 이름과 함께 한 번에. */
    @Query("SELECT s AS session, d.pcName AS pcName FROM WorkRecordSession s JOIN WorkRecordDevice d ON d.id = s.deviceId"
            + " WHERE s.taskId IN :taskIds ORDER BY s.id")
    List<SessionWithPc> findWithPc(@Param("taskIds") Collection<Long> taskIds);
}
