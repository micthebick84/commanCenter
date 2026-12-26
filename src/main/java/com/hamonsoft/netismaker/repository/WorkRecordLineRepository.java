package com.hamonsoft.netismaker.repository;

import com.hamonsoft.netismaker.entity.WorkRecordLine;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface WorkRecordLineRepository extends JpaRepository<WorkRecordLine, Long> {

    Optional<WorkRecordLine> findByTaskIdAndDeviceIdAndCheckoutIdAndBranch(Long taskId, Long deviceId,
                                                                           String checkoutId, String branch);
}
