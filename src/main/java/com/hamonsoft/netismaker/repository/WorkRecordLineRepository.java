package com.hamonsoft.netismaker.repository;

import com.hamonsoft.netismaker.entity.WorkRecordLine;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface WorkRecordLineRepository extends JpaRepository<WorkRecordLine, Long> {

    Optional<WorkRecordLine> findByTaskIdAndDeviceIdAndCheckoutIdAndBranch(Long taskId, Long deviceId,
                                                                           String checkoutId, String branch);

    /** 처음 적힌 순서. 고친 줄도 제자리에 있다. */
    List<WorkRecordLine> findByTaskIdInOrderById(Collection<Long> taskIds);
}
