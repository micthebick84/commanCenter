package com.hamonsoft.netismaker.repository;

import com.hamonsoft.netismaker.entity.WorkRecordLine;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface WorkRecordLineRepository extends JpaRepository<WorkRecordLine, Long> {

    Optional<WorkRecordLine> findByTaskIdAndDeviceIdAndCheckoutIdAndBranch(Long taskId, Long deviceId,
                                                                           String checkoutId, String branch);

    /** 처음 적힌 순서. 고친 줄도 제자리에 있다. */
    List<WorkRecordLine> findByTaskIdInOrderById(Collection<Long> taskIds);

    interface LineWithPc {
        WorkRecordLine getLine();

        String getPcName();
    }

    /** 화면용 — 여러 작업의 줄을 PC 이름과 함께 한 번에. */
    @Query("SELECT l AS line, d.pcName AS pcName FROM WorkRecordLine l JOIN WorkRecordDevice d ON d.id = l.deviceId"
            + " WHERE l.taskId IN :taskIds ORDER BY l.id")
    List<LineWithPc> findWithPc(@Param("taskIds") Collection<Long> taskIds);
}
