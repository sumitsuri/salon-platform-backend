package com.salonplatform.game;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public interface GamePayoutRepository extends JpaRepository<GamePayout, UUID> {

    List<GamePayout> findByBranchIdAndSeasonStartOrderByGivenAtDesc(UUID branchId, LocalDate seasonStart);
}
