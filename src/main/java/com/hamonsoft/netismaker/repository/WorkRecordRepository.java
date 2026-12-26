package com.hamonsoft.netismaker.repository;

import com.hamonsoft.netismaker.entity.WorkRecord;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface WorkRecordRepository extends JpaRepository<WorkRecord, Long> {

    /** 열린 카드 하나 (uq_work_record_open_key). */
    Optional<WorkRecord> findByUserIdAndRepoCatalogIdAndCardKey(String userId, Long repoCatalogId, String cardKey);
}
